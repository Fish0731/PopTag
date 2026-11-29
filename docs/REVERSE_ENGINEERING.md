# 泡泡堂 2010 单机版 · 客户端逆向与底层技术档案 (`REVERSE_ENGINEERING.md`)

> 更新时间：2026-11-28 19:18  
> 本文档沉淀所有已在 `client/CA.exe`（32 位 x86，ImageBase = `0x00400000`）、数据包日志及 `.idd / .idx` 二进制资源中实测核验的反汇编结果与数据结构，供后续对话直接按图索骥，无需重复逆向。

---

## 一、`CA.exe` PE 节区与补丁内存地图

### 1. 基础节区与地址换算
- **ImageBase**：`0x00400000`
- **`.text`**：VA `0x00401000`，Raw `0x00001000`，RSize `0x488000`（`raw = 0x1000 + (va - 0x00401000)`）
- **`.rdata`**：VA `0x00889000`，Raw `0x00489000`，RSize `0x0f1000`
- **`.patch`**：VA `0x00b94000`，Size `0x1000`（上游超级角色与名称查询补丁）
- **`.local`**：VA `0x00b95000..0x00b95fff`（RWX，实时计时 + GM 全局状态 + 前期 Hook）
- **`.stock`**：VA `0x00b9d000`，VirtualSize 由原版 `0x190` 扩展至 `0x0e00`（RX，`GMT3` 扩容区）

### 2. `.patch` 节区实测分析（超级角色映射与卡位检测）
| VA | 作用与调用链 |
|---|---|
| `0x00b94000..0x00b94045` | 上游初始化循环：`ebx = 8..31`（`< 0x20`），跳过 `10..12`（`lea eax, [ebx-0xa]; cmp eax, 3`） |
| `0x00b94080` | **基础角色 -> 超级角色查表函数**（`cmp eax, 0x1f` 后查 `[eax*4 + 0x00b94100]`），由 `0x006b4228` (`jmp 0x00b94080`) 调用 |
| `0x00b940a0` | **超级角色 -> 基础角色查表函数**（`cmp eax, 0x1f` 后查 `[eax*4 + 0x00b94180]`），由 `0x006b424b` (`jmp 0x00b940a0`) 调用 |
| `0x00b940c0..0x00b940db` | 由 `0x005e56f2` (`call 0x00b940c0`) 调用：传 `[ebp+8]` 调 `ecx=[0x00993e70]; call 0x006e50f0`，将结果写入 `[esi+0x195d0]` |
| `0x00b94100`（32 个 int32） | 原生仅支持 **6 组基础→超级映射**：`0->14`, `1->18`, `2->17`, `4->10`, `6->12`, `7->11`，其余全 `-1` |
| `0x00b94180`（32 个 int32） | 原生逆向映射表：`10->4`, `11->7`, `12->6`, `14->0`, `17->2`, `18->1`，其余全 `-1` |

### 3. `.local` 节区占用表（`0x00b95000..0x00b95fff`，RWX）
| VA 区间 | 模块 | Hook 源点 / 说明 |
|---|---|---|
| `0x00b95000..0x00b951ff` | 上游原生补丁占位 | 严禁覆盖 |
| `0x00b95200..0x00b952ff` | HUD 计时分发（4 槽位） | `GetRemaining1/2`、`HudTimerDispatch` |
| `0x00b95400..0x00b95467` | 上游 c_str/长度辅助 | 严禁覆盖 |
| `0x00b95480..0x00b954bf` | `SetRoundTimerThunk` | Hook `0x00532b49` |
| `0x00b954c0..0x00b9557f` | `LiveBoardHook` | Hook `0x00556b1d`（`S136` `"GMTM" -> 0x00b95860` / `"GMST" -> 0x00b9d400`） |
| `0x00b95580..0x00b9567f` | `NormalBoardHook` | Hook `0x00553afc`（开局计时同步） |
| `0x00b95680..0x00b956a3` | GM 全局变量区 | `+80 g_gmMode`, `+84 g_gmMs`, `+88 Magic("GMT9")`, `+90 g_gmGodMask`, `+94 g_gmAntiDevil`, `+98 g_gmPassMask`, `+9c g_gmAuraMask`, `+a0 g_gmInfSupply` |
| `0x00b956a4..0x00b956a7` | `g_gmInvDirty`（`GMT7`） | Hook18 置 1 / Hook19 消费；`S198` 后等待房间重铺 3×3 |
| `0x00b956a8..0x00b956ab` | `g_gmPrevPassMask`（`GMT7`） | GM 上一次 `GMST cmd 1` 自己写入的穿箱掩码（on→off 才撤销 `+0x500`） |
| `0x00b956ac..0x00b956af` | `g_gmPrevAuraMask`（`GMT7`） | GM 上一次 `GMST cmd 1` 自己写入的光环掩码（on→off 才撤销 `+0x5f0`） |
| `0x00b956b0..0x00b956db` | `CanBeHitWaveHook`（`GMT9`，Hook 8） | Hook `0x0046040d`（真 `CGOBomber::CanBeHitByWave`, `vtable+0x94`，6B 跳板，洞穴 43B，原路回放 `lea ecx,[esi+8]; jmp 0x00460413`）；`0x0045f8f8` (`CanDropBomb`) 与 `0x0045f66e` (`CGameMap::Render`) 均还原为原版 |
| `0x00b956e0..0x00b9570e` | `CanBeHitHazardHook`（`GMT9`，Hook 9） | Hook `0x0045d11c`（真 `CGOBomber::CanBeHitByHazard`, `vtable+0x98`，9B 跳板，洞穴 46B，原路回放 `lea ecx,[esi+0x5b4]; jmp 0x0045d125`）；`0x0046d959` (`OnSuperManEnd`) 已还原为原版 |
| `0x00b95710..0x00b957ff` | `BomberTickHook` | Hook `0x00469529`（`GMT4/GMT5`：AntiDevil / PassBox `+0x500` / Aura；**已移除 `+0x56c` 写锁**） |
| `0x00b95800..0x00b95816` | 上游 `stlp_std::string -> c_str` thunk | 尾部跳到 `0x0075ab10`，严禁覆盖 |
| `0x00b95820..0x00b9583f` | `InvDirtyHook`（`GMT7`，Hook18 洞穴） | 回放 `call 0x00671c3a` → `[0x00b956a4]=1` → 跳回 `0x0067591a` |
| `0x00b95860..0x00b958db` | `GmtmTimerCave`（`GMT7`） | 读 `mode`/剩余毫秒，两次 `0x00532840` 取已耗时间并重定基准 `[board+0x3e004]` |
| `0x00b95900..0x00b959ff` | 空闲 | 可继续追加 Hook |
| `0x00b95a00..0x00b95fff` | **上游已在用（非空闲！）** | 上游超级角色/地图/库存补丁代码，严禁覆盖（旧文档误记为「空闲 1.5 KB」） |
| `0x0064c2c9` | `CGameSocket` 接收缓冲扩容（`GMT5`） | `push 0x1fffe` (128 KB) -> `push 0x7fffe` (512 KB)，避免扩容商城+经典地图并发突发超过 `0x007902e1` 触发 `0x0d "! socket receive buffer overflow"` |

