using System.Runtime.InteropServices;
using System.Text.Json;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace PopTagLauncher;

public class LauncherForm : Form
{
    private readonly GameHostService _host;
    private readonly WebView2 _web = new() { Dock = DockStyle.Fill };
    private readonly System.Windows.Forms.Timer _pollTimer = new() { Interval = 2000 };
    private CoreWebView2Environment _wvEnv;
    private MiniBarForm _miniBar;
    private NotifyIcon _tray;
    private readonly List<int> _registeredHotkeys = new();
    private bool _hotkeysEnabled;
    private bool _webReady;

    private const int WM_HOTKEY = 0x0312;
    private const int BaseWindowWidth = 880;
    private const int BaseWindowHeight = 640;
    private const int BaseMinWidth = 450;
    private const int BaseMinHeight = 520;
    [DllImport("user32.dll")] private static extern bool RegisterHotKey(IntPtr hWnd, int id, uint fsModifiers, uint vk);
    [DllImport("user32.dll")] private static extern bool UnregisterHotKey(IntPtr hWnd, int id);

    public LauncherForm(string root)
    {
        _host = new GameHostService(root);
        Text = "泡泡堂";
        Size = new Size(880, 640);
        MinimumSize = new Size(450, 520);
        StartPosition = FormStartPosition.CenterScreen;
        BackColor = Color.FromArgb(223, 242, 255);

        try
        {
            var exeIcon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
            if (exeIcon != null) Icon = exeIcon;
        }
        catch { }

        Controls.Add(_web);

        _host.StateChanged += () => PushStateToWeb();
        _pollTimer.Tick += (_, _) => PushStateToWeb();

        Shown += async (_, _) => await InitAsync();
        FormClosing += (_, e) =>
        {
            if (_host.Busy)
            {
                e.Cancel = true;
                _host.Log("正在处理操作，请稍候再关闭登录器。");
                return;
            }
            DisableHotkeys();
            _pollTimer.Stop();
            HideTray();
            try { _miniBar?.Close(); } catch { }
        };
    }

    private async Task InitAsync()
    {
        try
        {
            var cacheDir = Path.Combine(_host.Engine.Root, "logs", ".webview2-cache");
            Directory.CreateDirectory(cacheDir);
            _wvEnv = await CoreWebView2Environment.CreateAsync(null, cacheDir);
            await _web.EnsureCoreWebView2Async(_wvEnv);
            _web.CoreWebView2.Settings.AreDefaultContextMenusEnabled = false;
            _web.CoreWebView2.WebMessageReceived += OnWebMessage;

            // Show classic CN sky-blue splash immediately while starting the local server
            _web.NavigateToString(BuildSplashHtml("正在启动本地服务…"));

            _host.Log("安装目录：" + _host.Engine.Root);
            bool ok = await _host.EnsureServerRunningAsync();
            if (ok)
            {
                _web.Source = new Uri(GameHostService.GmBaseUrl + "/");
                _pollTimer.Start();
            }
            else
            {
                _web.NavigateToString(BuildSplashHtml("本地服务端未能启动：" + _host.StatusText + "<br>请确认 PopTagLauncher.exe 位于泡泡堂完整目录根目录下。"));
            }
        }
        catch (Exception ex)
        {
            MessageBox.Show(
                "初始化内置界面 (Edge WebView2) 失败：" + ex.Message + "\n请确认系统已安装 Microsoft Edge WebView2 Runtime。",
                "泡泡堂启动器", MessageBoxButtons.OK, MessageBoxIcon.Warning);
        }
    }

