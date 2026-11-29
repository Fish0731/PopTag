"""
GMT9 补丁自动化验收工具（可反复执行，供主控复核）：

用法：
    python tools\\verify_gmt7_patch.py                      # 打临时副本 + 全量 Capstone 校验
    python tools\\verify_gmt7_patch.py <client\\CA.exe>      # 额外校验真实客户端与"从 CA.exe.bak 现打"逐字节一致

流程：
1. 从原版永久备份 CA.exe.bak 与当前 client\\CA.exe 各复制一份临时副本，
   运行 ClientPatcher.applyTimerPatch(Path)；
2. 校验两条路径产出的 .text / .local / .stock 字节完全一致，且幂等重打不破坏；
   若目录里留有 GMT7 / GMT8 镜像快照（ca_gmt7_fixture.exe / ca_gmt8_fixture.exe），
   额外校验「原地 GMT7 -> GMT9」「原地 GMT8 -> GMT9」与「CA.exe.bak -> GMT9 现打」整文件逐字节一致；
3. 校验魔数为 GMT9、LAA=true、.stock VirtualSize 已扩到 0x0e00；
4. GMT9 的核心回归（本次热修，纠正 GMT8 挂错门控）：
   - 三处历史错挂位点必须全部还原为原版：
     * 0x0045f8f8 (CGOBomber::CanDropBomb)   56 8b f1 8d 4e 08
     * 0x0045f66e (CGOBomber::CanBeTrapped，实际只在 CGameMap::Render 调用)  56 8b f1 8b 06
     * 0x0046d959 (CGOGameBomber::OnSuperManEnd，m_nSuperManTimer 归零回调)  6a 20 b8 ab 06 80 00
   - Hook 8 改挂真正的 0x0046040d (CGOBomber::CanBeHitByWave, vtable+0x94) -> 0x00b956b0，6 字节 jmp+nop；
     洞穴必须原样回放 prologue 语义并以 `lea ecx, [esi+8]` + `jmp 0x460413` 回到原函数；
   - Hook 9 改挂真正的 0x0045d11c (CGOBomber::CanBeHitHazard, vtable+0x98) -> 0x00b956e0，9 字节 jmp+nop；
     洞穴必须以 `lea ecx, [esi+0x5b4]` + `jmp 0x45d125` 回到原函数；
   - 两个洞穴都 <= 48B（0x00b956b0..0x00b956e0 / 0x00b956e0..0x00b95710）；
5. 用 Capstone 逐条反汇编其余全部 Hook 跳板与代码洞，核验：
   - 跳转 / 调用目标精确、尾部填充全是 nop；
   - Hook 19 的 pushfd/pushal/sub esp -> add esp/popal/popfd 栈平衡与原 6 字节序言回放；
   - Hook 18 完整回放原 `call 0x00671c3a` 再置 g_gmInvDirty，并跳回 0x0067591a；
   - GMTM 洞穴以「已耗时间 + 剩余毫秒」重定基准（0x00532840 两次、add eax,[esp] 两次），
     且 [0xb95684] 与重定基准后的上限一致（主 board 存在时写 newLimit，两 board 皆空才写原始 remaining）；
   - Hook 19 第二遍覆写必须跳过 bomberId == slotId / < 8 / == 0x0d 的槽位，三处跳过均落到 inc ebx；
   - LiveStatHook / BomberTickHook 中不存在对 +0x56c (m_nHollowTimer) 的任何写入；
   - LiveStatHook cmd=1 既保留 g_gmPrevAuraMask / g_gmPrevPassMask 的 on->off 撤销，
     也必须对该槽位「即刻写入」+0x5f0 = 180 与 +0x500 = 1。
"""
from __future__ import annotations

import shutil
import subprocess
import sys
from pathlib import Path

import capstone
import pefile

GAME_ROOT = Path(r"E:\单机\PopTag-2010-Local-v2026.11.24-drawfix")
CA_BAK = GAME_ROOT / "CA.exe.bak"
CA_CUR = GAME_ROOT / "client" / "CA.exe"
PROJ_ROOT = Path(r"E:\单机\泡泡堂")
TEST_DIR = PROJ_ROOT / "build" / "patch-test-gmt7"
JAVA_EXE = GAME_ROOT / "runtime" / "bin" / "java.exe"
JAVAC_EXE = GAME_ROOT / "runtime" / "bin" / "javac.exe"
BUILD_CLASSES = PROJ_ROOT / "build" / "classes"
SERVER_CLASSES = GAME_ROOT / "server" / "classes"
SERVER_LIBS = GAME_ROOT / "server" / "lib" / "*"