### 4. `.stock` 节区占用表（`0x00b9d000..0x00b9ddff`，RX，VirtualSize 已由 `0x190` 扩至 `0x0e00`）
| VA | 模块 | Hook 源点 / 说明 |
|---|---|---|
| `0x00b9d0f9` | 原版 `ConsumeItem` 包装处 | 被 `InfSupplyHook` Hook |
| `0x00b9d200..0x00b9d23f` | `MonCollisionHook` | Hook `0x005863a6`（`MonBase::OnBomberCollision`） |
| `0x00b9d240..0x00b9d27f` | `OnMonsterHitBomberHook` | Hook `0x0054d1cc`（`CGameStage::OnMonsterHitBomber`） |
| `0x00b9d280..0x00b9d2bf` | `OnDieHook` | Hook `0x0046dae4`（`CGOGameBomber::OnDie`） |
| `0x00b9d2c0..0x00b9d2ff` | `InfSupplyHook` | Hook `0x00b9d0f9`（跳过 `0x0065b990`，跳回 `0x00b9d186`） |
| `0x00b9d400..0x00b9d8ff` | `LiveStatHook` | 处理 `S136 "GMST"` `cmd=1..5`（掩码/属性/技能/全满/脚下掉宝 `0x0055fe7a` + `0x0055c96f`）；`GMT7` 起**零 `+0x56c` 写入**，cmd 1 只在 `g_gmPrev*AuraMask`/`g_gmPrevPassMask` 的 on→off 沿撤销 |
| `0x00b9d900..0x00b9d93f` | `PrepareBtnHook`（`GMT6`） | Hook `0x0051d2f2`：守卫 `CStagePrepare` 8 格按钮数组 `[eax*0x218 + esi + 0x36fc]`，非 `0..7` 且非 `0xd` 跳过写越界与 Random 强制覆盖（跳回 `0x0051d333`） |
| `0x00b9d940..0x00b9d95f` | `SafeBase07Hook`（`GMT6`） | Hook `0x00519b1e / 0x00519c36 / 0x00519ed6 / 0x0051a18e`：包装 `0x006b4b13`（`__thiscall ret 4`），将 `>= 8` 或 `< 0` 的 UI 铭牌/色板索引安全钳制为 `0`，不影响 `slot.bomberId` |
| `0x00b9d960..0x00b9d97f` | `ValidExtBomberHook`（`GMT6`） | Hook `0x006a7842 / 0x006a7be2 / 0x005ce3f3 / 0x005ceaa6`：替换 `0x0051969c`（仅允许 `type==2`），拒绝 `0xd` 后尾跳 `0x006b426d`（`__thiscall ret 4`）放行 `0..31` 所有有效 `BomberAttr` 扩展角色预览 |
| `0x00b9d980..0x00b9daf9` | `PrepareStageRefreshHook`（`GMT7`，Hook19 洞穴） | `0x00523157` 入口：`pushfd/pushal` → 三重身份核验（`[0x00993CCC]`、`+0xC0==0x0C`、`+0xB8==this`、`[this]==0x008A35D4`）→ 消费 `g_gmInvDirty` → `0x0051CECC(stage+0x2FA4)` → 8 格基础头像 + 库存 `0→1` 超人覆盖 → 回放原 6 字节序言并跳回 `0x0052315D` |

---

## 二、放水泡失败的两大实锤底层机制

### 1. 空格放泡主检查链（`0x006375bc..0x0063769d` 与 `0x0045f66e`）
- **水泡容量计数（`0x006375bc..0x006375f3`）**：
  - 取待确认放泡数：`eax = [0x00993e60]` -> `ebx = [[eax + 0xbc] + slot*4]`
  - 调 `CBombBag::GetActiveBombs()`（`0x0044baa8`）：遍历 `[esi+0x3c]`（上限 `[esi+0x40]`），累计 `[bomb+0x8] != 0 && [bomb+0xe4] == 0` 的水泡数
  - 调用 `CBombBag::GetMaxBombs()`（`vtable+0x4c`），比较 `activeBombs + pendingBombs >= maxBombs`，若 `jge 0x0063769d` 则返回 `0` 拒绝放泡。
  - 另见辅助函数 `0x0046daba..0x0046dae3`：读取 `[[0x00993cd4] + 0x3050][slot]` 并加上 `CBombBag::GetActiveBombs()`。