    private async void OnWebMessage(object sender, CoreWebView2WebMessageReceivedEventArgs e)
    {
        try
        {
            using var doc = JsonDocument.Parse(e.TryGetWebMessageAsString());
            var root = doc.RootElement;
            var action = root.GetProperty("action").GetString() ?? "";
            switch (action)
            {
                case "ready":
                    _webReady = true;
                    PushStateToWeb();
                    break;
                case "launch":
                    await _host.LaunchGameAsync();
                    break;
                case "stop":
                    await _host.StopAllAsync();
                    break;
                case "checkUpdate":
                    await _host.CheckUpdateAsync();
                    break;
                case "rollback":
                    await _host.RollbackAsync();
                    break;
                case "toggleMini":
                    ToggleMiniBar();
                    break;
                case "expandMain":
                    ExpandFromMini();
                    break;
                case "setHotkeys":
                    bool enable = root.TryGetProperty("enabled", out var enEl) && enEl.GetBoolean();
                    SetHotkeys(enable);
                    break;
            }
        }
        catch { }
    }

    private void ToggleMiniBar()
    {
        if (_miniBar != null && !_miniBar.IsDisposed && _miniBar.Visible)
        {
            _miniBar.Close();
            _miniBar = null;
            return;
        }
        if (_wvEnv == null) return;

        var bar = new MiniBarForm(_wvEnv, ExpandFromMini);
        _miniBar = bar;
        bool minimized = false;

        // Only hide the main window once the floating bar's WebView2 really came up, otherwise the
        // user would be left with no visible window at all.
        void MinimizeMainOnce()
        {
            if (minimized || IsDisposed) return;
            if (bar.IsDisposed || !bar.Visible || !bar.WebReady) return;
            minimized = true;
            WindowState = FormWindowState.Minimized;
            ShowTray();
        }

        bar.Ready += MinimizeMainOnce;
        bar.Show();

        // Fallback for a silently stuck WebView2: never minimize unless the bar reports ready.
        var fallback = new System.Windows.Forms.Timer { Interval = 4000 };
        fallback.Tick += (_, _) =>
        {
            fallback.Stop();
            fallback.Dispose();
            MinimizeMainOnce();
        };
        fallback.Start();
    }

    private void ExpandFromMini()
    {
        try { _miniBar?.Close(); } catch { }
        _miniBar = null;
        HideTray();
        // A visible way back is essential: restore and focus the main window.
        if (WindowState == FormWindowState.Minimized) WindowState = FormWindowState.Normal;
        Show();
        Activate();
    }

    private void ShowTray()
    {
        if (_tray != null) return;
        try
        {
            var ico = Icon.ExtractAssociatedIcon(Application.ExecutablePath) ?? SystemIcons.Application;
            var menu = new ContextMenuStrip();
            menu.Items.Add("显示主窗口", null, (_, _) => ExpandFromMini());
            _tray = new NotifyIcon { Icon = ico, Text = "泡泡堂", Visible = true, ContextMenuStrip = menu };
            _tray.DoubleClick += (_, _) => ExpandFromMini();
        }
        catch { }
    }

    private void HideTray()
    {
        if (_tray == null) return;
        try { _tray.Visible = false; _tray.Dispose(); } catch { }
        _tray = null;
    }

    private void SetHotkeys(bool enable)
    {
        DisableHotkeys();
        if (enable)
        {
            var registered = new List<int>();
            var failed = new List<int>();
            for (int i = 1; i <= 5; i++)
            {
                // F1=0x70 .. F5=0x74 (no modifier)
                if (RegisterHotKey(Handle, i, 0, (uint)(0x6F + i))) registered.Add(i);
                else failed.Add(i);
            }
            if (failed.Count > 0)
            {
                // P2-3: roll every partially registered key back so no half-enabled state can linger.
                foreach (int id in registered)
                {
                    try { UnregisterHotKey(Handle, id); } catch { }
                }
                _registeredHotkeys.Clear();
                _hotkeysEnabled = false;
                _host.Log("热键 F" + string.Join(" / F", failed)
                    + " 已被其他程序占用，本次未启用任何热键。请关闭占用程序后再试。");
            }
            else
            {
                _registeredHotkeys.AddRange(registered);
                _hotkeysEnabled = true;
                _host.Log("已启用全局热键：F1无敌 / F2全满 / F3复活 / F4秒怪 / F5无限时");
            }
        }
        else
        {
            _hotkeysEnabled = false;
            _host.Log("已关闭全局热键 (F1~F5)。");
        }
        PushStateToWeb();
    }

