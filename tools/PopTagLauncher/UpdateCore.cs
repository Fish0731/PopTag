using System.IO.Compression;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace PopTagLauncher;

public class FileEntry
{
    public string path { get; set; }
    public string sha256 { get; set; }
    public long size { get; set; }
}

public class Bundle
{
    public string asset { get; set; }
    public string sha256 { get; set; }
    public long size { get; set; }
    public List<FileEntry> files { get; set; }
}

public class Manifest
{
    public int schema { get; set; }
    public string version { get; set; }
    public string notes { get; set; }
    public List<Bundle> bundles { get; set; }
}

public class Change
{
    public string path { get; set; }
    public string before { get; set; }
    public string after { get; set; }
}

public class Journal
{
    public string state { get; set; }
    public string oldManifest { get; set; }
    public List<Change> changes { get; set; }
}

public class ReleaseAsset
{
    public string name { get; set; }
    public string browser_download_url { get; set; }
    public long size { get; set; }
}

public class Release
{
    public bool draft { get; set; }
    public bool prerelease { get; set; }
    public string tag_name { get; set; }
    public List<ReleaseAsset> assets { get; set; }
}

/// <summary>
/// Preserved upstream transactional updater engine (SHA-256 verified staging + atomic rollback, never touches saves/logs).
/// </summary>
public class UpdateEngine
{
    public readonly string Root, State;
    public static readonly JsonSerializerOptions JsonOpts = new()
    {
        PropertyNameCaseInsensitive = true,
        IncludeFields = true
    };

    public UpdateEngine(string root)
    {
        Root = Path.GetFullPath(root);
        State = Path.Combine(Root, ".updater");
        RejectLinks(Root);
    }

    public static string Serialize<T>(T value) => JsonSerializer.Serialize(value, JsonOpts);
    public static T Deserialize<T>(string json) => JsonSerializer.Deserialize<T>(json, JsonOpts);

    public static string Hash(string path)
    {
        using var f = File.OpenRead(path);
        using var h = SHA256.Create();
        return Convert.ToHexString(h.ComputeHash(f)).ToLowerInvariant();
    }

    public static void RejectLinks(string p)
    {
        for (var d = new DirectoryInfo(Path.GetDirectoryName(Path.GetFullPath(p))!); d != null; d = d.Parent)
            if (d.Exists && (d.Attributes & FileAttributes.ReparsePoint) != 0)
                throw new IOException("不支持链接目录：" + d.FullName);
        if ((File.Exists(p) || Directory.Exists(p)) && (File.GetAttributes(p) & FileAttributes.ReparsePoint) != 0)
            throw new IOException("不支持链接文件：" + p);
    }

    public static void ValidatePath(string p)
    {
        if (string.IsNullOrWhiteSpace(p) || p.Contains('\\') || p.StartsWith("/") || p.Contains(':') || p.Length > 220)
            throw new InvalidDataException("更新路径无效");
        foreach (var part in p.Split('/'))
        {
            if (part is "." or ".." or "" || part.EndsWith(".") || part.EndsWith(" ") || part.IndexOfAny(Path.GetInvalidFileNameChars()) >= 0)
                throw new InvalidDataException("更新路径无效：" + p);
            var n = part.Split('.')[0].ToUpperInvariant();
            if (new[] { "CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9" }.Contains(n))
                throw new InvalidDataException("保留文件名");
        }
        bool allowed = p.StartsWith("client/", StringComparison.OrdinalIgnoreCase)
            || p.StartsWith("server/classes/", StringComparison.OrdinalIgnoreCase)
            || p.StartsWith("server/lib/", StringComparison.OrdinalIgnoreCase)
            || p.StartsWith("runtime/", StringComparison.OrdinalIgnoreCase)
            || p is "Start.ps1" or "Start.cmd" or "Stop.ps1" or "Stop.cmd" or "README.txt" or "SOURCES.md" or "RELEASE-NOTES.md"
            || Regex.IsMatch(p, @"^server/[A-Za-z0-9_]+\.yaml$");
        var lower = "/" + p.ToLowerInvariant() + "/";
        if (!allowed || new[] { "/local-accounts/", "/logs/", "/nmdata/", "/ndadata/" }.Any(lower.Contains))
            throw new InvalidDataException("更新禁止触碰该路径：" + p);
    }

    public string Target(string relative)
    {
        ValidatePath(relative);
        var p = Path.GetFullPath(Path.Combine(Root, relative.Replace('/', Path.DirectorySeparatorChar)));
        if (!p.StartsWith(Root.TrimEnd('\\') + "\\", StringComparison.OrdinalIgnoreCase))
            throw new InvalidDataException("路径越界");
        RejectLinks(p);
        return p;
    }

    public static void Validate(Manifest m)
    {
        if (m == null || m.schema != 1 || string.IsNullOrWhiteSpace(m.version) || m.bundles == null || m.bundles.Count > 100)
            throw new InvalidDataException("不支持的版本清单");
        var paths = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var assets = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        long total = 0;
        foreach (var b in m.bundles)
        {
            if (b == null || !Regex.IsMatch(b.asset ?? "", @"^[a-z0-9-]+\.zip$") || !assets.Add(b.asset) || !ValidHash(b.sha256)
                || b.size < 1 || b.size > 2000000000 || b.files == null || b.files.Count == 0)
                throw new InvalidDataException("组件清单无效");
            foreach (var f in b.files)
            {
                ValidatePath(f.path);
                if (!paths.Add(f.path) || !ValidHash(f.sha256) || f.size < 0 || f.size > 2000000000)
                    throw new InvalidDataException("文件清单无效");
                total += f.size;
            }
        }
        if (paths.Count > 20000 || total > 10000000000L)
            throw new InvalidDataException("更新体积超出限制");
    }

