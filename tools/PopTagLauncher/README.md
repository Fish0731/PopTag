# PopTagLauncher (WebView2 启动器 + 局内迷你悬浮条)

基于 .NET 10 WinForms + WebView2 的单机整合启动器，内嵌 GM 控制台（`http://127.0.0.1:48080`）与局内迷你悬浮条（`MiniBarForm`）：

- 首页热键控制（`F1~F5`）、跨屏高 DPI 缩放、热键冲突自动回滚；
- 启动前自动校验服务端 `installRoot` 防端口错连，并自动启用 `CA.exe` 4GB LAA + `GMT9` 局内实时引擎补丁；
- WebView2 加载就绪后再最小化主窗，支持托盘「显示主窗口」与「展开」双恢复入口。

## 构建方式

需要 .NET 10 SDK（Windows）：

```powershell
dotnet publish tools/PopTagLauncher/PopTagLauncher.csproj -c Release -o build/launcher
```

如需内嵌图标与控制台本地静态图，可在本地运行 `tools/client-repair/extract_ui_assets.py` 与 `extract_cn_assets.py` 从客户端提取。