HARNESS_JAVA = r"""
import bnbemu.gm.ClientPatcher;
import java.nio.file.Path;
import java.util.Map;

public class PatchHarness {
    public static void main(String[] args) throws Exception {
        for (String p : args) {
            Path path = Path.of(p);
            Map<String, Object> before = ClientPatcher.checkTimerPatch(path);
            ClientPatcher.applyTimerPatch(path);
            Map<String, Object> st = ClientPatcher.checkTimerPatch(path);
            Map<String, Object> r2 = ClientPatcher.applyTimerPatch(path);
            System.out.println("PATCHED=" + path + " from=" + before.get("version") + " ver=" + st.get("version")
                + " gmt7=" + st.get("gmt7Enabled")
                + " gmt8=" + st.get("gmt8Enabled")
                + " gmt9=" + st.get("gmt9Enabled")
                + " compatible=" + st.get("compatible")
                + " idem=" + r2.get("version"));
            if (!"GMT9".equals(st.get("version"))
                || !Boolean.TRUE.equals(st.get("gmt9Enabled"))
                || !Boolean.TRUE.equals(st.get("gmt8Enabled"))
                || !Boolean.TRUE.equals(st.get("gmt7Enabled"))
                || !Boolean.TRUE.equals(st.get("compatible"))
                || !"GMT9".equals(r2.get("version"))) {
                System.exit(2);
            }
        }
    }
}
"""

MD = capstone.Cs(capstone.CS_ARCH_X86, capstone.CS_MODE_32)


def decode(pe, va, max_len):
    ib = pe.OPTIONAL_HEADER.ImageBase
    return pe.get_data(va - ib, max_len)


def decode_cave(pe, va, max_len):
    """Decode a code cave from its exact entry until the first ret/jmp."""
    raw = decode(pe, va, max_len)
    out = []
    total = 0
    for ins in MD.disasm(raw, va):
        out.append(ins)
        total += len(ins.bytes)
        if ins.mnemonic in ("ret", "jmp"):
            return out, total
        if total > max_len:
            break
    raise AssertionError(f"cave 0x{va:08x} did not terminate within {max_len} bytes: "
                         + "; ".join(f"{i.mnemonic} {i.op_str}" for i in out))


def decode_body(pe, va, max_len, stop_text="ret 4"):
    """Linear-decode a cave that contains internal (forward) jumps, up to its final epilogue instruction."""
    raw = decode(pe, va, max_len)
    out, total = [], 0
    for ins in MD.disasm(raw, va):
        out.append(ins)
        total += len(ins.bytes)
        if f"{ins.mnemonic} {ins.op_str}".strip() == stop_text:
            return out, total
        if total > max_len:
            break
    raise AssertionError(f"cave 0x{va:08x} did not reach `{stop_text}` within {max_len} bytes: "
                         + "; ".join(f"{i.mnemonic} {i.op_str}" for i in out[-8:]))


def texts(insns):
    return [f"{i.mnemonic} {i.op_str}".strip() for i in insns]


def expect(cond, msg):
    if not cond:
        raise AssertionError(msg)