    public static void ValidateGameRelease(Manifest m)
    {
        Validate(m);
        var paths = new HashSet<string>(m.bundles.SelectMany(b => b.files).Select(f => f.path), StringComparer.OrdinalIgnoreCase);
        foreach (var p in new[] { "client/CA.exe", "server/classes/bnbemu/MainKt.class", "runtime/bin/java.exe", "server/Config.yaml", "server/EN_18_recv.yaml", "server/EN_18_send.yaml" })
            if (!paths.Contains(p))
                throw new InvalidDataException("发布包缺少必要文件：" + p);
    }

    static bool ValidHash(string h) => Regex.IsMatch(h ?? "", "^[a-f0-9]{64}$");

    public bool Matches(FileEntry f)
    {
        var p = Target(f.path);
        return File.Exists(p) && new FileInfo(p).Length == f.size && Hash(p) == f.sha256;
    }

    public List<Bundle> Needed(Manifest m)
    {
        Validate(m);
        return m.bundles.Where(b => b.files.Any(f => !Matches(f))).ToList();
    }

    public void Stage(Bundle b, string zip, string stage)
    {
        if (new FileInfo(zip).Length != b.size || Hash(zip) != b.sha256)
            throw new InvalidDataException("组件校验失败：" + b.asset);
        var wanted = b.files.ToDictionary(f => f.path, StringComparer.OrdinalIgnoreCase);
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        using var z = ZipFile.OpenRead(zip);
        foreach (var e in z.Entries)
        {
            ValidatePath(e.FullName);
            if (!wanted.TryGetValue(e.FullName, out var f) || !seen.Add(e.FullName) || e.Length != f.size || ((e.ExternalAttributes >> 16) & 0xF000) == 0xA000)
                throw new InvalidDataException("ZIP内容与清单不符");
            var p = Path.Combine(stage, f.path.Replace('/', Path.DirectorySeparatorChar));
            RejectLinks(p);
            Directory.CreateDirectory(Path.GetDirectoryName(p)!);
            using (var s = e.Open())
            using (var d = File.Create(p))
            {
                var bytes = new byte[81920];
                long count = 0;
                int n;
                while ((n = s.Read(bytes, 0, bytes.Length)) > 0)
                {
                    count += n;
                    if (count > f.size) throw new InvalidDataException("文件超长");
                    d.Write(bytes, 0, n);
                }
            }
            if (Hash(p) != f.sha256) throw new InvalidDataException("文件校验失败：" + f.path);
        }
        if (seen.Count != wanted.Count) throw new InvalidDataException("更新包缺失文件");
    }

    public static void AtomicText(string p, string value)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(p)!);
        var t = p + ".tmp";
        File.WriteAllText(t, value, new UTF8Encoding(false));
        AtomicMove(t, p);
    }

    static void AtomicMove(string from, string to)
    {
        RejectLinks(to);
        Directory.CreateDirectory(Path.GetDirectoryName(to)!);
        if (File.Exists(to)) File.Replace(from, to, null);
        else File.Move(from, to);
    }

    public bool HasTransaction => File.Exists(Path.Combine(State, "transaction.json"));
    public bool Pending => HasTransaction && Deserialize<Journal>(File.ReadAllText(Path.Combine(State, "transaction.json")))?.state == "pending";

    public void Rollback()
    {
        RejectLinks(State);
        var path = Path.Combine(State, "transaction.json");
        if (!File.Exists(path)) throw new IOException("没有可回滚的更新");
        var j = Deserialize<Journal>(File.ReadAllText(path));
        var backup = Path.Combine(State, "backup");
        foreach (var c in j.changes)
        {
            var p = Target(c.path);
            var actual = File.Exists(p) ? Hash(p) : null;
            if (actual != c.before && actual != c.after && actual != null)
                throw new IOException("文件已另行修改，停止回滚：" + c.path);
            if (c.before != null)
            {
                var b = Path.Combine(backup, c.path.Replace('/', Path.DirectorySeparatorChar));
                RejectLinks(b);
                if (!File.Exists(b) || Hash(b) != c.before) throw new IOException("备份不完整：" + c.path);
            }
        }
        foreach (var c in j.changes.AsEnumerable().Reverse())
        {
            var p = Target(c.path);
            if (c.before == null) { if (File.Exists(p)) File.Delete(p); }
            else
            {
                var b = Path.Combine(backup, c.path.Replace('/', Path.DirectorySeparatorChar));
                var t = b + ".restore";
                File.Copy(b, t, true);
                AtomicMove(t, p);
            }
        }
        var current = Path.Combine(State, "current.json");
        if (j.oldManifest == null) File.Delete(current); else AtomicText(current, j.oldManifest);
        j.state = "rolledback";
        AtomicText(path, Serialize(j));
        ArchiveTransaction();
    }

    public void ArchiveTransaction()
    {
        if (Pending) throw new IOException("上次更新中断，请先回滚");
        if (!HasTransaction) return;
        var archive = Path.Combine(State, "history", DateTime.UtcNow.ToString("yyyyMMddHHmmssfff") + "-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(archive);
        Directory.Move(Path.Combine(State, "backup"), Path.Combine(archive, "backup"));
        File.Move(Path.Combine(State, "transaction.json"), Path.Combine(archive, "transaction.json"));
    }
}