    private void DisableHotkeys()
    {
        foreach (int id in _registeredHotkeys)
        {
            try { UnregisterHotKey(Handle, id); } catch { }
        }
        _registeredHotkeys.Clear();
        _hotkeysEnabled = false;
    }

    protected override void OnDpiChanged(DpiChangedEventArgs e)
    {
        base.OnDpiChanged(e);
        try
        {
            float scale = e.DeviceDpiNew / 96f;
            MinimumSize = new Size((int)Math.Round(BaseMinWidth * scale), (int)Math.Round(BaseMinHeight * scale));
            var work = Screen.FromHandle(Handle).WorkingArea;
            int w = Math.Min((int)Math.Round(BaseWindowWidth * scale), work.Width);
            int h = Math.Min((int)Math.Round(BaseWindowHeight * scale), work.Height);
            Size = new Size(w, h);
            if (Left < work.Left || Top < work.Top || Right > work.Right || Bottom > work.Bottom)
            {
                Location = new Point(work.Left + (work.Width - w) / 2, work.Top + (work.Height - h) / 2);
            }
        }
        catch { }
    }

    protected override void WndProc(ref Message m)
    {
        if (m.Msg == WM_HOTKEY && _hotkeysEnabled)
        {
            int id = m.WParam.ToInt32();
            if (id >= 1 && id <= 5) _ = _host.HandleHotkeyAsync(id);
        }
        base.WndProc(ref m);
    }

    private void PushStateToWeb()
    {
        if (IsDisposed || !_webReady || _web.CoreWebView2 == null) return;
        var json = JsonSerializer.Serialize(_host.Snapshot(_hotkeysEnabled));
        void Exec()
        {
            if (IsDisposed || _web.CoreWebView2 == null) return;
            _ = _web.CoreWebView2.ExecuteScriptAsync($"if(window.onLauncherState)window.onLauncherState({json});");
        }
        if (InvokeRequired) BeginInvoke((Action)Exec); else Exec();
    }

    private static string BuildSplashHtml(string msg) => $$"""
        <!doctype html><html><head><meta charset="utf-8"><style>
        body{margin:0;height:100vh;display:flex;align-items:center;justify-content:center;
        font-family:"Microsoft YaHei UI",sans-serif;
        background:radial-gradient(circle at 20% 20%,#7bd4ff 0%,#008ee0 65%,#006bb5 100%);color:#fff;}
        .box{background:rgba(255,255,255,.18);border:2px solid rgba(255,255,255,.5);border-radius:18px;
        padding:28px 36px;text-align:center;box-shadow:0 12px 30px rgba(0,45,95,.3);max-width:520px;}
        h2{margin:0 0 10px;font-size:22px;text-shadow:0 2px 6px rgba(0,45,95,.4);}
        p{margin:0;font-size:14px;line-height:1.65;opacity:.95;}
        </style></head><body><div class="box"><h2>泡泡堂</h2><p>{{msg}}</p></div></body></html>
        """;
}

internal static class Program
{
    [STAThread]
    static void Main(string[] args)
    {
        ApplicationConfiguration.Initialize();
        var root = AppDomain.CurrentDomain.BaseDirectory;

        if (args.Length == 1 && args[0] == "--self-test")
        {
            using var form = new LauncherForm(root);
            if (form.MinimumSize.Width < 400) Environment.Exit(1);
            return;
        }

        var key = Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(
            System.Text.Encoding.UTF8.GetBytes(root.ToUpperInvariant())));
        using var mutex = new Mutex(true, "Local\\PopTagUpdater-" + key, out bool created);
        if (!created)
        {
            MessageBox.Show("这个目录的泡泡堂启动器已经打开了。", "泡泡堂启动器", MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }
        try
        {
            Application.Run(new LauncherForm(root));
        }
        finally
        {
            mutex.ReleaseMutex();
        }
    }
}
