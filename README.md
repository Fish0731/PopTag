# PopTag 2010 本地修复与国服内容移植

基于 Nexon 美服 2010 客户端与 BnbEmu 的本地扩展项目。支持单人练习、激战、怪物模式及同机双人（2P）、跨电脑联机；本项目不是国服 057 原客户端的服务端适配版。

## 游玩与更新

在 [Release](https://github.com/Fish0731/PopTag/releases) 下载 `PopTag-2010-Local-v2026.12.05.1.7z`，完整解压后双击 `Start.cmd`，结束时运行 `Stop.cmd`。整合包含 Java 21，无需 Maven。不能同时运行两份本地服务端。

账号支持中文，密码使用任意6～12位英文字母或数字；不要填写其他服务的真实密码。双人登录时使用两个不同的本地账号，两人的背包、金币、经验分别保存。新账号初始300万金币，购买正常扣款。

更新前备份旧版 `server/data/local-accounts`，关闭旧版后，将自己的该目录复制到新版同一路径。发布包仅附“潜在游鱼”一条展示历史，不附带作者账号的金币、经验、装备或登录缓存；历史列表不代表在线状态。

## 本次更新

-超级角色　补充超级宝宝、超级小乖、超级蓝妹妹、超级洋葱妹妹、超级雷、超级露西等角色，配套整理选角头像、横幅、属性和商城预览背景。

-角色框　更新房间、商城和背包的选角界面，支持分组和查看初始属性与上限。背包可右键收藏，房间右键给 2P 选角色。

-联机整合　以 @anlisama 的联机 PR #3 为基础，整合跨电脑联机、大厅与房间同步、准备状态和局域网／公网 UDP 中继，同时兼容本机和同机双人。

-商城物品移植　补入国服商品和预览资源，覆盖水泡、角色装扮、表情与眼部等类别，新增天使召唤，逐步把编号商品改为对应国服名称。

-国服汉化与素材替换　参照国服 057 版调整大厅欢迎语、地图和道具名称、背包术语，以及局内倒计时、开场提示和部分结算素材。

-对战与怪物模式　对战新增僵尸危机 01～06 和赛车 00～17，这两类地图至少两名真人开局，同机 2P 计作两人。普通对战和激战新建房间默认随机地图，激战增加补给飞机和 NPC 掉落

修复内容：

赛车可以在第三圈报满后进入结算，结算记录先完成三圈的玩家为胜者。

僵尸模式能随机感染、接触感染和加速。全员感染时僵尸胜利，时间结束时仍有人类则人类胜利。

解毒剂支持拾取和延迟随机刷新。怪物模式十连地图恢复选中状态和进入首关。

修复换角色时重复提示进房、角色框遮挡地图窗口，以及背包或商城偶尔打开空白选角框。调整同机双人怪物结算和天使召唤的状态同步。

这些是当前修复范围和已完成的检查，不表示每款商品、地图和设备都经过逐项实测。

## 扩充玩家对战地图

把已制作或授权的地图和缩略图安装到客户端后，按客户端实际加载顺序更新 `server/src/main/resources/data/ported-native-map-indices.tsv`，再在同目录的 `local-map-expansion.json` 末尾登记地图。地图名须对应索引中的 `Map/<名称>`，每条记录应使用独立 ID。末尾追加可以保留原有房间地图 ID。

## 构建服务端

JDK21、Maven3.9+，在 `server` 目录运行：

```powershell
mvn -Dtest=!PassportTest test
mvn compile exec:java
```

测试账号写入 `server/target/test-accounts`，与实际游戏存档隔离。`PassportTest` 及历史抓包回放工具需要未附带的原始抓包。客户端从整合包取得，放到 `server` 同级的 `client` 目录。本源码不含客户端图像、音乐、个人存档、抓包或本机依赖缓存。

`tools/client-repair` 是开发脚本快照，部分脚本依赖作者本地版本目录和外部资源解析模块，不是一键从原版重建全部内容的流水线。

## 来源与工具

- [krrr/BnbEmu](https://github.com/krrr/BnbEmu)：美服PopTag服务端模拟器、协议及逆向资料、资源格式和Python工具；官方美服客户端来自其Release中的PopTag.7z。
- [chuichuide/pingu](https://github.com/chuichuide/pingu)：上游项目所基于的早期实现。
- [泡泡堂国服官网](https://bnb.web.sdo.com/)：本地国服057、324客户端内容及名称对照。057原始安装包保留在上一版Release中，仅作版本研究对照。
- [Eclipse Temurin](https://adoptium.net/)：包内Java21，保留运行环境版权和许可文件。
- [Kotlin](https://kotlinlang.org/)、[Netty](https://netty.io/)、[kaml](https://github.com/charleskorn/kaml)、[ClassGraph](https://github.com/classgraph/classgraph)、[JUnit](https://junit.org/)：服务端和测试依赖。
- [Ghidra](https://github.com/NationalSecurityAgency/ghidra)、[REA](https://github.com/morluto/rea)、[Capstone](https://www.capstone-engine.org/)、[pefile](https://github.com/erocarrera/pefile)、[Wireshark](https://www.wireshark.org/)、[7-Zip](https://www.7-zip.org/)：分析、验证及打包工具。

游戏程序、美术、音乐及国服素材的权利归原权利人；本项目不将其声明为原创或另行授予其许可。依赖许可保留在JAR的META-INF和runtime/legal中。

## 游戏启动器

[v2026.11.17](https://github.com/Fish0731/PopTag/releases/tag/v2026.11.17) 提供带自动更新的游戏启动器。新玩家下载完整包；已有玩家下载 `PopTagLauncher.exe` 放进游戏根目录。工具源码和发布步骤见 [启动器说明](tools/PopTagUpdater/README.md)。