- **幽灵状态禁止放泡（`IsHollow`）**：
  - `CGOBomber::IsHollow()` 位于 `0x0045e495`，读取偏移 `+0x56c`（`m_nHollowTimer`），非 `0` 即返回 `1`。
  - 在 `0x0045f688`（`0x0045f66e..0x0045f6c2` 放泡前置判定）及 `0x0063732b` 均调用 `0x0045e495`：`test eax, eax; jne` 直接拦截放泡！
  - **历史 Bug 根因 1**：[ClientPatcher.java](../server/src/main/java/bnbemu/gm/ClientPatcher.java#L541-L547) 的 `BomberTickHook` 开启穿泡/穿箱时每帧把 `+0x56c` 锁为 `120`，导致开着穿泡时**100% 无法放水泡**。修复方向：穿箱只写 `+0x500 (m_fAbPassBox = 1)`，绝不长期锁死 `+0x56c`。

### 2. `S139 OnSetBomberEvent` 水泡槽位归属（`0x0054a4c0..0x0054a593`）
- `0x0054a551` 调用 `CGamePlay::CreateBomb`（`0x00534c3d` -> `0x004598ab`），会从 **`ownerSlot` 对应角色的 `CBombBag`**（`vtable+0x40`）申请水泡对象并计入 `GetActiveBombs()`。
- `0x0054a571` 仅判定 `[ebp-0x34]` 是否跳过 `[edi+0x3050][ownerSlot]` 递减（即 `flag1 & 0x40` 跳过的是 `pendingBombs` 计数，**不会跳过 `CBombBag` 活跃水泡槽位占用**）。
- **历史 Bug 根因 2**：[GmService.java](../server/src/main/java/bnbemu/gm/GmService.java#L1274-L1293) 的 `fireBombWave()` 以 `ownerSlot = 0`（玩家自身槽位）一次性下发 20~60 颗水泡；若有任意一颗坐标异常或连续点击未通过 `SetBombStateBatch` 完全释放，玩家的 `CBombBag` 活跃水泡计数即永久卡满导致整局无法放泡。修复方向：禁止用玩家自己的 `ownerSlot` 生成全屏波次水泡，或改用虚拟/非玩家槽位或原生地图销毁手段。

---

## 三、双字符串管理器与原生任务系统协议（`CStringTable` vs `CQuestStringMan`）

### 1. 两套完全独立的字符串系统
| 管理器 | 全局指针 VA | 对应本地文件 / 服务端来源 | 负责范围 |
|---|---|---|---|
| `CStringTable` | `0x00993e50` | `csysstr.ssd`（`0x004f8adb -> 0x006c406b`），服务端 `FirstInfoInit -> LocalSystemText` 推自 `zh-CN.tsv` | 大厅/房间通用提示、装备弹窗（`EquipIndividualItemNew`）、角色名与提示（`LuxuryKephi` @ `0x0089d798` 等） |
| `CQuestStringMan` | `0x0099b814` | **`qstr.ssd`**（`0x008bbc30`，RTTI `QuestStringMan@@` @ `0x0098b05d`） | 所有设置了 `NumberData.UseDBString = 1` 的原生任务脚本（如 `cWelcomeToBnB`），通过 `0x006c390f`（在 `0x004e8f1d` / `0x004eae92` 调用）查键 |

### 2. 下发任务翻译表的服务端包：`S67 (0x43)` 精确二进制规范
- **分发点**：`0x00502db9..0x00502ddf`（`0x39 -> +3=0x3c -> +4=0x40 -> +1=0x41(ShopCatalog) -> +1=0x42 -> +1=0x43 -> call 0x004f8ae7`）。
- **入口函数 `0x004f8ae7`**：先调 `0x006c3aa7` 清空表，再调 `0x006c3cad`（`CQuestStringMan::Load`）：
  1. 调 `Read1`（`0x0078f030`）读取 `uint8 hasBlob`；若 `== 0`，则仅从客户端目录读取本地 `[esi+0x44]`（`qstr.ssd`）并解析；
  2. 若 `!= 0`，调 `0x0078f1e0` 读取压缩 SSD 数据块（与 `csysstr.ssd` 相同 SSD 压缩包装格式），调 `0x006c3b5a` 解包进内存，并调 `0x006b8f7e` 落盘保存为本地 `qstr.ssd`。
- **内部明文数据结构（`0x006c3b5a`）**：
  1. `0x0078be30`：读取 `uint16 count`（条目总数）；
  2. 循环 `count` 次：
     - `0x0078ce60` 读 `key` 字符串（随后经 `0x0075c7e0` 转小写/规范化）；
     - `0x0078ce60` 读 `value` 中文文本；
     - `0x0057e47f` 插入 `std::map`。
- **上轮未译原因**：`zh-CN.tsv` 仅驱动 `CStringTable`（`csysstr.ssd`），从未下发过 `S67 (0x43)`，导致任务窗全显示 `WelcomeToBnB_*` 原始英文 Key。

### 3. 原生任务可用 `.luc` 清单与已有资源核查
- `2010 CA.exe` 内置引用了 4 个 `.luc` 脚本名：
  - `WelcomeToBnB.luc`（file `0x4a0904`）：`2010 fx.idd` 内含完整 `Quest/cWelcomeToBnB`（13,753 B）及全套动画图；`S78 ("WelcomeToBnB.luc") + S244 + S245 + C43` 已在实机日志（`8282..8299` 行）验证跑通到第 5 步！
  - `pcroomgift2.luc`（file `0x4a16b8`）：`2010 fx.idd` 已自带美术资源 `Quest/Event_2006_07_01*`（6 张），且 `057 Fx.idd` 内含完整明文 Lua 脚本 **`Quest/cPCRoomGift`**（19,531 B）。
  - `Novice.luc`（file `0x4a0804`）与 `NoviceMonster.luc`（file `0x4a07ac`）：`2010 fx.idd` 已自带完整 9 阶段引导图 **`Quest/KBNB_Novice_2008_12_10_*`**（约 21 项），仅缺 Lua 脚本（可据此还原）。
- **057 国服客户端升级奖励核查结论**：`057 CA.exe` 与 `057 Fx.idx` 中均**无**客户端内置升级奖励配置表；升级奖励（如 `Dialog/LayerPopUp_LevelUp` 与金币/道具发放）必须由服务端 `ProgressionService.java` 驱动。

---

## 四、官方商城 `fxstock.ini`（`S65`）、图标格式化与超级选角机制（已实锤）

- **`ShopCatalog` 编码铁律**：`ShopCatalog.CACHED_BLOB` 必须按 `ChannelsExtraInfoKt.ssdEncode(SsdCompressionKt.compressLargeSsd(buildBlock(items)))` 生成，`CATALOG_HASH` 须为 `adler32Zero(compressed, 5, compLen)`。当前扩容后共 **5,888 件商品**（`blob = 76,098 B`，`hash = 0x7eaecdd5`）。
- **商店页签与推荐位路由（实测 `0x00661504`、`0x00661825`、`0x00670732`）**：
  - `ShopItemEntry.category == 16` 映射至 **Tab 1（道具）SubTab 0（功能/角色）**；
  - `ShopItemTail.f7 <= -10000`（`0xFFFFD8F0`，例如 `-10100 - bomberId`）同时将商品置顶于 **Tab 0（推荐首页）**；
  - `tail.f9 == 1 && tail.f14 == 1` 为上架可见标志。
- **商店与背包图标精灵命名规则（实测 `0x0067688a`、`0x006769a0`、`0x008b6aec..0x008b6b78`）**：
  - `cat=16`（角色卡）：`Item/Bomber%d`（如 `Item/Bomber10`..`Item/Bomber31`）
  - `cat=14`（泡泡）：`Icon/Bomb%03dicon`
  - `cat=12`（角色装扮）：`Icon/CharDeco_%c%04dIcon`（`targetCharId = (ord(letter)-0x40)*1000 + num`）
  - `cat=18`（炫彩背景）：`Icon/ItemIDdeco_C%03d`（3 位补零对应 `EmoTE` 内 `IDDeco_C%03d`）
  - `cat=3`（表情）：`Icon/Emotion_%c%03dIcon`
  - `cat=28`（等级背景）：`Icon/GradeDeco_S%03dicon`
  - `cat=29`（天梯边框）：`Icon/LadderDeco_%c%03dicon`
- **房间右侧 3×3 超级角色映射与选角同步（实测 `0x00672024`、`0x0065975c`、`0x0051ca32`）**：
  - 右侧 3×3 网格图标按 `0x00672024(playerIdx, baseId)` 从 `equipSlot = 144 + baseId`（`baseId ∈ 0..7`）解析超级角色（`0->14, 1->18, 2->17, 4->10, 6->12, 7->11`），但点击时 `0x0051ca32` 发送的 `C87 SelectBomberReq` 始终携带基础 `baseId (0..7)`；
  - 服务端在 [GmBootstrap.java](../server/src/main/java/bnbemu/gm/GmBootstrap.java) 拦截 `C87` 并经 `CharacterRegistry.resolveEquippedBomberForBase()` 映射后广播 `SlotBomber`，同时在 `C273 ChangeEquipReq` 拦截 `equipSlot >= 152` 的扩展角色卡改为立即切角，彻底消除左右不一致。

---

## 五、`.idd / .idx` 二进制结构、314 角色复用与 `057` 地图重映射规格

- **通用编解码库**：[idd_codec.py](../tools/client-repair/idd_codec.py)（已实现 100% 字节级无损回环）。
- **`.idx` 精确头部格式（实测 `CA.exe 0x007686c0`）**：
  - `magic`（`fx.idx = 0x719cab30`，`CharTE.idx / EmoTE.idx = 0x05b201fc`）、`f1 = 15 (0x0f)`、`count1 = true_count ^ f1`、`f3 = true_count ^ nlen0`。条目名 `< 128 B` 且按 `name.lower()` 升序排列。
- **`.idd` 数据加解密与强制 CRC 校验（实测 `CA.exe 0x00766fe3..0x0076706b`、`0x0076846c..0x007684b2`、`0x0075d3a0 / 0x0075d440`）**：
  - 以 `entry.flags` 为初始密钥执行 4 字节明文反馈 XOR；**末尾不足 4 字节（`len % 4`）同样与最后一个明文 dword `prev` 做逐字节 XOR**；
  - 若 `entry.flags != 0 && entry.crc != 0`，`CA.exe 0x0076849b` 调用 `0x0075d440(flags, plain, len)`（MSB-first CRC32，多项式 `0x04C11DB7`，初始值为 `entry.flags`）并与 `entry.crc` 比对，不符则直接加载失败并触发 `CrashDlg`！凡修改过加密条目（如 `Attr/BomberAttr`、`ObjectTable/ObjectTable`、重映射地图），必须同步重算 `idd_codec.compute_idd_crc(flags, plain)`。
- **`Attr/BomberAttr` 与 30 稳定角色映射**：
  - 保持原版 `32 × 57 B = 1,824 B`（零修改 `CA.exe 0x006b4820` 循环上限 `0x20`），复用空闲 NPC 槽位：`21 = Character/C14`（海盗船长）、`22 = Character/C15`（圣诞老人）、`23 = Character/C17`（超级葱头）、`24 = Character/C16`（赤眼武道家）；同时为 `C14/C15/C16/C23/C24` 补全 `BlinkSmall_ALayerStatic/Adjust`，修复 `30=C23 布朗熊`、`31=C24 可妮兔`。
- **`ver=1000` 经典 `057` 地图重映射与 `FxdynMapInfo` 热注入规格**：
  - `ver=1000` 地图明文结构：`76 B header + nSpawns*8 + 4 B zero + w*h*8 grid + string tail`，每个格子的 `(i32 groundObjId, i32 blockObjId)` 是 `ObjectTable/ObjectTable` 的 0-based 索引；
  - `057` 与 `2010` 的 `ObjectTable` 索引存在偏移，搬运必须按 `ObjectTable` 对象名重映射至合并后的 `2010 ObjectTable`（保留 `0..2169` 原索引不动，追加 +111 项缺失 `057 Tile*`）；
  - 服务端 `bnbemu.data.FxdynMapInfo` 对 `/data/local-map-expansion.json` 硬编码了 `check(expansion.size == 109)` 与 `latin1` 断言，因此必须保留原版 `local-map-expansion.json`（109 条），由 [ClassicMapRegistry.java](../server/src/main/java/bnbemu/gm/ClassicMapRegistry.java) 启动时读取 `/data/cn_classic_maps.tsv` 原子更新 `FxdynMapInfo` 全部 5 个 `Lazy` 委托及 `LocalChineseNames.officialMapNames`。
  - **桶 6（`cat=16` 角色卡）24 槽位硬上限与 `MyPage` 限制（`0x00658941`、`0x0067884e`、`0x005f5738`）**：`cat=16` 映射至桶 `6`（起始槽位 `6 * 24 = 144`，上限 `24` 格即 `144..167`），`targetCharId >= 24` 会被客户端静默拒购；故 16 张扩展卡统一映射为 `equipSubIdx = 8..23`（槽位 `152..167`），同时 `skinId` 保留真实 `bomberId`。`MyPage` 仅绑定桶 `5/7/8/9/10/11`，不展示桶 `6`，穿戴/卸下由服务端 `/api/characters/equip` 与聊天指令 `/equip` `/unequip` 接管。
  - **地图树顺序分组规则、压缩校验与 `CMapResourceList` 索引铁律（`0x0051f485 -> 0x00566c64`、`0x00567467`、`0x0078bb71`）**：`fxdynmapinfo.ssd` 按顺序挂载，`subtype=6`（激战）或 `subtype=1`（PvP）文件夹标题归属其后所有 `subtype=0` 子图直到下一个标题；`DynamicMapInfo` 须经 zlib 压缩且 `mapHash = adler32Zero(compBlock, 5, payloadLen)`；**尤为关键的是 `FxdynRecord.sortOrder`（即 `SelectMapReq` / `GameStartMapInfo` 中的 `themeId`）实质是客户端 `fx.idx` 中 `Map/*` 条目按 `fx.idx` 顺序的 0-based 下标**——`CA.exe 0x0051f4af` 开局强制校验 `_strnicmp(serverName, [0x993e5c]->entries[sortOrder], len) == 0`，不符则立刻弹出 `InvalidMapReturnToLobby`（“地图加载失败，请重新选择地图。”）。扩容 `fx.idx` 后（274 -> 623 张地图），[ClassicMapRegistry.java](../server/src/main/java/bnbemu/gm/ClassicMapRegistry.java) 启动时实时解析 `client/fx.idx` 为全部 728 条记录重算 `sortOrder` 即可 100% 永不错位。

---

## 六、2026-11-28 实机诊断新增底层实锤（已随 Batch 1~4 全量修复落地）

### 1. 314 移植角色（`C14/C15/C16/C17`）触发 `Runtime Error!`（`0x40000015 @ 0x0072c2d5`）的完整调用链
- **异常终点**：`0x0072c2d5` 位于 `std::terminate()`（`0x0072c2a2 -> call 0x0072f084(abort) -> call 0x0072cae1`），由 `SetUnhandledExceptionFilter`（`0x0073a40b..0x0073a44d`）在捕获到未处理 C++ 异常（`0xE06D7363`，`_CxxThrowException = 0x0071e091`）时调用。
- **角色模板查找与抛错链路**：
  1. `0x004f6b51 / 0x004f6980`（房间槽位外观刷新）调用 `0x00679450` -> `0x006b426d(bomberId)` 确认 `[CBomberAttrMan + bomberId*0x19c + 0x204] != 0` 后，取 `[+0x6c]` 路径（如 `Character/C14`）传入 `0x00458322` 拼出 `Character/C14_A` / `_B` / `_C`（以及 `Attr/BomberAttr` 加载时在 `0x006b4924..0x006b49a4` 预拼的 `_Display`、`_Portrait`、`_Emotion`）。
  2. `0x006794d5` -> `0x00458e70` -> `0x00458425` -> `CCharSpriteCache::GetOrBuild`（`0x0047f6e9 -> 0x0047ed2f`）按名查找 `ObjectTable/ObjectTable`（加载于 `0x0047e225..0x0047e3a1`）。
  3. 若条目缺失（实测当前 `2010 ObjectTable` 中 `C14/C15/C16/C17` 均为 `0` 条，而原生 28 个角色含 `C23/C24` 全齐），`CGameObjectTemplate` 动画向量为空，后续调用 `CGameObjectTemplate::GetAnimCount(idx)`（`0x0047bf20..0x0047bfbb`）检查 `idx >= animCount` 直接抛出 **`CSysException("CGameObjectTemplate::GetAnimCount(%d): %s")`** 导致进程终止。
- **`ObjectTable` 角色描述二进制格式（实测 `0x0047e7e0..0x0047e9fd`）**：
  - `u32 animCount`，随后循环 `animCount` 次：`u32 labelLen + labelBytes + u32 spriteNameLen + spriteNameBytes + u32 frameCount + frameCount * (u32 frameIdx, u32 duration)`。
  - `2010` 角色标准为 `_A = 76` 组动画（`00 Blink .. 75`）、`_Display_A = 1` 组（98 B）、`_Portrait_A = 2` 组（225 B）；`314` 中 `C14_A / C15_A / C17_A` 为 90 组（多出末尾 14 组 314 独有模式动画，前 `0..75` 与 2010 一一对齐），`C16_A` 本身即为 76 组。追加至 `ObjectTable` 末尾（`>= 2281`）不会影响任何现有地图 `ObjectTable` 索引（`0..2280`）。

### 2. 等待房间右侧 3×3 选角格子缓存与 `op 198 UserInventory` 刷新机制（已双轮实锤）
- **`S198` 本身就会清空桶 `4..12`（含桶 6）**：
  - 真实 `S198` 路径为 `0x004f9416 -> 0x0067601d -> 0x006757a6`；`0x00676076` 调两份库存的虚表 `+0xc -> 0x0065c350`，清空桶 `4..12` 各 24 格（覆盖 `144..167`），随后按包重建并经 `0x00675915 -> 0x00671c3a` 重算两名本地玩家的 8 格映射。因此服务端下发完整 `S198` 即可自动清空已卸槽位，无需客户端额外清槽。
- **`CPrepareStage` 身份校验、刷新回调与精灵生命周期（`GMT7` 依据）**：
  - `CMainWnd*` 位于 `[0x00993ccc]`（`0x0069292f` 写入）；`[CMainWnd + 0xb8]` 为当前阶段指针，`[CMainWnd + 0xc0]` 为阶段号（等待房间 = `0x0c`）；
  - `CPrepareStage` **主虚表为 `0x008a35d4`**（`0x00529aaa` 写入），`0x008a35a0` 仅为 `stage + 0x2f6c` 处的次虚表（`0x00529ac4`）；
  - 逻辑更新回调：主虚表 `+0xa4 -> 0x0051cc1b` 每约 30 ms 在 `0x0051cc77` 调用虚表 `+0x1b8 -> 0x00523157`，适合作为安全消费 `S198` 刷新标志的落点（需三重核验 `[0x00993ccc]` 非空、`+0xc0 == 0x0c`、`+0xb8 == this` 且 `[this] == 0x008a35d4`）；
  - 映射表 `[stage + 0x2fa4]` 由 `0x0051cecc` 更新；8 格头像位于 `[stage + 0x36a8 + i*0x218]`（`i=0..7`），精灵由 `CImageLib`（`0x0075e980 -> 0x0075ec60`）返回借用 `CDataI16*`，切阶段时由 `0x006922ca -> 0x0075ea10` 统一清理释放，覆写指针零泄漏；刷新时须先铺 `Etc/SelChara00..07` 基础头像，再按库存 `0 -> 1` 叠加超人覆盖。

### 3. `S139` 清箱水泡标志修正与引擎原生公共池 `owner 9`
- `0x0054a53a` 将 `[ebp-0x4c]` 整块结构传给 `CreateBomb (0x00534c3d)`：
  - `flag1 & 0x40` -> `struct+0x18` -> 写入 `bomb+0xe4`（`0x0045abfa..0x0045ac04`），使 `0x0044bad1 (GetActiveBombs)` 跳过计数，同时 `0x0054a571` 跳过待确认递减；
  - `flag1 & 0x80` -> `struct+0x14` -> 写入 `bomb+0xcc`（`0x00459baf` 读取）；
  - `flag1 & 0x0f` -> `struct+0x10` -> 写入 `bomb+0xb4`（`0x005649e2..0x00564a04` 爆炸威力读取）。
- **彻底隔离玩家实体池**：标准关卡加载成功后 `0x00559613 -> 0x005329d1` 在 `0x00532a68..0x00532a8a` 注册 `owner 9`（`CBombOwnerNotBomber`，`ownerTable[+0x24]`，自带 `0x72 = 114` 个独立水泡实体槽）。`S139`（`0x00533d7a`）与 `S138`（`0x00534338`）共用该表，GM 清箱统一使用 `owner 9` 即可 100% 零占用玩家水泡池。

### 4. 其他二轮核验钉死项
- **装饰对象表缺项**：`EmoTEObjectTable` 缺 33 条扩展表情（`C00..C07 H057..H060` + `C07 H065`，缺失时 `0x0046c4ae -> 0x0046c472` 静默无动画，314 原表 1,230 帧均有效）；`CharTEObjectTable` 缺 7 款水泡（`Bomb542/543/544/545/632` 在 314 为小写键名 `BombDeco/bomb542` 等，36 帧均有效；`Bomb067/068` 仅有 4 帧精灵，按 71B 标准 4 帧模板合成；缺模板时 `0x0045accf -> 0x0045ad84` 回退普通蓝泡）。
- **`ConnectedTo` / `ConnectedTo2` 词条安全**：实测 `0x005d8aaf / 0x005e7a67 -> 0x004a5135`（1 个 `%s`）与 `0x004ea3b3 / 0x005d9000 / 0x005e7ff7 -> 0x004e505b`（2 个 `%s`）均与现有中文词条完全匹配。
- **`LocalShopStore.account()` 读档 5 项硬不变量**：`lucci >= 0`；`itemId > 0 && 1 <= count <= 65535`；去重种类 `<= (含 20069 ? 178 : 128)`；`equip.0/1` 槽位 `0..254` 且 `itemId in items`；`0 <= experience <= 12,977,950`。
- **上游 `FxdynMapInfo` 直接读 `records` 唯一生产调用点**：`CreatePracticeSessionReq.kt:49`（其余 5 处均读 `gameRecords / packetBlob / mapHash`），因此 `ClassicMapRegistry` 必须同步替换 `records$delegate`。

### 5. `GMT7` 施工中重新逐字节核实的调用约定（2026-11-28，Capstone 实测）
- **`0x00675915` 只有 5 字节**：`e8 20 c3 ff ff` = `call 0x00671c3a`（`ecx` 已由 `0x00675913: 8b ce / mov ecx,esi` 就位），返回地址 `0x0067591a`。旧文档「0x00675915 = mov ecx,esi; call 0x00671c3c」偏差 2 字节，已纠正；Hook18 因此按 5 字节跳板（无 nop 尾巴）。
- **`0x00523157` 是 `CPrepareStage::Update` 真入口**：`55 8b ec 56 8b f1`（`push ebp; mov ebp,esp; push esi; mov esi,ecx`）+ `0x0052315d: e8 ... / call 0x521b89`；由 `0x0051cc77` 以 `mov edx,[edi]; push eax; mov ecx,edi; call [edx+0x1b8]` 调用（主虚表 `0x008a35d4 + 0x1b8 = 0x008a378c -> 0x00523157`，已读 vtable 实测）。
- **等待房间 8 格头像由两遍原生循环填充**（`0x005225cd` 起）：第一遍无条件写 `Etc/SelChara%02d` 到 `[stage+0x3854+i*0x218]`（`i=0..7`）；第二遍 `inv=0..1`（`0x0052268c`，`cmp [ebp-0x134],2`）经 `[0x00993e68]->0x006711e5(inv)`、`0x0065975c(i)` 取 `bomberId`，校验 `[0x00993c4c]->0x0051969c` 后把该角色的精灵写进 `[stage+0x36a8+i*0x218]`。两处偏移相差 `0x1AC`，属**同一个 0x218 步长槽位结构的不同字段**。
- **`0x004d71b7` = `stlp_std::string* GetName(int bomberId)`（`__thiscall ret 4`，`ecx=[0x0099548c]`）**：`> 0x1f` 返回全局空串 `0x009956b8`，否则返回 `ecx + 0x30c + id*0x18`。单条 `stlp_std::string` 恰为 **0x18 字节**。
- **STLport 字符串 SSO 取 `c_str` 的权威写法**（`0x00402380`、`0x00b95400`、`0x00b95800` 三处一致）：`lea edx,[s+0x10]; cmp [s+0x14],edx; mov eax,[s+0x10]; je .sso; mov ecx,[s]; .sso:` —— 即 **`[s+0x14]==s+0x10` 时 cstr = s 本身（SSO 缓冲在偏移 0），否则 cstr = `[s]`**；长度 = `[s+0x10] - cstr`。
- **`0x0075e980` 不是工厂，而是 `mov eax,[0xa37944]; ret` 的取单例函数**（不弹栈）；真正的取图是紧跟其后的 `0x0075ec60`（`__thiscall`，`ecx=CImageLib*`，栈上 4 个 cdecl 参数，尾巴 `ret 0x10`）。所以原生写法是 `push 0; push 0; push 0; push cstr; call 0x0075e980; mov ecx,eax; call 0x0075ec60`，由 `0x75ec60` 一次清 16 字节。
- **`0x0051cecc`（`ecx = stage+0x2fa4`）的证据**：唯一调用点 `0x0052568f` 为 `lea ecx,[ebx+0x2fa4]; call 0x0051cecc`；其为 `__SEH_prolog` 保护型函数（`0x0071db4c` 会 `push ebx/esi/edi`，`0x0071dc24` 恢复），因此 **esi/ebx/edi 调用后保持不变**，可在洞内长期持有 `stage`。
- **水泡 owner 校验链**：`0x00533d7a(ownerSlot)` 取 `[stage+0xc][slot]`，上界来自 `0x00533513 -> [[0x9dc68c]+0x20]`；`S139` 处理体 `0x0054a521..0x0054a532` 对 `ownerSlot < 0` 或 `> count` 走错误分支 `0x00549c35`。`CBombOwnerNotBomber` 在 `0x00532a68..0x00532a8a` 建立并 `push 0x72`(114) 初始化实体槽，索引 **9** 与 `ownerTable[+0x24]` 对应。
- **`GMTM` 计时语义**：`[board+0x3e004]` = 上限 ms，`0x00532840(board+0x3e008)` = 该板已运行的毫秒数，`GetRemaining = 上限 - (已耗 - [board+0x3e03c])`（`[+0x3e03c]` 在原生 `.text` 中零引用，实际恒 0）。因此「剩余 ms」必须写成 `上限 = 已耗 + 剩余ms`。
- **`.local 0x00b95a00..0x00b95fff` 非空闲**：`pushfd/pushal` 开头、`ret 8` 结尾的上游补丁代码（库存/角色相关）已占用 370 字节；`GMT7` 新代码一律放在 `0x00b95820` / `0x00b95860` / `.stock 0x00b9d980`。
- **主控 Capstone 复核纠偏（`GMT7` 最终实装字节规格）**：
  - `0x0065975c(baseSlot)` 在无覆盖卡时执行 `0x0065978c: mov eax, esi; ret 4` 返回**基础角色 ID `0..7`**（非 `-1`）；因此 Hook 19（`0x00b9d980..0x00b9db13`，403B）在第二遍遍历 `inv = 0..1` 时必须先经过三道过滤（`cmp eax, ebx; je 0xb9daef` / `cmp eax, 8; jb 0xb9daef` / `cmp eax, 0xd; je 0xb9daef`），再调 `0x51969c || 0x6b426d`，避免单人模式下空 2P 库存把 1P 超人头像抹回基础头像；
  - `GmtmTimerCave`（`0x00b95860..0x00b958f5`，149B）在至少一个 board 存在时，同步把重定基准算出的上限 `elapsed + remainingMs` 写入 `g_gmMs [0x00b95684]`（仅双 board 皆空时才写入原始 `remainingMs`），避免后续 `SetRoundTimerThunk` 回写旧剩余值导致倒计时瞬间归零。

- **实机热修 1 底层实锤（`GMT8`，2026-11-28 21:57，Capstone 实测）**：
  - **`0x0045f8f8`（`CGOGameBomber vtable + 0x160`）实为 `CanDropBomb()`**（全部 3 个角色调用点：`0x0063744b` 空格放泡、`0x0046dfe8` 常规放泡、`0x005bd8cf` 坐骑放泡），`GMT8` 已彻底还原为原版 `56 8b f1 8d 4e 08`；
  - **真正的 `CanBeTrapped()` 是 `0x0045f66e`（`vtable + 0xf8`）**（被水柱命中 `0x0056208a / 0x00562166` 调用，紧随其后为 `vtable + 0xf4 = 0x00466ff1 OnHitByWaterWave`）；`GMT8` 将 Hook 8 移至 `0x0045f66e -> 0x00b956b0`（5B 跳板，洞穴 `0x00b956b0..0x00b956dc` 共 44B，无敌返回 `0`，原路执行 `mov ecx, esi; mov eax, [esi]; jmp 0x0045f673`）；
  - **`0x0065d55f`（`S198` 入库）忽略 `cat == 16` 的 `slot == 0xFF`**：`0x0065d5ac: cmp al, 0x10; je 0x65d686` 位于 `0x0065d61f (cmp al, 0xff)` 之前，导致未穿戴但存在于 `S198` 中的 `slot=255` 角色卡仍会被塞回桶 6 `[CUserInventory+0x70a0+subIdx*0xc8]`；由服务端出站 `S198` 过滤器剔除未穿戴角色卡即可让卸卡后桶 6 干净清空、Hook 19 即时恢复基础头像。
- **实机热修 2 底层实锤（`GMT9`，2026-11-28 22:30，Capstone + Nexon 调试串实测）**：
  - **`0x0045f66e` (`vtable+0xf8`) 与 `0x0046d959` (`vtable+0x1d4`) 均非受击门控**：前者仅在 `CGameMap::Render (0x0056208a / 0x00562166)` 调用，后者仅在 `m_nSuperManTimer (+0x5f0)` 归零时 (`0x0046956f / 0x00460c93`) 触发 `OnSuperManEnd`；`GMT9` 已将 `0x0045f8f8`、`0x0045f66e`、`0x0046d959` 三处全部还原为原版字节。
  - **真正的水柱与陷阱受击门控**（均原生校验 `[esi+0x5b4] m_nInvincibleTimer`，不闪烁、不拦放泡与捡道具）：
    - **`0x0046040d` (`CGOBomber::CanBeHitByWave`, `vtable+0x94`)**：被 `CGameStage::CheckWaterWaveHit (0x0054c8b3 @ 0x0054c8c8)`（水泡与地图脚本炮弹困泡发 `BomberActionReq 0x20`）、3 个派生覆盖 (`0x574385 / 0x58ca6e / 0x5ba4c4`) 及 55+ 怪物/地图陷阱调用；`GMT9` Hook 8 改挂此处（6B `56 8b f1 8d 4e 08` -> `0x00b956b0`, 43B, 原路回放 `lea ecx,[esi+8]; jmp 0x00460413`）。
    - **`0x0045d11c` (`CGOBomber::CanBeHitByHazard`, `vtable+0x98`)**：被 `CGameStage::CheckBomberObjectCollision (0x0054e4ec @ 0x0054e5cf)`（Boss/怪物/陷阱体碰撞，发 `0x7f` / `BomberActionReq 0x20`）、3 个派生覆盖 (`0x5743a3 / 0x58ca8c / 0x5ba4e2`) 及 15+ 碰撞检查调用；`GMT9` Hook 9 改挂此处（9B `56 8b f1 8d 8e b4 05 00 00` -> `0x00b956e0`, 46B, 原路回放 `lea ecx,[esi+0x5b4]; jmp 0x0045d125`）。
  - **官方 Nexon `CGOBomber` 调试串核实**（`0x0045f261..0x0045f390` & `.rdata 0x00892600..0x00892840`）：`+0x500 = m_fAbPassBox`（`0x0056133d` 跳过可破木箱 `+0x1ca66c`，仍阻挡不可破坏墙 `+0x192350/+0x1d2058` 与水泡 `0x55e1c8`）、`+0x50c = m_fAbThrowBomb`、`+0x518 = m_fAbNotEatItem`、`+0x548 = m_nAutoIgniteBombTimer`、`+0x554 = m_nReversedDirTimer`、`+0x560 = m_nMoonWalkTimer`、`+0x56c = m_nHollowTimer`、`+0x5b4 = m_nInvincibleTimer`、`+0x5f0 = m_nSuperManTimer`。`GMT9` 同步增强 `LiveStatHook (0x00b9d400)` `cmd=1` 即刻写入 `+0x5f0=180` / `+0x500=1` 并保留 `g_gmPrev*Mask` 的 on→off 撤销。

---

## 七、Batch 4（登录器 / 前端 / 服务端接口）终验契约（2026-11-28，**无二进制改动**）

- **`GET /api/status`** 现返回：`installRoot`（规范化绝对安装目录，如 `<GameRoot>`，由 `ClientPatcher.resolveCaPath()` 的祖父目录推导）、`instanceId`（`pt-<pid>-<hex>`，JVM 启动时生成一次）、`mapRecords`（`FxdynMapInfo.getLocalizedRecords()` 全量记录数，合并后 728）；`mapCount` 仍只统计 `flag==0` 的可玩地图（579），`itemCount` 6,211。
- **`POST /api/player/mods`** 双形态：
  - 单字段：`{"field":"god|aura|antiDevil|pass|passBox|infSupply|autoFull|monsterDrops|killMode","enabled":bool,"slotMask":int(缺省1),"value":"bomb|animated"}` —— 仅改这一项，掩码类用 `slotMask` 置/清位（`god/aura/antiDevil/pass`）；
  - 整组：原 `godMask/auraMask/antiDevilMask/passMask/autoMaxOnStart/infiniteSupplies/monsterDropsEnabled/defaultKillMode` 仍可用（向后兼容）。
- **`POST /api/match/infinite-time`** `{"enabled":bool}`：只翻转 `UNLIMITED_TIME`，时长取 `customAiBattleSec/customMonsterSec`（缺省回落 180/120），回房延迟取 `Room.getReturnToRoomDelayMs$bnb_emu()`（默认 10000ms），因此**永不携带**隐藏表单默认值；下发仍走 `GmTimerSyncPkt(mode, 剩余ms)`（见第六节 GMTM 语义）。
- **补丁状态缓存**：`ClientPatcher.checkTimerPatch(Path)` 以 `绝对路径|文件大小|最后修改时间(ms)` 为键缓存完整结果，`applyLaaLocked` / `applyTimerPatchLocked` 成功后显式 `invalidatePatchStatusCache()`；`/api/status` 每 2s 轮询由「读 4 次 7.26MB EXE」降为 0 次（实测 238/6/4/3/3 ms）。
- **启动器防错连**：`GameHostService.VerifyOwnServerAsync()` 在 3838/47611/48080 任一被监听时请求 `/api/status`，`installRoot` 缺失 → 视为「非本目录/旧版本」拒绝连接；与本目录不一致（`Path.GetFullPath` + 去末尾斜杠 + 大小写不敏感比较）→ 输出对方路径并拒绝连接；一致才认作就绪。
- **本次未触碰 `CA.exe`**：终验时 `client\CA.exe` 仍为 21:00:22 的 `GMT7` 产物（7,258,112 B），`CA.exe.bak` 仍为 2026-11-24 15:03:39；第三节的全部 Hook 地址与字节规格保持有效。**（Batch 4 终验之后，实机热修 1 已将 `client\CA.exe` 原子升级为 `GMT8`，见第六节「实机热修 1 底层实锤」与 `HANDOFF.md` 第 11 节。）**
