using System.Runtime.InteropServices;
using System.Text.Json;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace PopTagLauncher;

/// <summary>
/// Compact Always-on-Top Mini Floating Control Bar hosting http://127.0.0.1:48080/?mini=1
/// </summary>
public class MiniBarForm : Form
{
    private readonly WebView2 _web = new() { Dock = DockStyle.Fill };
    private readonly CoreWebView2Environment _env;
    private readonly Action _onExpandMain;
    private int _preferredCssWidth = 680;

    /// <summary>Raised once the embedded WebView2 is initialized, so the main window can be hidden.</summary>
    public event Action Ready;

    /// <summary>True only after the embedded browser came up successfully.</summary>
    public bool WebReady { get; private set; }

    [DllImport("user32.dll")] private static extern bool ReleaseCapture();
    [DllImport("user32.dll")] private static extern IntPtr SendMessage(IntPtr hWnd, int msg, int wParam, int lParam);

    public MiniBarForm(CoreWebView2Environment env, Action onExpandMain)
    {
        _env = env;
        _onExpandMain = onExpandMain;

        Text = "泡泡堂 · 迷你悬浮条";
        FormBorderStyle = FormBorderStyle.None;
        TopMost = true;
        ShowInTaskbar = false;
        AutoScaleMode = AutoScaleMode.None;
        Size = ComputeSize(DeviceDpi / 96f);
        BackColor = Color.FromArgb(0, 128, 210);
        StartPosition = FormStartPosition.Manual;
        var area = Screen.PrimaryScreen?.WorkingArea ?? new Rectangle(0, 0, 1280, 720);
        Location = new Point(area.Left + (area.Width - Width) / 2, area.Top + 10);

        Controls.Add(_web);
        Shown += async (_, _) => await InitAsync();
    }

    private Size ComputeSize(float scale)
    {
        scale = Math.Max(1.0f, scale);
        return new Size((int)Math.Ceiling((_preferredCssWidth + 12) * scale), (int)Math.Ceiling(52 * scale));
    }

    private async Task InitAsync()
    {
        try
        {
            await _web.EnsureCoreWebView2Async(_env);
            _web.CoreWebView2.Settings.AreDefaultContextMenusEnabled = false;
            _web.CoreWebView2.Settings.AreDevToolsEnabled = false;
            _web.CoreWebView2.WebMessageReceived += (_, e) =>
            {
                try
                {
                    using var doc = JsonDocument.Parse(e.TryGetWebMessageAsString());
                    var action = doc.RootElement.GetProperty("action").GetString();
                    if (action == "expandMain") BeginInvoke(_onExpandMain);
                    else if (action == "resizeMini" && doc.RootElement.TryGetProperty("width", out var wProp))
                    {
                        int cssW = Math.Clamp(wProp.GetInt32(), 560, 860);
                        BeginInvoke(() =>
                        {
                            _preferredCssWidth = cssW;
                            int targetW = ComputeSize(DeviceDpi / 96f).Width;
                            if (Math.Abs(Width - targetW) > 6) Width = targetW;
                        });
                    }
                    else if (action == "dragMini")
                    {
                        BeginInvoke(() =>
                        {
                            ReleaseCapture();
                            SendMessage(Handle, 0xA1, 0x2, 0);
                        });
                    }
                }
                catch { }
            };
            _web.Source = new Uri(GameHostService.GmBaseUrl + "/?mini=1");
            WebReady = true;
            Ready?.Invoke();
        }
        catch
        {
            // Never leave an invisible floating bar behind: close so the main window stays visible.
            try { BeginInvoke(new Action(Close)); } catch { }
        }
    }

    protected override void OnDpiChanged(DpiChangedEventArgs e)
    {
        base.OnDpiChanged(e);
        try
        {
            ApplyScale(e.DeviceDpiNew / 96f);
        }
        catch { }
    }

    private void ApplyScale(float scale)
    {
        var size = ComputeSize(scale);
        size.Width = Math.Min(size.Width, Screen.FromControl(this).WorkingArea.Width);
        Size = size;
        var area = Screen.FromControl(this).WorkingArea;
        if (Left + Width > area.Right) Left = Math.Max(area.Left, area.Right - Width);
        if (Top < area.Top) Top = area.Top;
        if (Top + Height > area.Bottom) Top = Math.Max(area.Top, area.Bottom - Height);
    }
}
