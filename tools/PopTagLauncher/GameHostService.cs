using System.Diagnostics;
using System.Management;
using System.Net;
using System.Net.NetworkInformation;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json;

namespace PopTagLauncher;

/// <summary>
/// Controls local PopTag server lifecycle, CA.exe game launch (with automatic LAA + GMT3 ensure),
/// safe shutdown, GitHub release checking, and direct GM HTTP actions for global hotkeys.
/// </summary>
public class GameHostService
{
    public const string Repo = "Fish0731/PopTag";
    public const int GmPort = 48080;
    public static string GmBaseUrl => $"http://127.0.0.1:{GmPort}";

    public readonly UpdateEngine Engine;
    public readonly List<string> Logs = new();
    public string StatusText { get; private set; } = "准备就绪";
    public bool Busy { get; private set; }

    private readonly HttpClient _localHttp;
    private Manifest _available;
    private Release _release;

    public event Action StateChanged;

    [DllImport("user32.dll")]
    private static extern bool SetForegroundWindow(IntPtr hWnd);

    public GameHostService(string root)
    {
        Engine = new UpdateEngine(root);
        // Bypass system HTTP proxy for 127.0.0.1 GM requests!
        var handler = new HttpClientHandler { UseProxy = false };
        _localHttp = new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(5) };
    }

    public void Log(string msg)
    {
        var line = $"{DateTime.Now:HH:mm:ss}  {msg}";
        lock (Logs)
        {
            Logs.Add(line);
            if (Logs.Count > 150) Logs.RemoveAt(0);
        }
        StatusText = msg;
        StateChanged?.Invoke();
    }

    public object Snapshot(bool hotkeysEnabled)
    {
        List<string> copy;
        lock (Logs) copy = new List<string>(Logs);
        return new
        {
            gameRunning = OwnedGames().Any(),
            serverRunning = IsServerListening(),
            busy = Busy,
            statusText = StatusText,
            hotkeysEnabled,
            hasUpdate = _available != null,
            logs = copy
        };
    }

    public IEnumerable<Process> OwnedGames()
    {
        var target = Path.GetFullPath(Path.Combine(Engine.Root, "client", "CA.exe"));
        foreach (var p in Process.GetProcessesByName("CA"))
        {
            bool own = false;
            try { own = string.Equals(p.MainModule?.FileName, target, StringComparison.OrdinalIgnoreCase); } catch { }
            if (own) yield return p;
        }
    }

    public bool OwnServer(out Process process)
    {
        process = null;
        var pidPath = Path.Combine(Engine.Root, "logs", "server.pid");
        if (!File.Exists(pidPath) || !int.TryParse(File.ReadAllText(pidPath).Trim(), out int id)) return false;
        try
        {
            using var search = new ManagementObjectSearcher($"SELECT ExecutablePath,CommandLine FROM Win32_Process WHERE ProcessId={id}");
            var expectedExe = Path.GetFullPath(Path.Combine(Engine.Root, "runtime", "bin", "java.exe"));
            var expectedClasses = Path.GetFullPath(Path.Combine(Engine.Root, "server", "classes"));
            foreach (ManagementObject mo in search.Get())
            {
                var exe = Convert.ToString(mo["ExecutablePath"]) ?? "";
                var cmd = Convert.ToString(mo["CommandLine"]) ?? "";
                if (string.Equals(exe, expectedExe, StringComparison.OrdinalIgnoreCase)
                    && cmd.IndexOf(expectedClasses, StringComparison.OrdinalIgnoreCase) >= 0)
                {
                    process = Process.GetProcessById(id);
                    return true;
                }
            }
        }
        catch { }
        return false;
    }

    public static bool IsServerListening()
    {
        try
        {
            var ports = IPGlobalProperties.GetIPGlobalProperties().GetActiveTcpListeners().Select(p => p.Port).ToHashSet();
            return ports.Contains(3838) && ports.Contains(47611) && ports.Contains(GmPort);
        }
        catch { return false; }
    }

    private sealed class GmProbe
    {
        public bool Reachable;
        public string InstallRoot;
        public string InstanceId;
        public string Version;
    }

    private async Task<GmProbe> ProbeGmAsync()
    {
        try
        {
            var raw = await GetGmAsync("/api/status");
            using var doc = JsonDocument.Parse(raw);
            var root = doc.RootElement;
            var probe = new GmProbe { Reachable = true };
            if (root.TryGetProperty("installRoot", out var rEl)) probe.InstallRoot = rEl.GetString();
            if (root.TryGetProperty("instanceId", out var iEl)) probe.InstanceId = iEl.GetString();
            if (root.TryGetProperty("timerPatch", out var tEl) && tEl.ValueKind == JsonValueKind.Object
                && tEl.TryGetProperty("version", out var vEl)) probe.Version = vEl.GetString();
            return probe;
        }
        catch
        {
            return new GmProbe { Reachable = false };
        }
    }

    private static string NormalizeRoot(string path)
    {
        try { return Path.GetFullPath(path.Trim()).TrimEnd('\\', '/').ToUpperInvariant(); }
        catch { return (path ?? "").Trim().TrimEnd('\\', '/').ToUpperInvariant(); }
    }

    /// <summary>
    /// P1-10: before trusting anything on 127.0.0.1:48080 the launcher proves the GM service runs
    /// from THIS install directory. A server owned by another copy of the game (or a foreign program
    /// squatting on the port) is reported as a clear port conflict instead of being used silently.
    /// </summary>
    private async Task<bool> VerifyOwnServerAsync()
    {
        var probe = await ProbeGmAsync();
        if (!probe.Reachable)
        {
            Log("端口 48080 上的服务没有响应泡泡堂 GM 接口（可能是其他程序占用）。");
            Log("为避免误连，已停止自动连接。请关闭占用 48080 的程序后重试。");
            return false;
        }
        if (string.IsNullOrWhiteSpace(probe.InstallRoot))
        {
            Log("端口 48080 上的 GM 服务未报告安装目录（可能是旧版本或其他程序），无法确认属于本目录。");
            Log("为避免误连，已停止自动连接。请关闭该服务后重试。");
            return false;
        }
        if (!string.Equals(NormalizeRoot(probe.InstallRoot), NormalizeRoot(Engine.Root), StringComparison.Ordinal))
        {
            Log("检测到另一个安装目录的泡泡堂服务端正在运行：" + probe.InstallRoot);
            Log("本目录是：" + Engine.Root + "，为避免装错目录已停止连接。请先关闭那个服务端（或它对应的启动器）后重试。");
            return false;
        }
        if (!string.IsNullOrWhiteSpace(probe.Version))
        {
            Log("已确认为本目录的服务端（实例 " + (probe.InstanceId ?? "未知") + "，客户端补丁 " + probe.Version + "）。");
        }
        return true;
    }

    public async Task<bool> EnsureServerRunningAsync()
    {
        var java = Path.Combine(Engine.Root, "runtime", "bin", "java.exe");
        var classes = Path.GetFullPath(Path.Combine(Engine.Root, "server", "classes"));
        if (!File.Exists(java) || !File.Exists(Path.Combine(classes, "bnbemu", "MainKt.class")))
        {
            Log("错误：请将启动器放在完整 PopTag 游戏根目录。");
            return false;
        }
        foreach (var cfg in new[] { "Config.yaml", "EN_18_recv.yaml", "EN_18_send.yaml" })
        {
            if (!File.Exists(Path.Combine(Engine.Root, "server", cfg)))
            {
                Log($"服务端配置缺失：{cfg}");
                return false;
            }
        }

        if (IsServerListening())
        {
            if (!await VerifyOwnServerAsync()) return false;
            Log("本地泡泡堂服务端 & GM 控制台已就绪。");
            return true;
        }

        Process server = null;
        bool owned = OwnServer(out server);
        if (!owned)
        {
            var activePorts = IPGlobalProperties.GetIPGlobalProperties().GetActiveTcpListeners().Select(p => p.Port).ToHashSet();
            if (activePorts.Contains(3838) || activePorts.Contains(47611) || activePorts.Contains(GmPort))
            {
                // Something is already listening: only continue if it really is this install's server.
                if (!await VerifyOwnServerAsync())
                {
                    Log("端口 3838 / 47611 / 48080 已被其他程序占用，已停止启动，避免误连到别的目录。");
                    return false;
                }
                Log("端口 3838/47611 已被其他进程占用，尝试连接已有服务…");
            }
            else
            {
                Log("正在启动本地泡泡堂服务端与实时 GM 引擎…");
                var libGlob = Path.GetFullPath(Path.Combine(Engine.Root, "server", "lib", "*"));
                var psi = new ProcessStartInfo(java, $"-cp \"{classes};{libGlob}\" bnbemu.MainKt")
                {
                    WorkingDirectory = Path.Combine(Engine.Root, "server"),
                    UseShellExecute = false,
                    CreateNoWindow = true,
                    RedirectStandardOutput = true,
                    RedirectStandardError = true
                };
                var logsDir = Path.Combine(Engine.Root, "logs");
                Directory.CreateDirectory(logsDir);
                server = new Process { StartInfo = psi };
                server.OutputDataReceived += (_, e) =>
                {
                    if (e.Data != null) try { File.AppendAllText(Path.Combine(logsDir, "server.out.log"), e.Data + Environment.NewLine); } catch { }
                };
                server.ErrorDataReceived += (_, e) =>
                {
                    if (e.Data != null) try { File.AppendAllText(Path.Combine(logsDir, "server.err.log"), e.Data + Environment.NewLine); } catch { }
                };
                server.Start();
                server.BeginOutputReadLine();
                server.BeginErrorReadLine();
                File.WriteAllText(Path.Combine(logsDir, "server.pid"), server.Id.ToString());
            }
        }

        for (int i = 0; i < 60; i++)
        {
            if (server != null && server.HasExited)
            {
                Log("本地服务端启动失败，请查看 logs/server.err.log");
                return false;
            }
            if (IsServerListening())
            {
                if (!await VerifyOwnServerAsync()) return false;
                Log("本地服务端与 GM 控制台就绪（端口 3838 / 47611 / 48080）。");
                return true;
            }
            await Task.Delay(350);
        }
        Log("服务端准备超时，请尝试点击「关闭游戏」后重试。");
        return false;
    }

    public async Task LaunchGameAsync()
    {
        if (Busy) return;
        Busy = true;
        StateChanged?.Invoke();
        try
        {
            if (Engine.Pending) { Log("检测到上次更新中断，请先点击回滚。"); return; }

            var existing = OwnedGames().FirstOrDefault();
            if (existing != null)
            {
                try { SetForegroundWindow(existing.MainWindowHandle); } catch { }
                Log("游戏客户端已在运行中，已切换到前台。");
                return;
            }

            if (!await EnsureServerRunningAsync()) return;

            // Automatically ensure LAA 4GB & GMT4 Real-Time Engine patch BEFORE launching CA.exe!
            try
            {
                await PostGmAsync("/api/tools/laa", "{}");
                await PostGmAsync("/api/tools/timer-patch", "{}");
                Log("已自动校验并启用 CA.exe 4GB 防崩溃 + GMT9 局内实时引擎补丁。");
            }
            catch (Exception ex)
            {
                Log("自动补丁校验提示：" + ex.Message);
            }

            var game = Path.Combine(Engine.Root, "client", "CA.exe");
            if (!File.Exists(game)) { Log("找不到客户端文件：client/CA.exe"); return; }
            Process.Start(new ProcessStartInfo(game)
            {
                WorkingDirectory = Path.Combine(Engine.Root, "client"),
                UseShellExecute = true
            });
            Log("泡泡堂客户端已启动！可点击「悬浮条」在游戏内随时操控。");
        }
        catch (Exception ex)
        {
            Log("启动失败：" + ex.Message);
        }
        finally
        {
            Busy = false;
            StateChanged?.Invoke();
        }
    }

    public async Task StopAllAsync()
    {
        if (Busy) return;
        Busy = true;
        StateChanged?.Invoke();
        try
        {
            await Task.Run(() =>
            {
                foreach (var p in OwnedGames())
                {
                    p.CloseMainWindow();
                    if (!p.WaitForExit(5000))
                        throw new IOException("游戏客户端未自动退出，请手动关闭窗口（避免强杀损坏对局）");
                }
                if (OwnServer(out var srv))
                {
                    srv.Kill();
                    srv.WaitForExit(5000);
                }
            });
            Log("本目录的游戏与服务端已安全关闭。");
        }
        catch (Exception ex)
        {
            Log("关闭提示：" + ex.Message);
        }
        finally
        {
            Busy = false;
            StateChanged?.Invoke();
        }
    }

    public async Task CheckUpdateAsync()
    {
        if (Busy) return;
        Busy = true;
        StateChanged?.Invoke();
        try
        {
            _available = null;
            Log("正在检查上游 GitHub 正式发布版本…");
            using var c = CreateGithubClient();
            using var resp = await c.GetAsync($"https://api.github.com/repos/{Repo}/releases/latest");
            if (resp.StatusCode == HttpStatusCode.NotFound)
            {
                Log("上游仓库尚未发布新版本，可直接使用当前本地版。");
                return;
            }
            resp.EnsureSuccessStatusCode();
            var relJson = await resp.Content.ReadAsStringAsync();
            _release = UpdateEngine.Deserialize<Release>(relJson);
            if (_release == null || _release.draft || _release.prerelease || _release.assets == null)
            {
                Log("当前没有可用的正式发布版本。");
                return;
            }
            var manifestAsset = _release.assets.SingleOrDefault(a => a.name == "update-manifest.json");
            if (manifestAsset == null)
            {
                Log($"上游最新标签 {_release.tag_name} 不含自动更新清单（保持当前本地 GM 完整版）。");
                return;
            }
            var manJson = await c.GetStringAsync(manifestAsset.browser_download_url);
            var m = UpdateEngine.Deserialize<Manifest>(manJson);
            UpdateEngine.ValidateGameRelease(m);
            var needed = await Task.Run(() => Engine.Needed(m));
            _available = m;
            Log(needed.Count == 0
                ? $"当前文件已与上游 {m.version} 同步。"
                : $"上游版本 {m.version} 有 {needed.Count} 个差异组件（注意：覆盖上游更新会重置自定义 GM 补丁）。");
        }
        catch (Exception ex)
        {
            Log("检查更新未完成（可正常离线游玩）：" + ex.Message);
        }
        finally
        {
            Busy = false;
            StateChanged?.Invoke();
        }
    }

    public async Task RollbackAsync()
    {
        if (Busy) return;
        Busy = true;
        StateChanged?.Invoke();
        try
        {
            if (OwnedGames().Any() || OwnServer(out _))
            {
                Log("请先点击「关闭游戏」再执行回滚。");
                return;
            }
            await Task.Run(() => Engine.Rollback());
            Log("已安全回滚到上一版本，本地账号存档保持原样。");
        }
        catch (Exception ex)
        {
            Log("回滚提示：" + ex.Message);
        }
        finally
        {
            Busy = false;
            StateChanged?.Invoke();
        }
    }

    // ===== Direct Local GM API helpers (used by F1~F5 global hotkeys) =====

    public async Task<string> GetGmAsync(string path) => await _localHttp.GetStringAsync(GmBaseUrl + path);

    public async Task<string> PostGmAsync(string path, string json)
    {
        using var content = new StringContent(json, Encoding.UTF8, "application/json");
        using var resp = await _localHttp.PostAsync(GmBaseUrl + path, content);
        var body = await resp.Content.ReadAsStringAsync();
        if (!resp.IsSuccessStatusCode) throw new IOException(body);
        return body;
    }

    public async Task HandleHotkeyAsync(int id)
    {
        try
        {
            switch (id)
            {
                case 1: // F1: Toggle 1P True God Mode
                {
                    using var doc = JsonDocument.Parse(await GetGmAsync("/api/player/mods"));
                    int curGod = doc.RootElement.GetProperty("godMask").GetInt32();
                    bool nextOn = (curGod & 1) == 0;
                    // P1-10: submit ONLY the god field, never a full snapshot that could overwrite
                    // what the web console or the floating bar just changed.
                    var payload = JsonSerializer.Serialize(new { field = "god", enabled = nextOn, slotMask = 1 });
                    await PostGmAsync("/api/player/mods", payload);
                    Log(nextOn ? "[热键 F1] 已开启 1P 真无敌" : "[热键 F1] 已关闭 1P 真无敌");
                    break;
                }
                case 2: // F2: Max Stats
                    await PostGmAsync("/api/player/max", "{\"slotMask\":1}");
                    Log("[热键 F2] 已一键拉满 1P 局内属性");
                    break;
                case 3: // F3: Revive 1P
                    await PostGmAsync("/api/room/revive", "{\"slot\":0}");
                    Log("[热键 F3] 已复活 1P");
                    break;
                case 4: // F4: Kill All Monsters
                    await PostGmAsync("/api/room/kill-monsters", "{}");
                    Log("[热键 F4] 已触发秒杀本关怪物/Boss");
                    break;
                case 5: // F5: Toggle Unlimited Timer
                {
                    using var doc = JsonDocument.Parse(await GetGmAsync("/api/room"));
                    bool nextUnlim = !doc.RootElement.GetProperty("unlimitedTime").GetBoolean();
                    // P1-7: dedicated single-field endpoint - no hidden durations or room delay.
                    await PostGmAsync("/api/match/infinite-time", JsonSerializer.Serialize(new { enabled = nextUnlim }));
                    Log(nextUnlim ? "[热键 F5] 已开启无限时间" : "[热键 F5] 已切回倒计时模式");
                    break;
                }
            }
        }
        catch (Exception ex)
        {
            Log($"[热键 F{id}] 执行提示：{ex.Message}");
        }
    }

    private static HttpClient CreateGithubClient()
    {
        var c = new HttpClient { Timeout = TimeSpan.FromSeconds(15) };
        c.DefaultRequestHeaders.UserAgent.ParseAdd("PopTagLauncher/2.0");
        c.DefaultRequestHeaders.Accept.ParseAdd("application/vnd.github+json");
        return c;
    }
}