def check_image(data: bytes, label: str) -> None:
    print(f"===== verifying {label} =====")
    pe = pefile.PE(data=data, fast_load=True)
    ib = pe.OPTIONAL_HEADER.ImageBase
    sec = {s.Name.decode("ascii", "ignore").strip("\x00"): s for s in pe.sections}
    expect(sec[".stock"].Misc_VirtualSize >= 0x0e00,
           f".stock VSize too small: 0x{sec['.stock'].Misc_VirtualSize:x}")
    expect(pe.FILE_HEADER.Characteristics & 0x0020, "LAA (IMAGE_FILE_LARGE_ADDRESS_AWARE) not set")
    print("  [PASS] LAA = true, .stock VirtualSize = 0x%x" % sec[".stock"].Misc_VirtualSize)

    magic_off = pe.get_offset_from_rva(0x00b95688 - ib)
    expect(data[magic_off:magic_off + 4] == b"GMT9", f"magic != GMT9: {data[magic_off:magic_off+4]!r}")
    print("  [PASS] magic = GMT9")

    # GMT9 P0: the three historic hook sites must be back to their untouched vanilla bytes.
    legacy = [
        ("0x0045f8f8 CanDropBomb", 0x0045f8f8, "568bf18d4e08"),
        ("0x0045f66e CanBeTrapped (render only)", 0x0045f66e, "568bf18b06"),
        ("0x0046d959 OnSuperManEnd", 0x0046d959, "6a20b8ab068000"),
    ]
    for name, va, want in legacy:
        off = pe.get_offset_from_rva(va - ib)
        want_b = bytes.fromhex(want)
        expect(data[off:off + len(want_b)] == want_b,
               f"{name} is not vanilla: {data[off:off+len(want_b)].hex(' ')}")
        print(f"  [PASS] {name} restored to vanilla {want_b.hex(' ')}")

    dirty_off = pe.get_offset_from_rva(0x00b956a4 - ib)
    expect(data[dirty_off:dirty_off + 12] == b"\x00" * 12,
           "g_gmInvDirty / g_gmPrev*Mask must be zero on disk")
    print("  [PASS] g_gmInvDirty @0x00b956a4, g_gmPrevPassMask @0x00b956a8, g_gmPrevAuraMask @0x00b956ac (zeroed)")

    jmp_sites = [
        ("Hook5  SetRoundTimer", 0x00532b49, 13, 0x00b95480),
        ("Hook6  LiveBoardHook", 0x00556b1d, 7, 0x00b954c0),
        ("Hook7  NormalBoardHook", 0x00553afc, 25, 0x00b95580),
        ("Hook8  CanBeHitByWave @0x46040d", 0x0046040d, 6, 0x00b956b0),
        ("Hook9  CanBeHitHazard @0x45d11c", 0x0045d11c, 9, 0x00b956e0),
        ("Hook10 BomberTick", 0x00469529, 6, 0x00b95710),
        ("Hook11 MonCollision", 0x005863a6, 6, 0x00b9d200),
        ("Hook12 OnMonsterHitBomber", 0x0054d1cc, 10, 0x00b9d240),
        ("Hook13 OnDie", 0x0046dae4, 7, 0x00b9d280),
        ("Hook14 InfSupply", 0x00b9d0f9, 8, 0x00b9d2c0),
        ("Hook15 PrepareBtnGuard", 0x0051d2f2, 16, 0x00b9d900),
        ("Hook18 InvDirty (GMT7)", 0x00675915, 5, 0x00b95820),
        ("Hook19 PrepareStageRefresh (GMT7)", 0x00523157, 6, 0x00b9d980),
    ]
    for name, va, nbytes, target in jmp_sites:
        raw = decode(pe, va, nbytes)
        insns = list(MD.disasm(raw, va))
        expect(insns and insns[0].mnemonic == "jmp", f"{name}: first insn not jmp")
        got = int(insns[0].op_str, 16)
        expect(got == target, f"{name}: target 0x{got:08x} != 0x{target:08x}")
        expect(sum(len(i.bytes) for i in insns) == nbytes, f"{name}: decoded byte count mismatch")
        expect(all(i.mnemonic == "nop" for i in insns[1:]), f"{name}: trailing bytes not nop")
        print(f"  [OK] {name}: 0x{va:08x} -> 0x{got:08x} ({nbytes}B)")

    # ---- Hook 8: the real water-wave gate (GMT9) ----
    # Linear decode up to the terminating jmp: the cave returns early with `ret` on the god-mode path, so
    # the generic decode_cave() (which stops at the first ret/jmp) cannot see the original replay branch.
    raw8 = decode(pe, 0x00b956b0, 0x30)
    ins, h8_len = [], 0
    for i in MD.disasm(raw8, 0x00b956b0):
        ins.append(i)
        h8_len += len(i.bytes)
        if i.mnemonic == "jmp":
            break
    t = texts(ins)
    expect(t[0] == "push esi" and t[1] == "mov esi, ecx",
           f"Hook8 must replay the overwritten prologue (push esi / mov esi, ecx): {t[:3]}")
    expect("cmp dword ptr [0xb95690], 0" in t, f"Hook8 lost the g_gmGodMask fast test: {t}")
    expect(t.count("call 0x45fa37") == 1, f"Hook8 must resolve this->slotId exactly once: {t}")
    expect("cmp eax, 8" in t, f"Hook8 must bound the slot id: {t}")
    expect("bt dword ptr [0xb95690], eax" in t, f"Hook8 god-mask bit test missing: {t}")
    expect("xor eax, eax" in t and "ret" in t, f"Hook8 immune path must return 0: {t}")
    # The original prologue ends in `lea ecx, [esi+8]; call 0x44b790` - replay the lea and resume there.
    expect(t[-2:] == ["lea ecx, [esi + 8]", "jmp 0x460413"],
           f"Hook8 must replay lea ecx,[esi+8] and resume at 0x00460413: {t[-3:]}")
    expect(h8_len <= 0x30, f"Hook8 cave overflows 0x00b956b0..0x00b956e0: {h8_len}B")
    print(f"  [OK] Hook8 cave 0x00b956b0..0x{0x00b956b0+h8_len:08x} ({h8_len}B): "
          f"god mask -> xor eax,eax;ret, orig path -> lea ecx,[esi+8]; jmp 0x00460413")

    # ---- Hook 9: the real trap / Boss-collision gate (GMT9) ----
    raw9 = decode(pe, 0x00b956e0, 0x30)
    ins, h9_len = [], 0
    for i in MD.disasm(raw9, 0x00b956e0):
        ins.append(i)
        h9_len += len(i.bytes)
        if i.mnemonic == "jmp":
            break
    t9 = texts(ins)
    expect(t9[0] == "push esi" and t9[1] == "mov esi, ecx",
           f"Hook9 must replay the overwritten prologue (push esi / mov esi, ecx): {t9[:3]}")
    expect("cmp dword ptr [0xb95690], 0" in t9, f"Hook9 lost the g_gmGodMask fast test: {t9}")
    expect(t9.count("call 0x45fa37") == 1, f"Hook9 must resolve this->slotId exactly once: {t9}")
    expect("cmp eax, 8" in t9, f"Hook9 must bound the slot id: {t9}")
    expect("bt dword ptr [0xb95690], eax" in t9, f"Hook9 god-mask bit test missing: {t9}")
    expect("xor eax, eax" in t9 and "ret" in t9, f"Hook9 immune path must return 0: {t9}")
    expect(t9[-2:] == ["lea ecx, [esi + 0x5b4]", "jmp 0x45d125"],
           f"Hook9 must replay lea ecx,[esi+0x5b4] and resume at 0x0045d125: {t9[-3:]}")
    expect(0x00b956e0 + h9_len <= 0x00b95710, f"Hook9 cave overflows 0x00b956e0..0x00b95710: {h9_len}B")
    print(f"  [OK] Hook9 cave 0x00b956e0..0x{0x00b956e0+h9_len:08x} ({h9_len}B): "
          f"god mask -> xor eax,eax;ret, orig path -> lea ecx,[esi+0x5b4]; jmp 0x0045d125")

    call_sites = [
        ("Hook16 SafeBase07 @0x519b1e", 0x00519b1e, 0x00b9d940),
        ("Hook16 SafeBase07 @0x519c36", 0x00519c36, 0x00b9d940),
        ("Hook16 SafeBase07 @0x519ed6", 0x00519ed6, 0x00b9d940),
        ("Hook16 SafeBase07 @0x51a18e", 0x0051a18e, 0x00b9d940),
        ("Hook17 ValidExtBomber @0x6a7842", 0x006a7842, 0x00b9d960),
        ("Hook17 ValidExtBomber @0x6a7be2", 0x006a7be2, 0x00b9d960),
        ("Hook17 ValidExtBomber @0x5ce3f3", 0x005ce3f3, 0x00b9d960),
        ("Hook17 ValidExtBomber @0x5ceaa6", 0x005ceaa6, 0x00b9d960),
    ]
    for name, va, target in call_sites:
        insns = list(MD.disasm(decode(pe, va, 5), va))
        expect(insns and insns[0].mnemonic == "call", f"{name}: not a call")
        got = int(insns[0].op_str, 16)
        expect(got == target, f"{name}: call 0x{got:08x} != 0x{target:08x}")
        print(f"  [OK] {name}: call -> 0x{got:08x}")

    # ---- Hook 18: S198 dirty flag ----
    ins, n = decode_cave(pe, 0x00b95820, 0x20)
    t = texts(ins)
    expect(t[0] == "call 0x671c3a", f"Hook18 lost the original call 0x671c3a: {t}")
    expect(t.count("call 0x671c3a") == 1, f"Hook18 duplicated the original call: {t}")
    expect("mov dword ptr [0xb956a4], 1" in t, f"Hook18 does not raise g_gmInvDirty: {t}")
    expect(t[-1] == "jmp 0x67591a", f"Hook18 does not return to 0x0067591a: {t}")
    print(f"  [OK] Hook18 cave 0x00b95820..0x{0x00b95820+n:08x} ({n}B): original call replayed, flag set, back to 0x0067591a")

    # ---- GMTM cave: remaining-ms rebasing ----
    ins, n = decode_cave(pe, 0x00b95860, 0x100)
    t = texts(ins)
    expect(t.count("call 0x78f100") == 2, f"GMTM cave must read mode + remaining ms: {t}")
    expect(t.count("call 0x532840") == 2, f"GMTM cave must query both board clocks: {t}")
    expect(t.count("add eax, dword ptr [esp]") == 2, f"GMTM cave must rebase by elapsed: {t}")
    expect(t.count("mov dword ptr [ecx + 0x3e004], eax") == 2, f"GMTM cave must write both board limits: {t}")
    expect("mov dword ptr [0xb95680], ebx" in t, f"GMTM cave must store the mode: {t}")
    # P1: [0xb95684] is copied verbatim into [board+0x3e004] by SetRoundTimerThunk, so it must hold the
    # same rebased limit as the boards (elapsed + remaining), never the raw remaining ms.
    gmtms = [i for i, s in enumerate(t) if s == "mov dword ptr [0xb95684], eax"]
    expect(len(gmtms) == 3, f"GMTM cave must refresh g_gmMs from the rebased limit (3 sites): {t}")
    limits = [i for i, s in enumerate(t) if s == "mov dword ptr [ecx + 0x3e004], eax"]
    expect(gmtms[0] > limits[0], f"g_gmMs must be written AFTER the main board limit: {t}")
    expect(gmtms[1] > limits[1], f"g_gmMs fallback must be written AFTER the 2nd board limit: {t}")
    expect(t.count("test edi, edi") == 2, f"g_gmMs fallbacks must be guarded by the stored-limit flag: {t}")
    expect(gmtms[2] > t.index("pop eax"), "raw remaining ms may only be stored after both boards were absent")
    expect(t[-4:] == ["pop edi", "pop esi", "pop ebx", "ret 4"], f"GMTM cave stack epilogue wrong: {t[-5:]}")
    print(f"  [OK] GMTM cave 0x00b95860..0x{0x00b95860+n:08x} ({n}B): elapsed+remaining rebase on both boards, g_gmMs == rebased limit")

    # ---- Hook 19: waiting-room 3x3 live refresh ----
    ins, n = decode_cave(pe, 0x00b9d980, 0x480)
    t = texts(ins)
    expect(t[0] == "pushfd" and t[1] == "pushal", f"Hook19 must save flags+registers: {t[:3]}")
    expect("sub esp, 8" in t, "Hook19 must reserve scratch slots")
    expect("add esp, 8" in t and "popal" in t and "popfd" in t, "Hook19 must restore stack/registers")
    expect(t.index("add esp, 8") < t.index("popal") < t.index("popfd"), "Hook19 epilogue out of order")
    expect("mov eax, dword ptr [0x993ccc]" in t, f"Hook19 missing CMainWnd load: {t}")
    expect("cmp dword ptr [eax + 0xc0], 0xc" in t, "Hook19 missing stage-id 0x0c check")
    expect("cmp dword ptr [eax + 0xb8], esi" in t, "Hook19 missing current-stage check")
    expect("cmp dword ptr [esi], 0x8a35d4" in t, "Hook19 missing main-vtable check")
    expect("mov dword ptr [0xb956a4], 0" in t, "Hook19 must consume g_gmInvDirty")
    expect("call 0x51cecc" in t, "Hook19 must rebuild the 3x3 mapping")
    expect(t.count("call 0x4d71b7") == 2, f"Hook19 needs base + override name lookups: {t}")
    expect(t.count("call 0x6711e5") == 1, "Hook19 must fetch each inventory once")
    expect(t.count("call 0x65975c") == 1, "Hook19 must read the inventory bomber id once per slot")
    expect("call 0x51969c" in t and "call 0x6b426d" in t, "Hook19 missing native+extended validity checks")
    expect(t.count("call 0x75e980") == 2 and t.count("call 0x75ec60") == 2,
           "Hook19 must resolve sprites for both passes")
    expect(t.count("mov dword ptr [esi + edx + 0x36a8], eax") == 2,
           "Hook19 must write the 3x3 avatar array in both passes")
    expect(t.count("imul edx, ebx, 0x218") == 2, "Hook19 must stride by 0x218")
    expect(len([i for i in ins if i.mnemonic == "jl"]) == 3,
           "Hook19 must contain the base / slot / inventory loops (3 x jl)")
    # P0: 0x0065975c returns the slot index itself (0..7) for a slot with no override card, so an empty
    # inventory (e.g. 2P in a single-player room) must never reach the override write.
    idx_id = next(k for k, i in enumerate(ins) if f"{i.mnemonic} {i.op_str}" == "call 0x65975c")
    idx_native = next(k for k, i in enumerate(ins) if f"{i.mnemonic} {i.op_str}" == "call 0x51969c")
    guard = ins[idx_id + 1:idx_native]
    gtext = texts(guard)
    expect("cmp eax, ebx" in gtext,
           f"Hook19 must skip the slot when the inventory returns the base slot id: {gtext}")
    expect("cmp eax, 8" in gtext, f"Hook19 must skip every plain base bomber id (< 8): {gtext}")
    expect("cmp eax, 0xd" in gtext, f"Hook19 must skip Random (0x0d): {gtext}")
    expect(gtext.index("cmp eax, ebx") < gtext.index("mov dword ptr [esp + 4], eax"),
           f"Hook19 base-slot guards must run before the bomber id is stored: {gtext}")
    slot_next = next(i.address for i in ins
                     if i.mnemonic == "inc" and i.op_str == "ebx" and i.address > ins[idx_native].address)
    guards = [i for i in guard if i.mnemonic in ("je", "jb")]
    expect(len(guards) == 3,
           f"Hook19 must have 3 base-slot guard jumps before the validity checks: {gtext}")
    for g in guards:
        expect(int(g.op_str, 16) == slot_next,
               f"Hook19 guard {g.mnemonic} must skip to the slot increment 0x{slot_next:08x}, got {g.op_str}")
    print(f"  [OK] Hook19 override guard: bomberId == slot / < 8 / == 0x0d skipped -> 0x{slot_next:08x}")
    expect(t[-5:] == ["push ebp", "mov ebp, esp", "push esi", "mov esi, ecx", "jmp 0x52315d"],
           f"Hook19 prologue replay / jump back wrong: {t[-6:]}")
    print(f"  [OK] Hook19 cave 0x00b9d980..0x{0x00b9d980+n:08x} ({n}B): triple identity, mapping rebuild, base+override passes, prologue replayed")

    # ---- LiveStatHook: no +0x56c write, immediate apply + on->off edge revoke ----
    # cmd=1 now contains internal forward jumps (immediate apply -> skip the revoke), so decode the whole
    # body linearly until its final `ret 4` instead of stopping at the first jump.
    ins, n = decode_body(pe, 0x00b9d400, 0x500)
    t = texts(ins)
    expect(not any("0x56c" in s for s in t),
           f"LiveStatHook still touches m_nHollowTimer: {[s for s in t if '0x56c' in s]}")
    expect("mov dword ptr [0xb956ac], eax" in t, "LiveStatHook must snapshot g_gmPrevAuraMask")
    expect("mov dword ptr [0xb956a8], eax" in t, "LiveStatHook must snapshot g_gmPrevPassMask")
    expect(t.count("bt dword ptr [0xb956ac], eax") == 1, "aura revocation must test the prev mask")
    expect(t.count("bt dword ptr [0xb956a8], eax") == 1, "pass revocation must test the prev mask")

    def set_values_for(field_addr: int) -> list:
        """Every IMMEDIATE pushed right before `lea ecx, [edi + field]` (each CObfuscatedInt::Set call).

        The cmd==3 ability path also targets +0x500 but pushes a runtime register (`push eax`), so only
        literal pushes are collected here - those are the ones the GMT9 cmd=1 block emits.
        """
        vals = []
        for k, cur in enumerate(ins):
            if f"{cur.mnemonic} {cur.op_str}" != f"lea ecx, [edi + 0x{field_addr:x}]":
                continue
            prev = ins[k - 1]
            if prev.mnemonic != "push":
                continue
            lit = prev.op_str.strip()
            if not (lit.isdigit() or lit.startswith("0x")):
                continue
            vals.append(int(lit, 16 if lit.startswith("0x") else 10) & 0xFF)
        return vals

    # GMT9: a newly enabled slot must take effect on this very packet (not on the next Tick), while the
    # on->off edge still revokes exactly the field GM forced.
    aura_vals = set_values_for(0x5f0)
    pass_vals = set_values_for(0x500)
    expect(aura_vals.count(0xB4) == 1, f"LiveStatHook must set +0x5f0 = 180 immediately: {aura_vals}")
    expect(0 in aura_vals, f"LiveStatHook must keep the aura off-edge revoke: {aura_vals}")
    expect(pass_vals.count(1) == 1, f"LiveStatHook must set +0x500 = 1 immediately: {pass_vals}")
    expect(0 in pass_vals, f"LiveStatHook must keep the pass off-edge revoke: {pass_vals}")
    print(f"  [OK] LiveStatHook 0x00b9d400 ({n}B): no +0x56c write, immediate +0x5f0=180 / +0x500=1, "
          f"on->off revoke only")

    # ---- BomberTickHook: still never locks IsHollow ----
    ins, n = decode_cave(pe, 0x00b95710, 0xf0)
    t = texts(ins)
    expect(not any("0x56c" in s for s in t), "BomberTickHook writes +0x56c (blocks bomb placement!)")
    expect(any("0x500" in s for s in t), "BomberTickHook lost the +0x500 pass-box write")
    print(f"  [OK] BomberTickHook 0x00b95710 ({n}B): +0x500 only, never +0x56c")

    # ---- every cave decodes cleanly ----
    caves = [
        ("SetRoundTimerThunk", 0x00b95480, 0x40),
        ("LiveBoardHook", 0x00b954c0, 0xc0),
        ("NormalBoardHook", 0x00b95580, 0x100),
        ("CanBeHitWaveHook", 0x00b956b0, 0x30),
        ("CanBeHitHazardHook", 0x00b956e0, 0x30),
        ("BomberTickHook", 0x00b95710, 0xf0),
        ("InvDirtyHook", 0x00b95820, 0x20),
        ("GmtmTimerCave", 0x00b95860, 0x100),
        ("MonCollisionHook", 0x00b9d200, 0x40),
        ("OnMonsterHitBomberHook", 0x00b9d240, 0x40),
        ("OnDieHook", 0x00b9d280, 0x40),
        ("InfSupplyHook", 0x00b9d2c0, 0x40),
        ("LiveStatHook", 0x00b9d400, 0x500),
        ("PrepareBtnGuardHook", 0x00b9d900, 0x40),
        ("SafeBase07Helper", 0x00b9d940, 0x40),
        ("ValidExtBomberHelper", 0x00b9d960, 0x40),
        ("PrepareStageRefreshHook", 0x00b9d980, 0x480),
    ]
    for name, va, max_sz in caves:
        decode_fn = decode_body if name == "LiveStatHook" else decode_cave
        ins, size = decode_fn(pe, va, max_sz)
        expect(not any(i.mnemonic.startswith("(bad") for i in ins), f"{name}: bad instruction decoded")
        print(f"  [OK] cave {name}: 0x{va:08x}..0x{va+size:08x} ({size}B, {len(ins)} insns)")


def magic_of(path: Path) -> bytes:
    data = path.read_bytes()
    pe = pefile.PE(data=data, fast_load=True)
    off = pe.get_offset_from_rva(0x00b95688 - pe.OPTIONAL_HEADER.ImageBase)
    return data[off:off + 4]


def main() -> int:
    TEST_DIR.mkdir(parents=True, exist_ok=True)
    ca_from_bak = TEST_DIR / "ca_from_bak.exe"
    ca_from_cur = TEST_DIR / "ca_from_cur.exe"
    ca_from_gmt7 = TEST_DIR / "ca_from_gmt7.exe"
    ca_from_gmt8 = TEST_DIR / "ca_from_gmt8.exe"
    gmt7_fixture = TEST_DIR / "ca_gmt7_fixture.exe"
    gmt8_fixture = TEST_DIR / "ca_gmt8_fixture.exe"
    shutil.copy2(CA_BAK, ca_from_bak)
    shutil.copy2(CA_CUR, ca_from_cur)
    cur_magic = magic_of(CA_CUR)
    # Keep one snapshot of each older image so every in-place upgrade path stays testable after the real
    # client has already been promoted to GMT9.
    if cur_magic == b"GMT7" and not gmt7_fixture.exists():
        shutil.copy2(CA_CUR, gmt7_fixture)
    if cur_magic == b"GMT8" and not gmt8_fixture.exists():
        shutil.copy2(CA_CUR, gmt8_fixture)
    expected_from_cur = {b"GMT7": "GMT7", b"GMT8": "GMT8", b"GMT9": "GMT9"}.get(cur_magic, "vanilla/older")

    harness_src = TEST_DIR / "PatchHarness.java"
    harness_src.write_text(HARNESS_JAVA, encoding="utf-8")
    cp = f"{BUILD_CLASSES};{SERVER_CLASSES};{SERVER_LIBS};{TEST_DIR}"
    subprocess.run([str(JAVAC_EXE), "--release", "21", "-encoding", "UTF-8", "-cp", cp,
                    "-d", str(TEST_DIR), str(harness_src)], check=True)
    res = subprocess.run([str(JAVA_EXE), "-cp", cp, "PatchHarness", str(ca_from_bak), str(ca_from_cur)],
                         check=True, capture_output=True, encoding="gb18030", errors="replace")
    for line in res.stdout.strip().splitlines():
        if line.startswith("PATCHED="):
            print(line)

    b_bak = ca_from_bak.read_bytes()
    b_cur = ca_from_cur.read_bytes()
    pe1 = pefile.PE(data=b_bak, fast_load=True)
    pe2 = pefile.PE(data=b_cur, fast_load=True)
    sec1 = {s.Name.decode("ascii", "ignore").strip("\x00"): s for s in pe1.sections}
    sec2 = {s.Name.decode("ascii", "ignore").strip("\x00"): s for s in pe2.sections}
    for name in (".text", ".local", ".stock"):
        d1 = pe1.get_data(sec1[name].VirtualAddress, sec1[name].SizeOfRawData)
        d2 = pe2.get_data(sec2[name].VirtualAddress, sec2[name].SizeOfRawData)
        expect(d1 == d2, f"patch from CA.exe.bak != patch from current client in {name}")
    print(f"[PASS] patch(CA.exe.bak) == patch(current client, from={expected_from_cur}) "
          "byte-for-byte in .text, .local, .stock")

    # GMT7 / GMT8 -> GMT9 in-place upgrades must land on exactly the same image as a fresh patch of CA.exe.bak.
    upgraded = 0
    for fixture, work, label in ((gmt7_fixture, ca_from_gmt7, "GMT7"),
                                 (gmt8_fixture, ca_from_gmt8, "GMT8")):
        if not fixture.exists():
            print(f"[SKIP] no {label} fixture available; {label} -> GMT9 upgrade path not exercised this run")
            continue
        shutil.copy2(fixture, work)
        res_up = subprocess.run([str(JAVA_EXE), "-cp", cp, "PatchHarness", str(work)],
                                check=True, capture_output=True, encoding="gb18030", errors="replace")
        for line in res_up.stdout.strip().splitlines():
            if line.startswith("PATCHED="):
                print(line)
        b_up = work.read_bytes()
        diffs = [i for i in range(min(len(b_bak), len(b_up))) if b_bak[i] != b_up[i]]
        expect(len(b_bak) == len(b_up), f"in-place {label} upgrade changed the file size")
        expect(not diffs,
               f"in-place {label} -> GMT9 differs from CA.exe.bak -> GMT9 at "
               + ", ".join(f"0x{i:x}" for i in diffs[:20]))
        print(f"[PASS] in-place {label} -> GMT9 == CA.exe.bak -> GMT9 (whole file, byte-for-byte)")
        upgraded += 1
    expect(upgraded >= 1, "no older GMT fixture was available at all; an upgrade path must be exercised")

    check_image(b_bak, "freshly patched copy of CA.exe.bak")

    if len(sys.argv) > 1:
        real = Path(sys.argv[1]).read_bytes()
        check_image(real, f"installed client {sys.argv[1]}")
        expect(real == b_bak, "installed client/CA.exe is NOT byte-identical to a fresh patch of CA.exe.bak")
        print("[PASS] installed client/CA.exe == fresh patch of CA.exe.bak (byte-for-byte)")

    print("[PASS] GMT9 patch fully verified by Capstone (hooks, caves, stack balance, timer rebase, "
          "stat isolation, immediate aura/pass apply, legacy sites restored, real damage gates hooked)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
