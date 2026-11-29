package bnbemu.gm;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Safe, verified, reversible PE patcher for CA.exe:
 *  1. LARGE_ADDRESS_AWARE (4GB VA space) - prevents EmoTE.idd MapViewOfFile failure (0x40000015).
 *  2. GM Real-Time Engine Patch (GMT9, upgrades cleanly from vanilla, GMT1..GMT8):
 *     - Real-time match timer: honors custom & unlimited PracticeBoard (op 136) timers + live "GMTM" sync.
 *     - Real-time bomber state engine ("GMST" in .stock 0x00b9d400): live bomb/power/speed/kick/throw/pass-box,
 *       True God Mode (blocks water waves, monsters, Bosses, OnDie/C154), Anti-Devil immunity, Pass-Through,
 *       optional SuperMan shiny aura, infinite in-match consumables (Hook 14), and live foot item drop (cmd=5).
 */
public final class ClientPatcher {
    private static final int IMAGE_BASE = 0x00400000;

    private static final int ADDR_GAMEINFO      = 0x00993c44;
    // Shared RWX globals in .local (0x00b95680..0x00b956af)
    private static final int ADDR_GM_MODE       = 0x00b95680; // timer mode: 0=vanilla, 1=unlimited, 2=custom
    private static final int ADDR_GM_MS         = 0x00b95684; // timer custom ms
    private static final int ADDR_GM_MAGIC      = 0x00b95688; // "GMT9"
    private static final int ADDR_GM_GOD_MASK   = 0x00b95690; // bitmask by slot (0..7): True God Mode
    private static final int ADDR_GM_ANTIDEVIL  = 0x00b95694; // bitmask by slot (0..7): Anti-Devil/Reverse/Slow
    private static final int ADDR_GM_PASS_MASK  = 0x00b95698; // bitmask by slot (0..7): Pass-Box only (never locks IsHollow)
    private static final int ADDR_GM_AURA_MASK  = 0x00b9569c; // bitmask by slot (0..7): SuperMan shiny aura
    private static final int ADDR_GM_INF_SUPPLY = 0x00b956a0; // 0=normal, non-zero=lock in-match consumables
    // GMT7+ globals appended right after the GMT6 block (0x00b956a4..0x00b956af, still inside .local)
    private static final int ADDR_GM_INV_DIRTY     = 0x00b956a4; // 1 = a S198 UserInventory just rebuilt the local buckets
    private static final int ADDR_GM_PREV_PASS_MASK = 0x00b956a8; // pass mask GM itself wrote on the previous GMST cmd 1
    private static final int ADDR_GM_PREV_AURA_MASK = 0x00b956ac; // aura mask GM itself wrote on the previous GMST cmd 1

    private static final int ADDR_MON_COLLISION_HOOK = 0x00b9d200;
    private static final int ADDR_ON_MON_HIT_HOOK    = 0x00b9d240;
    private static final int ADDR_ON_DIE_HOOK        = 0x00b9d280;
    private static final int ADDR_INF_SUPPLY_HOOK    = 0x00b9d2c0;
    private static final int ADDR_LIVE_STAT_HOOK     = 0x00b9d400;
    // GMT6: Extended character room safety & preview hooks in .stock free cave (0x00b9d900..0x00b9d9ff)
    private static final int ADDR_PREPARE_BTN_HOOK   = 0x00b9d900;
    private static final int ADDR_SAFE_BASE_0_7      = 0x00b9d940;
    private static final int ADDR_VALID_EXT_BOMBER   = 0x00b9d960;
    // GMT7: waiting-room 3x3 avatar live refresh (S198 dirty flag -> CPrepareStage update)
    private static final int ADDR_INV_DIRTY_HOOK     = 0x00b95820; // .local 0x00b95820..0x00b9583f (free after GMT6 clear)
    private static final int ADDR_GMTM_TIMER_CAVE    = 0x00b95860; // .local 0x00b95860..0x00b958ff (remaining-ms base fix)
    private static final int ADDR_PREPARE_REFRESH_HOOK = 0x00b9d980; // .stock 0x00b9d980..0x00b9ddff (VSize expanded to 0x0e00)

    // Hook sites added by GMT7 (verified against CA.exe.bak bytes)
    private static final int SITE_INV_DIRTY   = 0x00675915; // S198 tail: mov ecx,esi ; call 0x00671c3c
    private static final int SITE_PREPARE_UPD = 0x00523157; // CPrepareStage::Update entry: push ebp ; mov ebp,esp ; push esi ; mov esi,ecx

    // GMT9 hook sites: the two real damage gates of CGOBomber. Both natively test [esi + 0x5b4]
    // (m_nInvincibleTimer) through CObfuscatedInt::Get (0x0044b790) and return 0 == "cannot be hit", so
    // True God Mode just returns 0 early for a protected slot.
    //   0x0046040d = CGOBomber::CanBeHitByWave  (vtable +0x94), called by CGameStage::CheckWaterWaveHit
    //                (0x0054c8b3 @ 0x0054c8c8), 3 derived overrides and 55+ monster/map-trap callers.
    //   0x0045d11c = CGOBomber::CanBeHitHazard  (vtable +0x98), called by
    //                CGameStage::CheckBomberObjectCollision (0x0054e4ec @ 0x0054e5cf), 3 derived overrides
    //                and 15+ trap/Boss collision callers.
    private static final int SITE_CAN_BE_HIT_WAVE   = 0x0046040d; // 6 bytes: 56 8b f1 8d 4e 08
    private static final int SITE_CAN_BE_HIT_HAZARD = 0x0045d11c; // 9 bytes: 56 8b f1 8d 8e b4 05 00 00

    // Historic (GMT1..GMT8) hook sites, all three misidentified. GMT9 restores them to their vanilla bytes
    // and only still accepts them as upgrade sources:
    //   0x0045f8f8 = CGOBomber::CanDropBomb   (restored to vanilla already in GMT8 - hooking it blocked放泡)
    //   0x0045f66e = CGOBomber::CanBeTrapped  (only reached from CGameMap::Render, a pure render check)
    //   0x0046d959 = CGOGameBomber::OnSuperManEnd (only runs when m_nSuperManTimer +0x5f0 reaches 0)
    private static final int SITE_CAN_DROP_BOMB       = 0x0045f8f8; // 6 bytes: 56 8b f1 8d 4e 08
    private static final int SITE_LEGACY_RENDER_F8    = 0x0045f66e; // 5 bytes: 56 8b f1 8b 06
    private static final int SITE_LEGACY_SUPERMAN_END = 0x0046d959; // 7 bytes: 6a 20 b8 ab 06 80 00

    private static final byte[] MAGIC_GMT1 = new byte[]{'G', 'M', 'T', '1'};
    private static final byte[] MAGIC_GMT2 = new byte[]{'G', 'M', 'T', '2'};
    private static final byte[] MAGIC_GMT3 = new byte[]{'G', 'M', 'T', '3'};
    private static final byte[] MAGIC_GMT4 = new byte[]{'G', 'M', 'T', '4'};
    private static final byte[] MAGIC_GMT5 = new byte[]{'G', 'M', 'T', '5'};
    private static final byte[] MAGIC_GMT6 = new byte[]{'G', 'M', 'T', '6'};
    private static final byte[] MAGIC_GMT7 = new byte[]{'G', 'M', 'T', '7'};
    private static final byte[] MAGIC_GMT8 = new byte[]{'G', 'M', 'T', '8'};
    private static final byte[] MAGIC_GMT9 = new byte[]{'G', 'M', 'T', '9'};

    // Expected vanilla bytes at hook sites
    private static final byte[] EXP_SET_ROUND_TIMER = hex("8b442404898104e00300c20400");
    private static final byte[] EXP_ON_BOARD_ENTRY  = hex("6a00b8726d8200");
    private static final byte[] EXP_BOARD_TIMELIMIT = hex("8b86f035000083a6f83500000069c0e80300008986f0350000");
    private static final byte[] EXP_CAN_BE_HIT_WAVE   = hex("568bf18d4e08");     // 0x0046040d CanBeHitByWave
    private static final byte[] EXP_CAN_BE_HIT_HAZARD = hex("568bf18d8eb4050000"); // 0x0045d11c CanBeHitHazard
    private static final byte[] EXP_CAN_DROP_BOMB     = hex("568bf18d4e08");   // 0x0045f8f8 CGOBomber::CanDropBomb
    private static final byte[] EXP_LEGACY_RENDER_F8  = hex("568bf18b06");     // 0x0045f66e CanBeTrapped (render only)
    private static final byte[] EXP_LEGACY_SUPERMAN_END = hex("6a20b8ab068000"); // 0x0046d959 OnSuperManEnd
    private static final byte[] EXP_BOMBER_TICK     = hex("8dbef0050000");
    private static final byte[] EXP_MON_COLLISION   = hex("ff7424048b01");
    private static final byte[] EXP_ON_MONSTER_HIT  = hex("68c00f0000b82c598200");
    private static final byte[] EXP_ON_DIE          = hex("6a20b8f1068000");
    private static final byte[] EXP_INF_SUPPLY      = hex("578bcee88fe8abff");
    private static final byte[] EXP_SOCK_RECV_BUF   = hex("68feff0100"); // 0x0064c2c9: push 0x1fffe (128KB)
    private static final byte[] PATCH_SOCK_RECV_BUF = hex("68feff0700"); // 0x0064c2c9: push 0x7fffe (512KB)
    // GMT6 expected vanilla bytes at extended-character waiting-room & preview sites
    private static final byte[] EXP_PREPARE_BTN     = hex("8945f069c01802000089bc30fc360000"); // 0x0051d2f2 (16B)
    private static final byte[] EXP_CALL_519B1E     = hex("e8f0af1900"); // call 0x006b4b13
    private static final byte[] EXP_CALL_519C36     = hex("e8d8ae1900"); // call 0x006b4b13
    private static final byte[] EXP_CALL_519ED6     = hex("e838ac1900"); // call 0x006b4b13
    private static final byte[] EXP_CALL_51A18E     = hex("e880a91900"); // call 0x006b4b13
    private static final byte[] EXP_CALL_6A7842     = hex("e8551ee7ff"); // call 0x0051969c
    private static final byte[] EXP_CALL_6A7BE2     = hex("e8b51ae7ff"); // call 0x0051969c
    private static final byte[] EXP_CALL_5CE3F3     = hex("e8a4b2f4ff"); // call 0x0051969c
    private static final byte[] EXP_CALL_5CEAA6     = hex("e8f1abf4ff"); // call 0x0051969c
    // GMT7 expected vanilla bytes (verified against CA.exe.bak)
    private static final byte[] EXP_INV_DIRTY       = hex("e820c3ffff");     // 0x00675915: call 0x00671c3a (ecx=esi set at 0x00675913)
    private static final byte[] EXP_PREPARE_UPD     = hex("558bec568bf1");   // 0x00523157: push ebp ; mov ebp,esp ; push esi ; mov esi,ecx

    private ClientPatcher() {}

    public static Path resolveCaPath() {
        return Path.of("..", "client", "CA.exe").normalize().toAbsolutePath();
    }

    // ==================== 1. LAA 4GB Patch ====================

    public static Map<String, Object> checkLaa() {
        return checkLaa(resolveCaPath());
    }

    public static Map<String, Object> checkLaa(Path caPath) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("path", caPath.toString());
        if (!Files.exists(caPath)) {
            res.put("exists", false);
            res.put("enabled", false);
            return res;
        }
        try {
            byte[] header = new byte[1024];
            try (InputStream in = Files.newInputStream(caPath)) {
                int read = in.read(header);
                if (read < 0x160) throw new IOException("PE header too short");
            }
            ByteBuffer bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
            int peOff = bb.getInt(0x3C);
            int chars = bb.getShort(peOff + 22) & 0xFFFF;
            res.put("exists", true);
            res.put("peOffset", String.format("0x%x", peOff));
            res.put("characteristics", String.format("0x%04x", chars));
            res.put("enabled", (chars & 0x0020) != 0);
        } catch (Throwable t) {
            res.put("exists", true);
            res.put("enabled", false);
            res.put("error", t.getMessage());
        }
        return res;
    }

    public static Map<String, Object> applyLaa() throws Exception {
        synchronized (PATCH_LOCK) {
            return applyLaaLocked(resolveCaPath());
        }
    }

    private static Map<String, Object> applyLaaLocked(Path caPath) throws Exception {
        if (!Files.exists(caPath)) throw new IllegalStateException("找不到客户端文件: " + caPath);
        byte[] data = Files.readAllBytes(caPath);
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int peOff = bb.getInt(0x3C);
        if (peOff <= 0 || peOff + 24 >= data.length || data[peOff] != 'P' || data[peOff + 1] != 'E') {
            throw new IllegalStateException("不是有效的 PE 文件");
        }
        int chars = bb.getShort(peOff + 22) & 0xFFFF;
        if ((chars & 0x0020) == 0) {
            ensureBackup(caPath);
            bb.putShort(peOff + 22, (short) (chars | 0x0020));
            writeFileBytesAtomic(caPath, data);
            invalidatePatchStatusCache();
            GmService.log("已为 CA.exe 启用 LARGE_ADDRESS_AWARE (4GB Patch)");
        }
        return checkLaa(caPath);
    }

    // ==================== 2. GM Real-Time Patch (GMT3: Timer + Stats + True God + InfSupply + FootDrop) ====================

    public static boolean isTimerPatchEnabled() {
        Map<String, Object> st = checkTimerPatch();
        return Boolean.TRUE.equals(st.get("enabled"));
    }

    public static boolean isStatPatchEnabled() {
        Map<String, Object> st = checkTimerPatch();
        Object ver = st.get("version");
        return "GMT2".equals(ver) || "GMT3".equals(ver) || "GMT4".equals(ver) || "GMT5".equals(ver)
            || "GMT6".equals(ver) || "GMT7".equals(ver) || "GMT8".equals(ver) || "GMT9".equals(ver);
    }

    public static boolean isGmt3Enabled() {
        Map<String, Object> st = checkTimerPatch();
        Object ver = st.get("version");
        return "GMT3".equals(ver) || "GMT4".equals(ver) || "GMT5".equals(ver) || "GMT6".equals(ver)
            || "GMT7".equals(ver) || "GMT8".equals(ver) || "GMT9".equals(ver);
    }

    /** GMT7+: waiting-room 3x3 avatar live refresh + GM stat isolation are present (kept for callers). */
    public static boolean isGmt7Enabled() {
        Map<String, Object> st = checkTimerPatch();
        Object ver = st.get("version");
        return "GMT7".equals(ver) || "GMT8".equals(ver) || "GMT9".equals(ver);
    }

    /** GMT8+: True God Mode is gated on the CGOBomber damage checks (GMT9 moved them to the real gates). */
    public static boolean isGmt8Enabled() {
        Object ver = checkTimerPatch().get("version");
        return "GMT8".equals(ver) || "GMT9".equals(ver);
    }

    /** GMT9: CanBeHitByWave (0x0046040d) + CanBeHitHazard (0x0045d11c) are hooked, legacy sites restored. */
    public static boolean isGmt9Enabled() {
        return "GMT9".equals(checkTimerPatch().get("version"));
    }

    public static Map<String, Object> checkTimerPatch() {
        return checkTimerPatch(resolveCaPath());
    }

    /**
     * P2-3: /api/status is polled every 2 seconds from the web console and the launcher. Reading the
     * whole 7.26 MB CA.exe on every poll was pure waste, so the patch report is cached and only
     * recomputed when the file size or last-write time actually changes.
     */
    private static final Object PATCH_STATUS_CACHE_LOCK = new Object();
    private static String patchStatusCacheKey = null;
    private static Map<String, Object> patchStatusCacheValue = null;

    public static void invalidatePatchStatusCache() {
        synchronized (PATCH_STATUS_CACHE_LOCK) {
            patchStatusCacheKey = null;
            patchStatusCacheValue = null;
        }
    }

    public static Map<String, Object> checkTimerPatch(Path caPath) {
        String key = null;
        try {
            key = caPath.toAbsolutePath().normalize() + "|" + Files.size(caPath)
                + "|" + Files.getLastModifiedTime(caPath).toMillis();
        } catch (Throwable ignored) {
            key = null;
        }
        synchronized (PATCH_STATUS_CACHE_LOCK) {
            if (key != null && key.equals(patchStatusCacheKey) && patchStatusCacheValue != null) {
                return new LinkedHashMap<>(patchStatusCacheValue);
            }
        }
        Map<String, Object> res = checkTimerPatchUncached(caPath);
        if (key != null) {
            synchronized (PATCH_STATUS_CACHE_LOCK) {
                patchStatusCacheKey = key;
                patchStatusCacheValue = new LinkedHashMap<>(res);
            }
        }
        return res;
    }

    private static Map<String, Object> checkTimerPatchUncached(Path caPath) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("path", caPath.toString());
        if (!Files.exists(caPath)) {
            res.put("exists", false);
            res.put("enabled", false);
            res.put("statEnabled", false);
            res.put("gmt3Enabled", false);
            res.put("gmt7Enabled", false);
            res.put("gmt8Enabled", false);
            res.put("gmt9Enabled", false);
            res.put("version", "missing");
            return res;
        }
        try {
            byte[] data = Files.readAllBytes(caPath);
            int magicRaw = vaToRaw(data, ADDR_GM_MAGIC);
            if (magicRaw < 0 || data.length < magicRaw + 4) {
                res.put("exists", true);
                res.put("enabled", false);
                res.put("statEnabled", false);
                res.put("gmt3Enabled", false);
                res.put("gmt7Enabled", false);
                res.put("gmt8Enabled", false);
                res.put("gmt9Enabled", false);
                res.put("compatible", false);
                res.put("version", "unknown");
                return res;
            }
            boolean isGmt9 = matchesAt(data, magicRaw, MAGIC_GMT9);
            boolean isGmt8 = matchesAt(data, magicRaw, MAGIC_GMT8);
            boolean isGmt7 = matchesAt(data, magicRaw, MAGIC_GMT7);
            boolean isGmt6 = matchesAt(data, magicRaw, MAGIC_GMT6);
            boolean isGmt5 = matchesAt(data, magicRaw, MAGIC_GMT5);
            boolean isGmt4 = matchesAt(data, magicRaw, MAGIC_GMT4);
            boolean isGmt3 = matchesAt(data, magicRaw, MAGIC_GMT3);
            boolean isGmt2 = matchesAt(data, magicRaw, MAGIC_GMT2);
            boolean isGmt1 = matchesAt(data, magicRaw, MAGIC_GMT1);
            boolean vanillaTimer = matchesAt(data, vaToRaw(data, 0x00532b49), EXP_SET_ROUND_TIMER)
                && matchesAt(data, vaToRaw(data, 0x00556b1d), EXP_ON_BOARD_ENTRY)
                && matchesAt(data, vaToRaw(data, 0x00553afc), EXP_BOARD_TIMELIMIT);
            // GMT9: all three historic sites are back to vanilla, so only the real damage gates and the
            // untouched hook 10 identify an image of ours.
            boolean vanillaStats = matchesAt(data, vaToRaw(data, SITE_LEGACY_RENDER_F8), EXP_LEGACY_RENDER_F8)
                && matchesAt(data, vaToRaw(data, SITE_CAN_DROP_BOMB), EXP_CAN_DROP_BOMB)
                && matchesAt(data, vaToRaw(data, SITE_LEGACY_SUPERMAN_END), EXP_LEGACY_SUPERMAN_END)
                && matchesAt(data, vaToRaw(data, 0x00469529), EXP_BOMBER_TICK);
            boolean vanillaGmt3Extra = matchesAt(data, vaToRaw(data, 0x005863a6), EXP_MON_COLLISION)
                && matchesAt(data, vaToRaw(data, 0x0054d1cc), EXP_ON_MONSTER_HIT)
                && matchesAt(data, vaToRaw(data, 0x0046dae4), EXP_ON_DIE)
                && matchesAt(data, vaToRaw(data, 0x00b9d0f9), EXP_INF_SUPPLY);

            boolean compatible = isGmt9 || isGmt8 || isGmt7 || isGmt6 || isGmt5 || isGmt4 || isGmt3
                || (isGmt2 && vanillaGmt3Extra)
                || ((isGmt1 || vanillaTimer) && vanillaStats && vanillaGmt3Extra);

            res.put("exists", true);
            res.put("enabled", isGmt9 || isGmt8 || isGmt7 || isGmt6 || isGmt5 || isGmt4 || isGmt3
                || isGmt2 || isGmt1);
            res.put("statEnabled", isGmt9 || isGmt8 || isGmt7 || isGmt6 || isGmt5 || isGmt4 || isGmt3
                || isGmt2);
            res.put("gmt3Enabled", isGmt9 || isGmt8 || isGmt7 || isGmt6 || isGmt5 || isGmt4 || isGmt3);
            // gmt7/8 stay true on GMT9: the waiting-room refresh and the slot-gated god mode are both kept.
            res.put("gmt7Enabled", isGmt9 || isGmt8 || isGmt7);
            res.put("gmt8Enabled", isGmt9 || isGmt8);
            res.put("gmt9Enabled", isGmt9);
            res.put("invRefreshEnabled", isGmt9 || isGmt8 || isGmt7);
            res.put("compatible", compatible);
            String version = isGmt9 ? "GMT9" : isGmt8 ? "GMT8" : isGmt7 ? "GMT7" : isGmt6 ? "GMT6"
                : isGmt5 ? "GMT5" : isGmt4 ? "GMT4" : isGmt3 ? "GMT3" : isGmt2 ? "GMT2"
                : isGmt1 ? "GMT1" : "vanilla";
            res.put("version", version);
        } catch (Throwable t) {
            res.put("exists", true);
            res.put("enabled", false);
            res.put("statEnabled", false);
            res.put("gmt3Enabled", false);
            res.put("gmt7Enabled", false);
            res.put("gmt8Enabled", false);
            res.put("gmt9Enabled", false);
            res.put("error", t.getMessage());
        }
        return res;
    }

    /** Serializes every CA.exe rewrite (LAA and GMT patch) so two callers can never interleave. */
    private static final Object PATCH_LOCK = new Object();

    public static Map<String, Object> applyTimerPatch() throws Exception {
        return applyTimerPatch(resolveCaPath());
    }

    public static Map<String, Object> applyTimerPatch(Path caPath) throws Exception {
        synchronized (PATCH_LOCK) {
            return applyTimerPatchLocked(caPath);
        }
    }

    /**
     * P0-5: applies LAA + the current GMT patch as one locked, self-verified, atomically swapped step.
     */
    public static Map<String, Object> applyAllPatches(Path caPath) throws Exception {
        synchronized (PATCH_LOCK) {
            applyLaaLocked(caPath);
            Map<String, Object> res = new LinkedHashMap<>(applyTimerPatchLocked(caPath));
            res.put("laa", checkLaa(caPath));
            return res;
        }
    }

    private static Map<String, Object> applyTimerPatchLocked(Path caPath) throws Exception {
        if (!Files.exists(caPath)) throw new IllegalStateException("找不到客户端文件: " + caPath);
        byte[] data = Files.readAllBytes(caPath);
        // P0-5: a GMT7+ image always ships LAA, so the pre-write self check can unconditionally demand it
        ensureLaaBit(data);
        if (matchesAt(data, vaToRaw(data, ADDR_GM_MAGIC), MAGIC_GMT9)) {
            return checkTimerPatch(caPath);
        }
        int magicRaw = vaToRaw(data, ADDR_GM_MAGIC);
        boolean isGmt8 = matchesAt(data, magicRaw, MAGIC_GMT8);
        boolean isGmt7 = matchesAt(data, magicRaw, MAGIC_GMT7);
        boolean isGmt6 = matchesAt(data, magicRaw, MAGIC_GMT6);
        boolean isGmt5 = matchesAt(data, magicRaw, MAGIC_GMT5);
        boolean isGmt4 = matchesAt(data, magicRaw, MAGIC_GMT4);
        boolean isGmt3 = matchesAt(data, magicRaw, MAGIC_GMT3);
        boolean isGmt2 = matchesAt(data, magicRaw, MAGIC_GMT2);
        boolean isGmt1 = matchesAt(data, magicRaw, MAGIC_GMT1);
        // Every older image is upgraded in place: its own hook bytes are accepted below and rewritten as GMT9.
        boolean alreadyOurs = isGmt8 || isGmt7 || isGmt6 || isGmt5 || isGmt4 || isGmt3 || isGmt2 || isGmt1;
        boolean vanillaTimer = matchesAt(data, vaToRaw(data, 0x00532b49), EXP_SET_ROUND_TIMER)
            && matchesAt(data, vaToRaw(data, 0x00556b1d), EXP_ON_BOARD_ENTRY)
            && matchesAt(data, vaToRaw(data, 0x00553afc), EXP_BOARD_TIMELIMIT);
        // GMT9: every historic god-mode site is accepted only as an upgrade source (vanilla bytes, or our own
        // jump from an older GMT). A pristine build as well as any GMT1..GMT8 image satisfies this.
        boolean vanillaStats = legacySiteOk(data, SITE_LEGACY_RENDER_F8, EXP_LEGACY_RENDER_F8, 0x00b956b0)
            && legacySiteOk(data, SITE_CAN_DROP_BOMB, EXP_CAN_DROP_BOMB, 0x00b956b0)
            && legacySiteOk(data, SITE_LEGACY_SUPERMAN_END, EXP_LEGACY_SUPERMAN_END, 0x00b956e0)
            && matchesAt(data, vaToRaw(data, 0x00469529), EXP_BOMBER_TICK);
        boolean vanillaGmt3Extra = matchesAt(data, vaToRaw(data, 0x005863a6), EXP_MON_COLLISION)
            && matchesAt(data, vaToRaw(data, 0x0054d1cc), EXP_ON_MONSTER_HIT)
            && matchesAt(data, vaToRaw(data, 0x0046dae4), EXP_ON_DIE)
            && matchesAt(data, vaToRaw(data, 0x00b9d0f9), EXP_INF_SUPPLY);

        if (!alreadyOurs && ((!vanillaTimer) || (!vanillaStats) || (!vanillaGmt3Extra))) {
            throw new IllegalStateException("CA.exe 指令特征不匹配（可能已被其他版本修改），已中止打补丁");
        }
        int rSockBuf = vaToRaw(data, 0x0064c2c9);
        if (!matchesAt(data, rSockBuf, EXP_SOCK_RECV_BUF) && !matchesAt(data, rSockBuf, PATCH_SOCK_RECV_BUF)) {
            throw new IllegalStateException("CA.exe CGameSocket 接收缓冲指令特征不匹配，已中止打补丁");
        }
        // Verify GMT6 target sites hold either the vanilla instruction (pre-GMT6 source) or our own hook already
        if (!alreadyGmt6Hook(data, 0x0051d2f2, EXP_PREPARE_BTN, ADDR_PREPARE_BTN_HOOK)
            || !alreadyCallHook(data, 0x00519b1e, EXP_CALL_519B1E, ADDR_SAFE_BASE_0_7)
            || !alreadyCallHook(data, 0x00519c36, EXP_CALL_519C36, ADDR_SAFE_BASE_0_7)
            || !alreadyCallHook(data, 0x00519ed6, EXP_CALL_519ED6, ADDR_SAFE_BASE_0_7)
            || !alreadyCallHook(data, 0x0051a18e, EXP_CALL_51A18E, ADDR_SAFE_BASE_0_7)
            || !alreadyCallHook(data, 0x006a7842, EXP_CALL_6A7842, ADDR_VALID_EXT_BOMBER)
            || !alreadyCallHook(data, 0x006a7be2, EXP_CALL_6A7BE2, ADDR_VALID_EXT_BOMBER)
            || !alreadyCallHook(data, 0x005ce3f3, EXP_CALL_5CE3F3, ADDR_VALID_EXT_BOMBER)
            || !alreadyCallHook(data, 0x005ceaa6, EXP_CALL_5CEAA6, ADDR_VALID_EXT_BOMBER)) {
            throw new IllegalStateException("CA.exe 扩展角色等待房间指令特征不匹配，已中止打补丁");
        }
        // GMT7/GMT8 hook sites: vanilla on a pristine build, or our own jump when upgrading GMT7 in place.
        if (!alreadyGmt6Hook(data, SITE_INV_DIRTY, EXP_INV_DIRTY, ADDR_INV_DIRTY_HOOK)) {
            throw new IllegalStateException("CA.exe S198 库存刷新点 (0x00675915) 指令特征不匹配，已中止打补丁");
        }
        if (!alreadyGmt6Hook(data, SITE_PREPARE_UPD, EXP_PREPARE_UPD, ADDR_PREPARE_REFRESH_HOOK)) {
            throw new IllegalStateException("CA.exe 等待房间逻辑更新点 (0x00523157) 指令特征不匹配，已中止打补丁");
        }
        // GMT9 hook sites: the two real damage gates, each vanilla or (upgrading an older GMT9 image) our jump.
        if (!legacySiteOk(data, SITE_CAN_BE_HIT_WAVE, EXP_CAN_BE_HIT_WAVE, 0x00b956b0)) {
            throw new IllegalStateException("CA.exe CanBeHitByWave (0x0046040d) 指令特征不匹配，已中止打补丁");
        }
        if (!legacySiteOk(data, SITE_CAN_BE_HIT_HAZARD, EXP_CAN_BE_HIT_HAZARD, 0x00b956e0)) {
            throw new IllegalStateException("CA.exe CanBeHitHazard (0x0045d11c) 指令特征不匹配，已中止打补丁");
        }
        // Verify free .local / .stock caves depending on source version (only needed for a pristine build)
        if (!alreadyOurs) {
            int rLocal1 = vaToRaw(data, 0x00b95480);
            for (int i = 0; i < 0x380; i++) {
                if (data[rLocal1 + i] != 0) {
                    throw new IllegalStateException("CA.exe .local 扩展区 1 非空，无法安全写入补丁");
                }
            }
            int rLocal2 = vaToRaw(data, 0x00b95820);
            for (int i = 0; i < 0x1e0; i++) {
                if (data[rLocal2 + i] != 0) {
                    throw new IllegalStateException("CA.exe .local 扩展区 2 非空，无法安全写入状态补丁");
                }
            }
        }
        int rStockCave = vaToRaw(data, 0x00b9d200);
        if (rStockCave < 0 || rStockCave + 0xe00 > data.length) {
            throw new IllegalStateException("CA.exe .stock 节区空间不足，无法写入 GMT9");
        }
        if (!alreadyOurs) {
            for (int i = 0; i < 0xe00; i++) {
                if (data[rStockCave + i] != 0) {
                    throw new IllegalStateException("CA.exe .stock 扩展区非空，无法安全写入 GMT9 补丁");
                }
            }
        }

        ensureBackup(caPath);

        // Expand .stock VirtualSize from 0x190 to 0x0e00 so Windows loader maps 0x00b9d200..0x00b9ddff as RX
        expandSectionVirtualSize(data, ".stock", 0x0e00);

        // Clear our .local and .stock code/data areas cleanly before writing GMT9
        writeAt(data, vaToRaw(data, 0x00b95480), new byte[0x380]);
        writeAt(data, vaToRaw(data, 0x00b95820), new byte[0x1e0]);
        writeAt(data, vaToRaw(data, 0x00b9d200), new byte[0xe00]);

        // ===== Timer Hooks (1..7) =====
        writeAt(data, vaToRaw(data, 0x00b95200), buildGetRemaining1());
        writeAt(data, vaToRaw(data, 0x00b95240), buildGetRemaining2());
        writeAt(data, vaToRaw(data, 0x00b95280), buildHudTimerDispatch(0x00b95280, 0x00532b61, 0x30));
        writeAt(data, vaToRaw(data, 0x00b952b0), buildHudTimerDispatch(0x00b952b0, 0x00532b8b, 0x50));

        writeAt(data, vaToRaw(data, 0x00532b49), jmpWithNops(0x00532b49, 0x00b95480, 13));
        writeAt(data, vaToRaw(data, 0x00b95480), buildSetRoundTimerThunk());

        writeAt(data, vaToRaw(data, 0x00556b1d), jmpWithNops(0x00556b1d, 0x00b954c0, 7));
        writeAt(data, vaToRaw(data, 0x00b954c0), buildLiveBoardHook());

        writeAt(data, vaToRaw(data, 0x00553afc), jmpWithNops(0x00553afc, 0x00b95580, 25));
        writeAt(data, vaToRaw(data, 0x00b95580), buildNormalBoardHook());

        // ===== Live Bomber State & God Mode Hooks (8..10 in .local) =====
        // GMT9: the three historic sites (0x0045f8f8 CanDropBomb, 0x0045f66e CanBeTrapped = render-only,
        // 0x0046d959 OnSuperManEnd) are restored to their vanilla bytes first; True God Mode now gates the
        // real CGOBomber damage checks 0x0046040d (CanBeHitByWave) and 0x0045d11c (CanBeHitHazard).
        writeAt(data, vaToRaw(data, SITE_CAN_DROP_BOMB), EXP_CAN_DROP_BOMB);
        writeAt(data, vaToRaw(data, SITE_LEGACY_RENDER_F8), EXP_LEGACY_RENDER_F8);
        writeAt(data, vaToRaw(data, SITE_LEGACY_SUPERMAN_END), EXP_LEGACY_SUPERMAN_END);

        writeAt(data, vaToRaw(data, SITE_CAN_BE_HIT_WAVE), jmpWithNops(SITE_CAN_BE_HIT_WAVE, 0x00b956b0, 6));
        writeAt(data, vaToRaw(data, 0x00b956b0), buildCanBeHitWaveHook());

        writeAt(data, vaToRaw(data, SITE_CAN_BE_HIT_HAZARD), jmpWithNops(SITE_CAN_BE_HIT_HAZARD, 0x00b956e0, 9));
        writeAt(data, vaToRaw(data, 0x00b956e0), buildCanBeHitHazardHook());

        writeAt(data, vaToRaw(data, 0x00469529), jmpWithNops(0x00469529, 0x00b95710, 6));
        writeAt(data, vaToRaw(data, 0x00b95710), buildBomberTickHook());

        // ===== GMT3 Hooks (11..14 + LiveStatHook in .stock) =====
        writeAt(data, vaToRaw(data, 0x005863a6), jmpWithNops(0x005863a6, ADDR_MON_COLLISION_HOOK, 6));
        writeAt(data, vaToRaw(data, ADDR_MON_COLLISION_HOOK), buildMonCollisionHook());

        writeAt(data, vaToRaw(data, 0x0054d1cc), jmpWithNops(0x0054d1cc, ADDR_ON_MON_HIT_HOOK, 10));
        writeAt(data, vaToRaw(data, ADDR_ON_MON_HIT_HOOK), buildOnMonsterHitBomberHook());

        writeAt(data, vaToRaw(data, 0x0046dae4), jmpWithNops(0x0046dae4, ADDR_ON_DIE_HOOK, 7));
        writeAt(data, vaToRaw(data, ADDR_ON_DIE_HOOK), buildOnDieHook());

        writeAt(data, vaToRaw(data, 0x00b9d0f9), jmpWithNops(0x00b9d0f9, ADDR_INF_SUPPLY_HOOK, 8));
        writeAt(data, vaToRaw(data, ADDR_INF_SUPPLY_HOOK), buildInfSupplyHook());

        writeAt(data, vaToRaw(data, ADDR_LIVE_STAT_HOOK), buildLiveStatHook());

        // ===== GMT5: Expand CGameSocket recv buffer from 128KB (0x1fffe) to 512KB (0x7fffe) =====
        writeAt(data, rSockBuf, PATCH_SOCK_RECV_BUF);

        // ===== GMT6: Extended Character Room Safety (0x51d2f2 / 0x519b1e..0x51a18e) & Preview (0x6a7842..0x5ceaa6) =====
        writeAt(data, vaToRaw(data, ADDR_PREPARE_BTN_HOOK), buildPrepareBtnGuardHook());
        writeAt(data, vaToRaw(data, ADDR_SAFE_BASE_0_7), buildSafeBase07Helper());
        writeAt(data, vaToRaw(data, ADDR_VALID_EXT_BOMBER), buildValidExtBomberHelper());

        writeAt(data, vaToRaw(data, 0x0051d2f2), jmpWithNops(0x0051d2f2, ADDR_PREPARE_BTN_HOOK, 16));
        writeAt(data, vaToRaw(data, 0x00519b1e), call5(0x00519b1e, ADDR_SAFE_BASE_0_7));
        writeAt(data, vaToRaw(data, 0x00519c36), call5(0x00519c36, ADDR_SAFE_BASE_0_7));
        writeAt(data, vaToRaw(data, 0x00519ed6), call5(0x00519ed6, ADDR_SAFE_BASE_0_7));
        writeAt(data, vaToRaw(data, 0x0051a18e), call5(0x0051a18e, ADDR_SAFE_BASE_0_7));
        writeAt(data, vaToRaw(data, 0x006a7842), call5(0x006a7842, ADDR_VALID_EXT_BOMBER));
        writeAt(data, vaToRaw(data, 0x006a7be2), call5(0x006a7be2, ADDR_VALID_EXT_BOMBER));
        writeAt(data, vaToRaw(data, 0x005ce3f3), call5(0x005ce3f3, ADDR_VALID_EXT_BOMBER));
        writeAt(data, vaToRaw(data, 0x005ceaa6), call5(0x005ceaa6, ADDR_VALID_EXT_BOMBER));

        // ===== GMT7: waiting-room 3x3 avatar live refresh (S198 -> dirty flag -> CPrepareStage::Update) =====
        writeAt(data, vaToRaw(data, ADDR_INV_DIRTY_HOOK), buildInvDirtyHook());
        writeAt(data, vaToRaw(data, SITE_INV_DIRTY), jmpWithNops(SITE_INV_DIRTY, ADDR_INV_DIRTY_HOOK, 5));

        writeAt(data, vaToRaw(data, ADDR_GMTM_TIMER_CAVE), buildGmtmTimerCave());
        writeAt(data, vaToRaw(data, ADDR_PREPARE_REFRESH_HOOK), buildPrepareStageRefreshHook());
        writeAt(data, vaToRaw(data, SITE_PREPARE_UPD), jmpWithNops(SITE_PREPARE_UPD, ADDR_PREPARE_REFRESH_HOOK, 6));

        // Write GMT9 signature
        writeAt(data, vaToRaw(data, ADDR_GM_MAGIC), MAGIC_GMT9);

        // P0-5: full PE / magic / LAA / every hook self-check BEFORE the atomic replace
        verifyPatchedImage(data);

        try {
            writeFileBytesAtomic(caPath, data, true);
        } catch (IOException ioe) {
            throw new IllegalStateException("写入 CA.exe 失败（请先关闭正在运行的游戏客户端 CA.exe 后重试）: " + ioe.getMessage(), ioe);
        }
        GmService.log("已为 CA.exe 写入实时引擎补丁 (GMT9)：真无敌改挂 CGOBomber::CanBeHitByWave(0x46040d) + "
            + "CanBeHitHazard(0x45d11c) 双受击门控 + 三处历史错挂位点还原 + 光环/穿箱指令即时生效 + "
            + "等待房间 3x3 头像实时刷新 + 局内 GM 状态隔离");
        invalidatePatchStatusCache();
        return checkTimerPatch(caPath);
    }

    // ==================== Timer Hooks (1..7) ====================

    private static byte[] buildGetRemaining1() {
        Asm a = new Asm(0x00b95200);
        a.b(0xa1).u32(ADDR_GAMEINFO);
        a.b(0x83, 0xb8, 0x70, 0x05, 0x00, 0x00, 0x0f);
        int j1 = a.jePlaceholder();
        a.b(0x83, 0x3d).u32(ADDR_GM_MODE).b(0x01);
        int j2 = a.jePlaceholder();
        a.b(0x56, 0x8b, 0xf1, 0x57);
        a.b(0x8b, 0xbe, 0x3c, 0xe0, 0x03, 0x00);
        a.jmp32(0x00532b6b);
        int unlim = a.pos();
        a.patchRel8(j1, unlim);
        a.patchRel8(j2, unlim);
        a.b(0xb8, 0xff, 0xff, 0xff, 0x7f, 0xc3);
        return a.padTo(0x40);
    }

    private static byte[] buildGetRemaining2() {
        Asm a = new Asm(0x00b95240);
        a.b(0xa1).u32(ADDR_GAMEINFO);
        a.b(0x83, 0xb8, 0x70, 0x05, 0x00, 0x00, 0x0f);
        int j1 = a.jePlaceholder();
        a.b(0x83, 0x3d).u32(ADDR_GM_MODE).b(0x01);
        int j2 = a.jePlaceholder();
        a.b(0x8b, 0x81, 0x04, 0xe0, 0x03, 0x00);
        a.b(0x3b, 0x81, 0x38, 0xe0, 0x03, 0x00);
        int jOk = a.jaePlaceholder();
        a.b(0x33, 0xc0, 0xc3);
        a.patchRel8(jOk, a.pos());
        a.jmp32(0x00532b91);
        int unlim = a.pos();
        a.patchRel8(j1, unlim);
        a.patchRel8(j2, unlim);
        a.b(0xb8, 0xff, 0xff, 0xff, 0x7f, 0xc3);
        return a.padTo(0x40);
    }

    private static byte[] buildHudTimerDispatch(int va, int countdownTarget, int slotSize) {
        Asm a = new Asm(va);
        a.b(0xa1).u32(ADDR_GAMEINFO);
        a.b(0x83, 0xb8, 0x70, 0x05, 0x00, 0x00, 0x0f);
        int j1 = a.jePlaceholder();
        a.b(0x83, 0x3d).u32(ADDR_GM_MODE).b(0x01);
        int j2 = a.jePlaceholder();
        a.jmp32(countdownTarget);
        int countup = a.pos();
        a.patchRel8(j1, countup);
        a.patchRel8(j2, countup);
        a.jmp32(0x00532b56);
        return a.padTo(slotSize);
    }

    private static byte[] buildSetRoundTimerThunk() {
        Asm a = new Asm(0x00b95480);
        a.b(0x8b, 0x44, 0x24, 0x04);
        a.b(0x83, 0x3d).u32(ADDR_GM_MODE).b(0x02);
        int jStore = a.jnePlaceholder();
        a.b(0xa1).u32(ADDR_GM_MS);
        a.patchRel8(jStore, a.pos());
        a.b(0x89, 0x81, 0x04, 0xe0, 0x03, 0x00);
        a.b(0xc2, 0x04, 0x00);
        return a.toBytes();
    }

    /**
     * Hook 6 (0x00b954c0): Entry of CGameStage::OnPracticeBoard (op 136).
     * Dispatches "GMTM" (live timer -> 0x00b95860 GMT7 cave) and "GMST" (live bomber stats/god mode
     * -> 0x00b9d400), restoring reader.pos for vanilla PracticeBoard packets.
     */
    private static byte[] buildLiveBoardHook() {
        Asm a = new Asm(0x00b954c0);
        a.b(0x53, 0x56, 0x57);                                      // push ebx; push esi; push edi
        a.b(0x8b, 0xf1);                                            // mov esi, ecx (CGameStage*)
        a.b(0x8b, 0x7c, 0x24, 0x10);                                // mov edi, [esp+0x10] (pktReader)
        a.b(0x8b, 0x5f, 0x1c);                                      // mov ebx, [edi+0x1c] (saved pos)
        a.b(0x8b, 0xcf);
        a.call32(0x0078f100);                                       // Read4 #1
        a.b(0x3d, 0x4d, 0x54, 0x4d, 0x47);                          // cmp eax, "GMTM" (0x474d544d)
        int jTimer = a.jePlaceholder();
        a.b(0x3d, 0x54, 0x53, 0x4d, 0x47);                          // cmp eax, "GMST" (0x474d5354)
        int jNotStat = a.jnePlaceholder();
        a.jmp32(ADDR_LIVE_STAT_HOOK);                               // -> LiveStatHook in .stock (esi=CGameStage*, edi=pktReader, stack has ebx/esi/edi)
        // Not GMTM/GMST -> restore reader.pos and continue original 0x00556b1d
        a.patchRel8(jNotStat, a.pos());
        a.b(0x89, 0x5f, 0x1c);
        a.b(0x8b, 0xce);
        a.b(0x5f, 0x5e, 0x5b);
        a.b(0x6a, 0x00);
        a.b(0xb8, 0x72, 0x6d, 0x82, 0x00);
        a.jmp32(0x00556b24);
        // .live_timer ("GMTM") -> GMT7 cave: interprets the payload as REMAINING MS and rebases the
        // board countdown on the already-elapsed in-match clock, so HUD and server settlement hit 0 together.
        a.patchRel8(jTimer, a.pos());
        a.jmp32(ADDR_GMTM_TIMER_CAVE);
        if (0x00b954c0 + a.pos() > 0x00b95580) throw new IllegalStateException("LiveBoardHook overflow: " + a.pos());
        return a.toBytes();
    }

    private static byte[] buildNormalBoardHook() {
        Asm a = new Asm(0x00b95580);
        a.b(0x8b, 0x86, 0xf0, 0x35, 0x00, 0x00);
        a.b(0x83, 0xa6, 0xf8, 0x35, 0x00, 0x00, 0x00);
        a.b(0x3d, 0xff, 0xff, 0xff, 0x7f);
        int jUnlim = a.jePlaceholder();
        a.b(0xa9, 0x00, 0x00, 0x00, 0x40);
        int jCust = a.jnePlaceholder();
        // Vanilla branch
        a.b(0x8b, 0x15).u32(ADDR_GM_MODE);
        a.b(0xc7, 0x05).u32(ADDR_GM_MODE).u32(0);
        a.b(0xc7, 0x05).u32(ADDR_GM_MS).u32(0);
        a.b(0x69, 0xc0, 0xe8, 0x03, 0x00, 0x00);
        a.b(0x89, 0x86, 0xf0, 0x35, 0x00, 0x00);
        a.b(0x83, 0xfa, 0x02);
        int jVanDone1 = a.jnePlaceholder();
        a.b(0x85, 0xc0);
        int jVanDone2 = a.jePlaceholder();
        emitWriteBoardsEax(a);
        int vanDone = a.pos();
        a.patchRel8(jVanDone1, vanDone);
        a.patchRel8(jVanDone2, vanDone);
        a.jmp32(0x00553b15);
        // Unlimited branch
        a.patchRel8(jUnlim, a.pos());
        a.b(0xc7, 0x05).u32(ADDR_GM_MODE).u32(1);
        a.b(0xc7, 0x05).u32(ADDR_GM_MS).u32(0);
        a.b(0xc7, 0x86, 0xf0, 0x35, 0x00, 0x00, 0, 0, 0, 0);
        a.jmp32(0x00553b15);
        // Custom seconds branch
        a.patchRel8(jCust, a.pos());
        a.b(0x25, 0xff, 0xff, 0xff, 0x3f);
        a.b(0x69, 0xc0, 0xe8, 0x03, 0x00, 0x00);
        a.b(0xc7, 0x05).u32(ADDR_GM_MODE).u32(2);
        a.b(0xa3).u32(ADDR_GM_MS);
        a.b(0x89, 0x86, 0xf0, 0x35, 0x00, 0x00);
        emitWriteBoardsEax(a);
        a.jmp32(0x00553b15);
        if (0x00b95580 + a.pos() > ADDR_GM_MODE) throw new IllegalStateException("NormalBoardHook overflow");
        return a.toBytes();
    }

    // ==================== Bomber God Mode / Tick / Live Stat Hooks (8..10 + 0x00b95820) ====================

    /**
     * Hook 8 (0x00b956b0): CGOBomber::CanBeHitByWave (0x0046040d, vtable +0x94) -> return 0 ("cannot be
     * hit") when the bomber's slot bit is set in g_gmGodMask. This is the gate CGameStage::CheckWaterWaveHit
     * (0x0054c8b3 @ 0x0054c8c8), the three derived overrides and 55+ monster/map-trap callers really use;
     * the GMT8 target 0x0045f66e was only ever reached from CGameMap::Render.
     *
     * The overwritten prologue is `push esi / mov esi, ecx / lea ecx, [esi+8]` followed by `call 0x44b790`
     * at 0x00460413 (CObfuscatedInt::Get of m_nInvincibleTimer +0x8). The original path rebuilds ecx from
     * this, so the slotId lookup (0x0045fa37, which does `add ecx, 0x4ac`) cannot corrupt it.
     */
    private static byte[] buildCanBeHitWaveHook() {
        Asm a = new Asm(0x00b956b0);
        a.b(0x56);                                                  // push esi          (replay prologue)
        a.b(0x8b, 0xf1);                                            // mov esi, ecx      (replay prologue)
        a.b(0x83, 0x3d).u32(ADDR_GM_GOD_MASK).b(0x00);              // cmp dword [g_gmGodMask], 0
        int jOrig1 = a.jePlaceholder();
        a.call32(0x0045fa37);                                       // eax = this->slotId (clobbers ecx!)
        a.b(0x83, 0xf8, 0x08);                                      // cmp eax, 8
        int jOrig2 = a.jaePlaceholder();
        a.b(0x0f, 0xa3, 0x05).u32(ADDR_GM_GOD_MASK);                // bt [g_gmGodMask], eax
        int jOrig3 = a.jncPlaceholder();
        a.b(0x33, 0xc0, 0x5e, 0xc3);                                // xor eax, eax; pop esi; ret  (immune)
        int orig = a.pos();
        a.patchRel8(jOrig1, orig);
        a.patchRel8(jOrig2, orig);
        a.patchRel8(jOrig3, orig);
        a.b(0x8d, 0x4e, 0x08);                                      // lea ecx, [esi + 8] (m_nInvincibleTimer)
        a.jmp32(0x00460413);                                        // -> call 0x44b790
        if (0x00b956b0 + a.pos() > 0x00b956e0) throw new IllegalStateException("CanBeHitWaveHook overflow: " + a.pos());
        return a.toBytes();
    }

    /**
     * Hook 9 (0x00b956e0): CGOBomber::CanBeHitHazard (0x0045d11c, vtable +0x98) -> return 0 ("cannot be
     * hit") for a protected slot. This is the trap/Boss collision gate used by
     * CGameStage::CheckBomberObjectCollision (0x0054e4ec @ 0x0054e5cf), the three derived overrides and
     * 15+ hazard callers; the GMT8 target 0x0046d959 was really OnSuperManEnd.
     *
     * The overwritten prologue is `push esi / mov esi, ecx / lea ecx, [esi+0x5b4]` followed by
     * `call 0x44b790` at 0x0045d125 (Get of m_nInvincibleTimer +0x5b4).
     */
    private static byte[] buildCanBeHitHazardHook() {
        Asm a = new Asm(0x00b956e0);
        a.b(0x56);                                                  // push esi          (replay prologue)
        a.b(0x8b, 0xf1);                                            // mov esi, ecx      (replay prologue)
        a.b(0x83, 0x3d).u32(ADDR_GM_GOD_MASK).b(0x00);              // cmp dword [g_gmGodMask], 0
        int jOrig1 = a.jePlaceholder();
        a.call32(0x0045fa37);                                       // eax = this->slotId (clobbers ecx!)
        a.b(0x83, 0xf8, 0x08);                                      // cmp eax, 8
        int jOrig2 = a.jaePlaceholder();
        a.b(0x0f, 0xa3, 0x05).u32(ADDR_GM_GOD_MASK);                // bt [g_gmGodMask], eax
        int jOrig3 = a.jncPlaceholder();
        a.b(0x33, 0xc0, 0x5e, 0xc3);                                // xor eax, eax; pop esi; ret  (immune)
        int orig = a.pos();
        a.patchRel8(jOrig1, orig);
        a.patchRel8(jOrig2, orig);
        a.patchRel8(jOrig3, orig);
        a.b(0x8d, 0x8e, 0xb4, 0x05, 0x00, 0x00);                    // lea ecx, [esi + 0x5b4] (m_nInvincibleTimer)
        a.jmp32(0x0045d125);                                        // -> call 0x44b790
        if (0x00b956e0 + a.pos() > 0x00b95710) throw new IllegalStateException("CanBeHitHazardHook overflow: " + a.pos());
        return a.toBytes();
    }

    /** Hook 10 (0x00b95710): CGOBomber::Tick (0x00469529) -> enforce Anti-Devil, Pass-Through, and SuperMan Aura! */
    private static byte[] buildBomberTickHook() {
        Asm a = new Asm(0x00b95710);
        a.b(0xa1).u32(ADDR_GM_ANTIDEVIL);
        a.b(0x0b, 0x05).u32(ADDR_GM_PASS_MASK);
        a.b(0x0b, 0x05).u32(ADDR_GM_AURA_MASK);
        a.b(0x85, 0xc0);
        int jFastDone = a.je32Placeholder();
        a.b(0x53);                                                  // push ebx
        a.b(0x8b, 0xce);                                            // mov ecx, esi
        a.call32(0x0045fa37);                                       // eax = slotId
        a.b(0x83, 0xf8, 0x08);
        int jPopDone1 = a.jae32Placeholder();
        a.b(0x8b, 0xd8);                                            // mov ebx, eax (slotId)

        // Anti-Devil: clear AutoIgnite (+0x548), ReversedDir (+0x554), MoonWalk (+0x560), SlowSpeed (+0x578)
        a.b(0x0f, 0xa3, 0x1d).u32(ADDR_GM_ANTIDEVIL);               // bt [ADDR_GM_ANTIDEVIL], ebx
        int jChkPass = a.jncPlaceholder();
        emitSetObfIntEsi(a, 0x548, 0);
        emitSetObfIntEsi(a, 0x554, 0);
        emitSetObfIntEsi(a, 0x560, 0);
        emitSetObfIntEsi(a, 0x578, 0);

        // Pass-Through: ONLY write m_fAbPassBox (+0x500) = 1.
        // NEVER write m_nHollowTimer (+0x56c) here: CGOBomber::IsHollow (0x0045e495) blocks bomb placement at 0x0045f688 & 0x0063732b!
        a.patchRel8(jChkPass, a.pos());
        a.b(0x0f, 0xa3, 0x1d).u32(ADDR_GM_PASS_MASK);
        int jChkAura = a.jncPlaceholder();
        emitSetObfIntEsi(a, 0x500, 1);

        // SuperMan Aura: m_nSuperManTimer (+0x5f0) = 180
        a.patchRel8(jChkAura, a.pos());
        a.b(0x0f, 0xa3, 0x1d).u32(ADDR_GM_AURA_MASK);
        int jPopDone2 = a.jncPlaceholder();
        emitSetObfIntEsi(a, 0x5f0, 180);

        int popDone = a.pos();
        a.patchRel32(jPopDone1, popDone);
        a.patchRel8(jPopDone2, popDone);
        a.b(0x5b);                                                  // pop ebx
        a.patchRel32(jFastDone, a.pos());
        a.b(0x8d, 0xbe, 0xf0, 0x05, 0x00, 0x00);                    // lea edi, [esi + 0x5f0]
        a.jmp32(0x0046952f);
        if (0x00b95710 + a.pos() > 0x00b95800) throw new IllegalStateException("BomberTickHook overflow: " + a.pos());
        return a.toBytes();
    }

    /**
     * Hook 11 (0x00b9d200): MonBase::OnBomberCollision (0x005863a6).
     * Blocks monster/Boss body contact if bomber's slot bit is set in g_gmGodMask.
     */
    private static byte[] buildMonCollisionHook() {
        Asm a = new Asm(ADDR_MON_COLLISION_HOOK);
        a.b(0x83, 0x3d).u32(ADDR_GM_GOD_MASK).b(0x00);              // cmp dword [g_gmGodMask], 0
        int jAllowFast = a.jePlaceholder();
        a.b(0x51, 0x52);                                            // push ecx; push edx
        a.b(0x8b, 0x4c, 0x24, 0x0c);                                // mov ecx, [esp+0x0c] (bomberPtr)
        a.b(0x85, 0xc9);                                            // test ecx, ecx
        int jAllowPop1 = a.jePlaceholder();
        a.call32(0x0045fa37);                                       // eax = slotId
        a.b(0x83, 0xf8, 0x08);                                      // cmp eax, 8
        int jAllowPop2 = a.jaePlaceholder();
        a.b(0x0f, 0xa3, 0x05).u32(ADDR_GM_GOD_MASK);                // bt [g_gmGodMask], eax
        int jAllowPop3 = a.jncPlaceholder();
        a.b(0x5a, 0x59);                                            // pop edx; pop ecx
        a.b(0xc2, 0x04, 0x00);                                      // ret 4 (block collision!)
        int allowPop = a.pos();
        a.patchRel8(jAllowPop1, allowPop);
        a.patchRel8(jAllowPop2, allowPop);
        a.patchRel8(jAllowPop3, allowPop);
        a.b(0x5a, 0x59);                                            // pop edx; pop ecx
        a.patchRel8(jAllowFast, a.pos());
        a.b(0xff, 0x74, 0x24, 0x04);                                // push [esp+4]
        a.b(0x8b, 0x01);                                            // mov eax, [ecx]
        a.jmp32(0x005863ac);
        if (a.pos() > 0x40) throw new IllegalStateException("MonCollisionHook overflow: " + a.pos());
        return a.padTo(0x40);
    }

    /**
     * Hook 12 (0x00b9d240): CGameStage::OnMonsterHitBomber (0x0054d1cc).
     * Cleans up 2 stack args (`ret 8`) when slotId is protected by g_gmGodMask.
     */
    private static byte[] buildOnMonsterHitBomberHook() {
        Asm a = new Asm(ADDR_ON_MON_HIT_HOOK);
        a.b(0x8b, 0x44, 0x24, 0x04);                                // mov eax, [esp+4] (slotId)
        a.b(0x83, 0xf8, 0x08);                                      // cmp eax, 8
        int jAllow = a.jaePlaceholder();
        a.b(0x0f, 0xa3, 0x05).u32(ADDR_GM_GOD_MASK);                // bt [g_gmGodMask], eax
        int jAllow2 = a.jncPlaceholder();
        a.b(0xc2, 0x08, 0x00);                                      // ret 8 (block monster/boss hit!)
        int allow = a.pos();
        a.patchRel8(jAllow, allow);
        a.patchRel8(jAllow2, allow);
        a.b(0x68, 0xc0, 0x0f, 0x00, 0x00);                          // push 0xfc0
        a.b(0xb8, 0x2c, 0x59, 0x82, 0x00);                          // mov eax, 0x0082592c
        a.jmp32(0x0054d1d6);
        if (a.pos() > 0x40) throw new IllegalStateException("OnMonsterHitBomberHook overflow: " + a.pos());
        return a.padTo(0x40);
    }

    /**
     * Hook 13 (0x00b9d280): CGOGameBomber::OnDie (0x0046dae4).
     * Suppresses client death state & C154(action=5) packet when slotId is in g_gmGodMask.
     */
    private static byte[] buildOnDieHook() {
        Asm a = new Asm(ADDR_ON_DIE_HOOK);
        a.b(0x83, 0x3d).u32(ADDR_GM_GOD_MASK).b(0x00);              // cmp dword [g_gmGodMask], 0
        int jAllowFast = a.jePlaceholder();
        a.b(0x51);                                                  // push ecx
        a.call32(0x0045fa37);                                       // eax = slotId
        a.b(0x59);                                                  // pop ecx
        a.b(0x83, 0xf8, 0x08);                                      // cmp eax, 8
        int jAllow2 = a.jaePlaceholder();
        a.b(0x0f, 0xa3, 0x05).u32(ADDR_GM_GOD_MASK);                // bt [g_gmGodMask], eax
        int jAllow3 = a.jncPlaceholder();
        a.b(0xc3);                                                  // ret (CGOGameBomber::OnDie has 0 stack args)
        int allow = a.pos();
        a.patchRel8(jAllowFast, allow);
        a.patchRel8(jAllow2, allow);
        a.patchRel8(jAllow3, allow);
        a.b(0x6a, 0x20);                                            // push 0x20
        a.b(0xb8, 0xf1, 0x06, 0x80, 0x00);                          // mov eax, 0x008006f1
        a.jmp32(0x0046daeb);
        if (a.pos() > 0x40) throw new IllegalStateException("OnDieHook overflow: " + a.pos());
        return a.padTo(0x40);
    }

    /**
     * Hook 14 (0x00b9d2c0): .stock ConsumeItem wrapper (0x00b9d0f9).
     * Skips calling ConsumeItem (0x0065b990) when g_gmInfSupply != 0 and returns cleanly via 0x00b9d186.
     */
    private static byte[] buildInfSupplyHook() {
        Asm a = new Asm(ADDR_INF_SUPPLY_HOOK);
        a.b(0x83, 0x3d).u32(ADDR_GM_INF_SUPPLY).b(0x00);            // cmp dword [g_gmInfSupply], 0
        int jNormal = a.jePlaceholder();
        a.b(0xc7, 0x45, 0xf8, 0x00, 0x00, 0x00, 0x00);              // mov dword ptr [ebp-8], 0
        a.jmp32(0x00b9d186);                                        // skip popfd on uninit [ebp-0xc], return cleanly
        a.patchRel8(jNormal, a.pos());
        a.b(0x57, 0x8b, 0xce);                                      // push edi; mov ecx, esi
        a.call32(0x0065b990);
        a.jmp32(0x00b9d101);
        if (a.pos() > 0x40) throw new IllegalStateException("InfSupplyHook overflow: " + a.pos());
        return a.padTo(0x40);
    }

    /**
     * LiveStatHook (0x00b9d400 in .stock): Handles "GMST" op 136 packets.
     * Entry state from LiveBoardHook: esi = CGameStage*, edi = pktReader*, stack = [edi, esi, ebx, retAddr, pktReader].
     * Reads: slotMask, cmd, arg1, arg2, arg3.
     *   cmd=1: Set persistent masks (arg1 = godMask | (auraMask<<8) | (infSupply<<16), arg2 = antiDevilMask,
     *          arg3 = passMask). Also applies the aura (+0x5f0 = 180) / pass-box (+0x500 = 1) fields of a
     *          newly enabled slot immediately, and clears them on an on->off edge. Never touches +0x56c.
     *   cmd=2: Set core stats (arg1=bombs 1..12, arg2=power 1..15, arg3=speed 4..10; 0=keep).
     *   cmd=3: Set abilities (arg1=kick 0/1/-1, arg2=throw 0/1/-1, arg3=passBox 0/1/-1).
     *   cmd=4: Native Max Preset (10 bombs + native MaxPower 0x44bcdc + native MaxSpeed 0x45e3d6 + kick + throw).
     *   cmd=5: Drop real pickupable item at target bomber's live feet (arg1=itemType, arg2=itemSeq).
     */
    private static byte[] buildLiveStatHook() {
        Asm a = new Asm(ADDR_LIVE_STAT_HOOK);
        // [esp+0]=slotMask, [esp+4]=cmd, [esp+8]=arg1, [esp+12]=arg2, [esp+16]=arg3,
        // [esp+20]=slotIdx, [esp+24]=row, [esp+28]=col, [esp+32]=itemMan
        a.b(0x83, 0xec, 0x24);                                      // sub esp, 0x24
        for (int off = 0; off <= 16; off += 4) {
            a.b(0x8b, 0xcf); a.call32(0x0078f100);                  // Read4
            a.b(0x89, 0x44, 0x24, off);                             // mov [esp + off], eax
        }

        // Check cmd == 1 (set global masks first)
        a.b(0x83, 0x7c, 0x24, 0x04, 0x01);                          // cmp dword [esp+4], 1
        int jNotCmd1 = a.jnePlaceholder();
        // P1-5: remember what GM itself forced last time, so a later off-edge can revoke exactly that
        // (and nothing else). g_gmPrevAuraMask / g_gmPrevPassMask live in .local 0x00b956a8 / 0x00b956ac.
        a.b(0xa1).u32(ADDR_GM_AURA_MASK);                           // mov eax, [g_gmAuraMask]
        a.b(0xa3).u32(ADDR_GM_PREV_AURA_MASK);                      // mov [g_gmPrevAuraMask], eax
        a.b(0xa1).u32(ADDR_GM_PASS_MASK);                           // mov eax, [g_gmPassMask]
        a.b(0xa3).u32(ADDR_GM_PREV_PASS_MASK);                      // mov [g_gmPrevPassMask], eax
        // godMask = arg1 & 0xFF; auraMask = (arg1 >> 8) & 0xFF; infSupply = (arg1 >> 16) & 1
        a.b(0x8b, 0x44, 0x24, 0x08);                                // mov eax, [esp+8] (arg1)
        a.b(0x8b, 0xd0);                                            // mov edx, eax
        a.b(0x25, 0xff, 0x00, 0x00, 0x00);                          // and eax, 0xff
        a.b(0xa3).u32(ADDR_GM_GOD_MASK);                            // mov [g_gmGodMask], eax
        a.b(0x8b, 0xc2);                                            // mov eax, edx
        a.b(0xc1, 0xe8, 0x08);                                      // shr eax, 8
        a.b(0x25, 0xff, 0x00, 0x00, 0x00);                          // and eax, 0xff
        a.b(0xa3).u32(ADDR_GM_AURA_MASK);                           // mov [g_gmAuraMask], eax
        a.b(0xc1, 0xea, 0x10);                                      // shr edx, 16
        a.b(0x83, 0xe2, 0x01);                                      // and edx, 1
        a.b(0x89, 0x15).u32(ADDR_GM_INF_SUPPLY);                    // mov [g_gmInfSupply], edx
        a.b(0x8b, 0x44, 0x24, 0x0c);                                // mov eax, [esp+12] (arg2)
        a.b(0xa3).u32(ADDR_GM_ANTIDEVIL);
        a.b(0x8b, 0x44, 0x24, 0x10);                                // mov eax, [esp+16] (arg3)
        a.b(0xa3).u32(ADDR_GM_PASS_MASK);

        a.patchRel8(jNotCmd1, a.pos());

        // Loop slot = 0..7 across active CGamePlay ([esi + 0x30cc])
        a.b(0x8b, 0x9e, 0xcc, 0x30, 0x00, 0x00);                    // mov ebx, [esi + 0x30cc] (CGamePlay*)
        a.b(0x85, 0xdb);                                            // test ebx, ebx
        int jExitNull = a.je32Placeholder();
        a.b(0xc7, 0x44, 0x24, 0x14, 0x00, 0x00, 0x00, 0x00);        // mov dword [esp+20], 0 (slot=0)

        int loopTop = a.pos();
        a.b(0x8b, 0x44, 0x24, 0x14);                                // mov eax, [esp+20] (slot)
        a.b(0x0f, 0xa3, 0x44, 0x24, 0x00);                          // bt [esp+0] (slotMask), eax
        int jNextSkip = a.jnc32Placeholder();

        // Lookup CGOBomber* = CGamePlay::GetBomber(slot) -> edi
        a.b(0x50);                                                  // push slot
        a.b(0x8b, 0xcb);                                            // mov ecx, ebx
        a.call32(0x00533d5c);                                       // GetBomber(slot) -> eax
        a.b(0x85, 0xc0);
        int jNextNull = a.je32Placeholder();
        a.b(0x8b, 0xf8);                                            // mov edi, eax (CGOBomber*)

        // Dispatch cmd ([esp+4]):
        a.b(0x8b, 0x44, 0x24, 0x04);                                // mov eax, cmd
        a.b(0x83, 0xf8, 0x01);                                      // cmd == 1?
        int jTry2 = a.jnePlaceholder();
        // cmd == 1: push the mask change into this slot's live fields IMMEDIATELY, then revoke on an
        // on -> off edge. Never touches +0x56c (m_nHollowTimer: IsHollow() would block bomb placement)
        // and never wipes a native SuperMan aura (+0x5f0) / native pass-box (+0x500) the player picked up:
        // the off path only runs for a slot GM itself forced on the previous packet.
        a.b(0x8b, 0x44, 0x24, 0x14);                                // mov eax, [esp+20] (slot)
        a.b(0x0f, 0xa3, 0x05).u32(ADDR_GM_AURA_MASK);               // bt [g_gmAuraMask], eax
        int jAuraNotOn = a.jncPlaceholder();                        // off -> maybe an on->off edge
        emitSetObfIntEdi(a, 0x5f0, 180);                            // on: m_nSuperManTimer = 180 right now
        int jAuraDone = a.jmp32Placeholder();
        a.patchRel8(jAuraNotOn, a.pos());
        a.b(0x0f, 0xa3, 0x05).u32(ADDR_GM_PREV_AURA_MASK);          // bt [g_gmPrevAuraMask], eax
        int jSkipAuraClr = a.jncPlaceholder();                      // GM never forced aura here -> keep native
        emitSetObfIntEdi(a, 0x5f0, 0);                              // off edge: clear m_nSuperManTimer
        int auraDone = a.pos();
        a.patchRel8(jSkipAuraClr, auraDone);
        a.patchRel32(jAuraDone, auraDone);

        a.b(0x8b, 0x44, 0x24, 0x14);                                // mov eax, [esp+20] (slot)
        a.b(0x0f, 0xa3, 0x05).u32(ADDR_GM_PASS_MASK);               // bt [g_gmPassMask], eax
        int jPassNotOn = a.jncPlaceholder();
        emitSetObfIntEdi(a, 0x500, 1);                              // on: m_fAbPassBox = 1 right now
        int jPassDoneJmp = a.jmp32Placeholder();
        a.patchRel8(jPassNotOn, a.pos());
        a.b(0x0f, 0xa3, 0x05).u32(ADDR_GM_PREV_PASS_MASK);          // bt [g_gmPrevPassMask], eax
        int jSkipPassClr = a.jncPlaceholder();                      // GM never forced pass-box here
        emitSetObfIntEdi(a, 0x500, 0);                              // off edge: clear m_fAbPassBox ONLY (+0x56c untouched!)
        int passDone = a.pos();
        a.patchRel8(jSkipPassClr, passDone);
        a.patchRel32(jPassDoneJmp, passDone);
        int jNextFrom1 = a.jmp32Placeholder();

        // cmd == 2: Set core stats (arg1=bombs, arg2=power, arg3=speed)
        a.patchRel8(jTry2, a.pos());
        a.b(0x83, 0xf8, 0x02);
        int jTry3 = a.jnePlaceholder();
        // bombs (arg1 -> [edi+0x440])
        a.b(0x8b, 0x44, 0x24, 0x08);
        a.b(0x85, 0xc0);
        int jSkipB = a.jlePlaceholder();
        a.b(0x50); a.b(0x8d, 0x8f, 0x40, 0x04, 0x00, 0x00); a.call32(0x0044b4d1);
        a.patchRel8(jSkipB, a.pos());
        // power (arg2 -> [edi+0x44c])
        a.b(0x8b, 0x44, 0x24, 0x0c);
        a.b(0x85, 0xc0);
        int jSkipP = a.jlePlaceholder();
        a.b(0x50); a.b(0x8d, 0x8f, 0x4c, 0x04, 0x00, 0x00); a.call32(0x0044b4d1);
        a.patchRel8(jSkipP, a.pos());
        // speed (arg3 -> [edi+0x4e8])
        a.b(0x8b, 0x44, 0x24, 0x10);
        a.b(0x85, 0xc0);
        int jSkipS = a.jlePlaceholder();
        a.b(0x50); a.b(0x8d, 0x8f, 0xe8, 0x04, 0x00, 0x00); a.call32(0x0044b4d1);
        a.patchRel8(jSkipS, a.pos());
        int jNextFrom2 = a.jmp32Placeholder();

        // cmd == 3: Set abilities (arg1=kick, arg2=throw, arg3=passBox; <0 = keep)
        a.patchRel8(jTry3, a.pos());
        a.b(0x83, 0xf8, 0x03);
        int jTry4 = a.jnePlaceholder();
        a.b(0x8b, 0x44, 0x24, 0x08); a.b(0x85, 0xc0);
        int jSkipK = a.jsPlaceholder();
        a.b(0x50); a.b(0x8b, 0xcf); a.call32(0x0045e46b);           // SetKick(arg1)
        a.patchRel8(jSkipK, a.pos());
        a.b(0x8b, 0x44, 0x24, 0x0c); a.b(0x85, 0xc0);
        int jSkipT = a.jsPlaceholder();
        a.b(0x50); a.b(0x8b, 0xcf); a.call32(0x0045e4f3);           // SetThrow(arg2)
        a.patchRel8(jSkipT, a.pos());
        a.b(0x8b, 0x44, 0x24, 0x10); a.b(0x85, 0xc0);
        int jSkipPB = a.jsPlaceholder();
        a.b(0x50); a.b(0x8d, 0x8f, 0x00, 0x05, 0x00, 0x00); a.call32(0x0044b4d1); // m_fAbPassBox
        a.patchRel8(jSkipPB, a.pos());
        int jNextFrom3 = a.jmp32Placeholder();

        // cmd == 4: Native Max Preset (10 bombs + native MaxPower + native MaxSpeed + Kick + Throw)
        a.patchRel8(jTry4, a.pos());
        a.b(0x83, 0xf8, 0x04);
        int jTry5 = a.jnePlaceholder();
        emitSetObfIntEdi(a, 0x440, 10);                             // m_nBombCount = 10
        a.b(0x8d, 0x8f, 0x38, 0x04, 0x00, 0x00); a.call32(0x0044bcdc); // CBombBag::SetMaxPower()
        a.b(0x8b, 0xcf); a.call32(0x0045e3d6);                      // CGOBomber::SetMaxSpeed()
        a.b(0x6a, 0x01, 0x8b, 0xcf); a.call32(0x0045e46b);          // Kick = 1
        a.b(0x6a, 0x01, 0x8b, 0xcf); a.call32(0x0045e4f3);          // Throw = 1
        int jNextFrom4 = a.jmp32Placeholder();

        // cmd == 5: Spawn real item at bomber's live feet (arg1=itemType, arg2=itemSeq)
        a.patchRel8(jTry5, a.pos());
        a.b(0x83, 0xf8, 0x05);
        int jSkip5 = a.jnePlaceholder();
        a.b(0x8b, 0xcf); a.call32(0x0046db62);                      // row = [edi+0x44]/40
        a.b(0x89, 0x44, 0x24, 0x18);                                // [esp+24] = row
        a.b(0x8b, 0xcf); a.call32(0x0046db71);                      // col = [edi+0x38]/40
        a.b(0x89, 0x44, 0x24, 0x1c);                                // [esp+28] = col
        a.b(0x83, 0x7c, 0x24, 0x18, 0x1e);                          // cmp row, 30
        int jBadRow = a.jaePlaceholder();
        a.b(0x83, 0x7c, 0x24, 0x1c, 0x1e);                          // cmp col, 30
        int jBadCol = a.jaePlaceholder();
        a.b(0x8b, 0xcb); a.call32(0x00532c3f);                      // ecx=ebx(CGamePlay*), GetItemMan()
        a.b(0x85, 0xc0);
        int jNullIM = a.jePlaceholder();
        a.b(0x89, 0x44, 0x24, 0x20);                                // [esp+32] = itemMan
        // Call 0x0055fe7a(itemType, row, col) on itemMan
        a.b(0x8b, 0xd4);                                            // mov edx, esp
        a.b(0xff, 0x72, 0x1c);                                      // push dword [edx+0x1c] (col)
        a.b(0xff, 0x72, 0x18);                                      // push dword [edx+0x18] (row)
        a.b(0xff, 0x72, 0x08);                                      // push dword [edx+0x08] (itemType)
        a.b(0x8b, 0x4a, 0x20);                                      // mov ecx, [edx+0x20] (itemMan)
        a.call32(0x0055fe7a);
        // Call 0x0055c96f(-1, -1, row, col, seq, itemType, 0x0a) on itemMan
        a.b(0x8b, 0xd4);                                            // mov edx, esp
        a.b(0x6a, 0x0a);                                            // push 0x0a
        a.b(0xff, 0x72, 0x08);                                      // push dword [edx+0x08] (itemType)
        a.b(0xff, 0x72, 0x0c);                                      // push dword [edx+0x0c] (seq)
        a.b(0xff, 0x72, 0x1c);                                      // push dword [edx+0x1c] (col)
        a.b(0xff, 0x72, 0x18);                                      // push dword [edx+0x18] (row)
        a.b(0x6a, 0xff);                                            // push -1
        a.b(0x6a, 0xff);                                            // push -1
        a.b(0x8b, 0x4a, 0x20);                                      // mov ecx, [edx+0x20] (itemMan)
        a.call32(0x0055c96f);
        int end5 = a.pos();
        a.patchRel8(jSkip5, end5);
        a.patchRel8(jBadRow, end5);
        a.patchRel8(jBadCol, end5);
        a.patchRel8(jNullIM, end5);

        // Loop next: slot++ < 8
        int loopNext = a.pos();
        a.patchRel32(jNextSkip, loopNext);
        a.patchRel32(jNextNull, loopNext);
        a.patchRel32(jNextFrom1, loopNext);
        a.patchRel32(jNextFrom2, loopNext);
        a.patchRel32(jNextFrom3, loopNext);
        a.patchRel32(jNextFrom4, loopNext);
        a.b(0xff, 0x44, 0x24, 0x14);                                // inc dword [esp+20]
        a.b(0x83, 0x7c, 0x24, 0x14, 0x08);                          // cmp dword [esp+20], 8
        a.jl32(loopTop);

        int exitPos = a.pos();
        a.patchRel32(jExitNull, exitPos);
        a.b(0x83, 0xc4, 0x24);                                      // add esp, 0x24
        a.b(0x5f, 0x5e, 0x5b);                                      // pop edi; pop esi; pop ebx
        a.b(0xc2, 0x04, 0x00);                                      // ret 4
        if (ADDR_LIVE_STAT_HOOK + a.pos() > 0x00b9d900) throw new IllegalStateException("LiveStatHook overflow: " + a.pos());
        return a.toBytes();
    }

    /**
     * GMT6 Hook 15 (0x00b9d900): CStagePrepare::RefreshSelectedCharacterUI (0x0051d2f2).
     * Prevents out-of-bounds write to [esi + eax*0x218 + 0x36fc] when eax >= 8 or eax < 0 (extended characters),
     * and prevents extended characters from being forced to Random (0xd) at 0x0051d30d!
     */
    private static byte[] buildPrepareBtnGuardHook() {
        Asm a = new Asm(ADDR_PREPARE_BTN_HOOK);
        a.b(0x89, 0x45, 0xf0);                                      // mov [ebp - 0x10], eax
        a.b(0x83, 0xf8, 0x08);                                      // cmp eax, 8 (unsigned: catches >=8 and <0!)
        int jNotBase = a.jaePlaceholder();
        a.b(0x69, 0xc0, 0x18, 0x02, 0x00, 0x00);                    // imul eax, eax, 0x218
        a.b(0x89, 0xbc, 0x30, 0xfc, 0x36, 0x00, 0x00);              // mov [eax + esi + 0x36fc], edi
        a.jmp32(0x0051d302);
        a.patchRel8(jNotBase, a.pos());
        a.b(0x83, 0xf8, 0x0d);                                      // cmp eax, 0x0d (true Random?)
        int jExt = a.jnePlaceholder();
        a.jmp32(0x0051d302);                                        // let vanilla Random branch highlight '?'
        a.patchRel8(jExt, a.pos());
        // Extended character: write safe UI base index 0 into [ebp - 0xc], keep Random flag OFF!
        a.b(0x6a, 0x00);                                            // push 0
        a.b(0x8b, 0x4d, 0xf4);                                      // mov ecx, [ebp - 0x0c]
        a.call32(0x0044b4d1);                                       // CObfuscatedInt::Set(0)
        a.jmp32(0x0051d333);                                        // skip 0x51d30d Random override
        if (a.pos() > 0x40) throw new IllegalStateException("PrepareBtnGuardHook overflow: " + a.pos());
        return a.padTo(0x40);
    }

    /**
     * GMT6 Hook 16 (0x00b9d940): Safe 0..7 UI index mapper for CStagePrepare 8-element nameplate/color tables.
     * __thiscall(int bomberId): calls 0x006b4b13(bomberId) and clamps out-of-range (>=8 or <0) to 0.
     */
    private static byte[] buildSafeBase07Helper() {
        Asm a = new Asm(ADDR_SAFE_BASE_0_7);
        a.b(0xff, 0x74, 0x24, 0x04);                                // push dword ptr [esp + 4]
        a.call32(0x006b4b13);                                       // __thiscall (stdcall pops 4)
        a.b(0x83, 0xf8, 0x08);                                      // cmp eax, 8 (unsigned)
        int jOk = a.jcPlaceholder();                                // jb .ok
        a.b(0x33, 0xc0);                                            // xor eax, eax
        a.patchRel8(jOk, a.pos());
        a.b(0xc2, 0x04, 0x00);                                      // ret 4
        if (a.pos() > 0x20) throw new IllegalStateException("SafeBase07Helper overflow: " + a.pos());
        return a.padTo(0x20);
    }

    /**
     * GMT6 Hook 17 (0x00b9d960): Extended character preview validator (__thiscall(int bomberId), ecx=CBomberAttrMan*).
     * Allows all valid Attr/BomberAttr slots (0..31, including type 3/4/5) except 13 (Random).
     */
    private static byte[] buildValidExtBomberHelper() {
        Asm a = new Asm(ADDR_VALID_EXT_BOMBER);
        a.b(0x8b, 0x44, 0x24, 0x04);                                // mov eax, [esp + 4]
        a.b(0x83, 0xf8, 0x0d);                                      // cmp eax, 0x0d (Random?)
        int jZero = a.jePlaceholder();
        a.jmp32(0x006b426d);                                        // tail-call CBomberAttrMan::IsValidSlot(bomberId)
        a.patchRel8(jZero, a.pos());
        a.b(0x33, 0xc0);                                            // xor eax, eax
        a.b(0xc2, 0x04, 0x00);                                      // ret 4
        if (a.pos() > 0x20) throw new IllegalStateException("ValidExtBomberHelper overflow: " + a.pos());
        return a.padTo(0x20);
    }

    /**
     * GMT7 Hook 18 (0x00b95820): the S198 UserInventory tail call at 0x00675915 (call 0x00671c3a, which
     * recomputes both local 8-slot maps). Replays that exact call, then raises g_gmInvDirty so the
     * waiting-room stage repaints its 3x3 avatar grid + hover/click mapping on the next update tick.
     */
    private static byte[] buildInvDirtyHook() {
        Asm a = new Asm(ADDR_INV_DIRTY_HOOK);
        a.call32(0x00671c3a);                                       // original: recompute both local 8-slot maps
        a.b(0xc7, 0x05).u32(ADDR_GM_INV_DIRTY).u32(1);              // mov dword [g_gmInvDirty], 1
        a.jmp32(SITE_INV_DIRTY + 5);                                // -> 0x0067591a
        if (a.pos() > 0x20) throw new IllegalStateException("InvDirtyHook overflow: " + a.pos());
        return a.padTo(0x20);
    }

    /**
     * GMT7 live timer cave (0x00b95860), entered from LiveBoardHook with ebx/esi/edi already pushed,
     * esi = CGameStage*, edi = pktReader.
     *
     * P1-7 protocol: the "GMTM" payload now carries "how many milliseconds are left from NOW" instead of an
     * absolute limit. The board countdown is rendered as limit - (clock - baseline), so the new limit is
     * rebased as "already elapsed + remaining ms". That makes an unlimited -> limited switch or a mid-match
     * limit change land exactly on the server deadline instead of restarting a fresh full countdown.
     */
    private static byte[] buildGmtmTimerCave() {
        Asm a = new Asm(ADDR_GMTM_TIMER_CAVE);
        a.b(0x8b, 0xcf); a.call32(0x0078f100);                      // mode
        a.b(0x8b, 0xd8);                                            // mov ebx, eax (mode)
        a.b(0x8b, 0xcf); a.call32(0x0078f100);                      // remaining milliseconds
        a.b(0x89, 0x1d).u32(ADDR_GM_MODE);                          // mov [g_gmMode], ebx
        a.b(0xc7, 0x05).u32(ADDR_GM_MS).u32(0);                     // mov dword [g_gmMs], 0
        a.b(0x83, 0xfb, 0x01);                                      // cmp ebx, 1 (unlimited?)
        int jRet1 = a.jePlaceholder();
        a.b(0x83, 0xfb, 0x02);                                      // cmp ebx, 2 (custom limit?)
        int jRet2 = a.jnePlaceholder();
        a.b(0x85, 0xc0);                                            // test eax, eax
        int jRet3 = a.jlePlaceholder();
        a.b(0x50);                                                  // push eax (remaining ms)
        a.b(0x33, 0xff);                                            // xor edi, edi (0 = no board limit stored yet)
        // Board 1 = [stage+0x30cc]
        a.b(0x8b, 0x8e).u32(0x30cc);                                // mov ecx, [esi+0x30cc]
        a.b(0x85, 0xc9);                                            // test ecx, ecx
        int jNoB1 = a.jePlaceholder();
        a.b(0x51);                                                  // push ecx (board)
        a.b(0x81, 0xc1).u32(0x3e008);                               // add ecx, 0x3e008 (timer object)
        a.call32(0x00532840);                                       // eax = elapsed ms of this board clock
        a.b(0x59);                                                  // pop ecx (board)
        a.b(0x03, 0x04, 0x24);                                      // add eax, [esp] (remaining ms)
        a.b(0x89, 0x81).u32(0x3e004);                               // mov [ecx+0x3e004], eax (rebased limit)
        a.b(0xa3).u32(ADDR_GM_MS);                                  // mov [g_gmMs], eax (rebased limit, NOT raw remaining)
        a.b(0x6a, 0x01, 0x5f);                                      // push 1; pop edi
        a.patchRel8(jNoB1, a.pos());
        // Board 2 = [stage+0x30d4]
        a.b(0x8b, 0x8e).u32(0x30d4);                                // mov ecx, [esi+0x30d4]
        a.b(0x85, 0xc9);                                            // test ecx, ecx
        int jNoB2 = a.jePlaceholder();
        a.b(0x51);                                                  // push ecx (board)
        a.b(0x81, 0xc1).u32(0x3e008);                               // add ecx, 0x3e008
        a.call32(0x00532840);                                       // eax = elapsed ms
        a.b(0x59);                                                  // pop ecx (board)
        a.b(0x03, 0x04, 0x24);                                      // add eax, [esp]
        a.b(0x89, 0x81).u32(0x3e004);                               // mov [ecx+0x3e004], eax
        a.b(0x85, 0xff);                                            // test edi, edi (main board already wrote it?)
        int jKeepB2 = a.jnePlaceholder();
        a.b(0xa3).u32(ADDR_GM_MS);                                  // mov [g_gmMs], eax
        a.b(0x6a, 0x01, 0x5f);                                      // push 1; pop edi
        a.patchRel8(jKeepB2, a.pos());
        a.patchRel8(jNoB2, a.pos());
        a.b(0x58);                                                  // pop eax (remaining ms)
        // SetRoundTimerThunk copies [g_gmMs] into [board+0x3e004] whenever mode == 2, so it must hold the
        // same rebased limit as the boards; only when both boards were absent does raw remaining ms apply.
        a.b(0x85, 0xff);                                            // test edi, edi
        int jKeepNone = a.jnePlaceholder();
        a.b(0xa3).u32(ADDR_GM_MS);                                  // mov [g_gmMs], eax (raw remaining, no board)
        a.patchRel8(jKeepNone, a.pos());
        int retPos = a.pos();
        a.patchRel8(jRet1, retPos);
        a.patchRel8(jRet2, retPos);
        a.patchRel8(jRet3, retPos);
        a.b(0x5f, 0x5e, 0x5b);                                      // pop edi; pop esi; pop ebx
        a.b(0xc2, 0x04, 0x00);                                      // ret 4 (pktReader)
        if (ADDR_GMTM_TIMER_CAVE + a.pos() > 0x00b95900) throw new IllegalStateException("GmtmTimerCave overflow: " + a.pos());
        return a.toBytes();
    }

    /**
     * GMT7 Hook 19 (0x00b9d980): entry of CPrepareStage::Update (0x00523157, virtual +0x1b8 called by
     * 0x0051cc77 every ~30ms). Consumes g_gmInvDirty and rebuilds the waiting room's 3x3 grid:
     *   1. triple identity check (main window non-null, stage id == 0x0c, [mainWnd+0xb8] == this,
     *      [this] == main vtable 0x008a35d4);
     *   2. 0x0051cecc(stage + 0x2fa4) -> rebuild the hover/click mapping table;
     *   3. base pass: sprite(Etc/SelChara%02d name of bomberId i) -> [stage + 0x36a8 + i*0x218];
     *   4. override pass for inventory 0 then 1: for each of the 8 avatars of that inventory, when the
     *      bomber id is valid, overwrite the slot with that bomber's own sprite (native priority order).
     * All registers and flags are saved; the overwritten 6 prologue bytes are replayed verbatim.
     */
    private static byte[] buildPrepareStageRefreshHook() {
        Asm a = new Asm(ADDR_PREPARE_REFRESH_HOOK);
        a.b(0x9c);                                                  // pushfd
        a.b(0x60);                                                  // pushad
        a.b(0x83, 0xec, 0x08);                                      // sub esp, 8   ([esp]=inv, [esp+4]=bomberId)
        a.b(0x8b, 0x74, 0x24, 0x20);                                // mov esi, [esp+0x20] (this == stage)

        a.b(0x83, 0x3d).u32(ADDR_GM_INV_DIRTY).b(0x00);             // cmp dword [g_gmInvDirty], 0
        int jDone1 = a.je32Placeholder();
        a.b(0xa1).u32(0x00993ccc);                                  // mov eax, [CMainWnd*]
        a.b(0x85, 0xc0);                                            // test eax, eax
        int jDone2 = a.je32Placeholder();
        a.b(0x83, 0xb8, 0xc0, 0x00, 0x00, 0x00, 0x0c);              // cmp dword [eax+0xc0], 0x0c (waiting room)
        int jDone3 = a.jne32Placeholder();
        a.b(0x39, 0xb0, 0xb8, 0x00, 0x00, 0x00);                    // cmp dword [eax+0xb8], esi (current stage)
        int jDone4 = a.jne32Placeholder();
        a.b(0x81, 0x3e).u32(0x008a35d4);                            // cmp dword [esi], 0x008a35d4 (main vtable)
        int jDone5 = a.jne32Placeholder();

        a.b(0xc7, 0x05).u32(ADDR_GM_INV_DIRTY).u32(0);              // consume the flag
        a.b(0x8d, 0x8e).u32(0x2fa4);                                // lea ecx, [esi + 0x2fa4]
        a.call32(0x0051cecc);                                       // rebuild 3x3 hover/click mapping

        // ---- base pass: 8 slots get their plain Etc/SelChara%02d sprite back ----
        a.b(0x83, 0x3d).u32(0x0099548c).b(0x00);                    // cmp dword [name table], 0
        int jNoNames = a.je32Placeholder();
        a.b(0x33, 0xdb);                                            // xor ebx, ebx
        int baseTop = a.pos();
        a.b(0x53);                                                  // push ebx (bomberId)
        a.b(0x8b, 0x0d).u32(0x0099548c);                            // mov ecx, [name table]
        a.call32(0x004d71b7);                                       // eax = stlp_std::string* name
        emitStlpStrToSprite(a);
        a.b(0x69, 0xd3, 0x18, 0x02, 0x00, 0x00);                    // imul edx, ebx, 0x218
        a.b(0x89, 0x84, 0x16).u32(0x36a8);                          // mov [esi + edx + 0x36a8], eax
        a.b(0x43);                                                  // inc ebx
        a.b(0x83, 0xfb, 0x08);                                      // cmp ebx, 8
        a.jl32(baseTop);

        // ---- override pass: inventory 0 -> 1, native priority order ----
        a.b(0x83, 0x3d).u32(0x00993e68).b(0x00);                    // cmp dword [inventory manager], 0
        int jNoInv = a.je32Placeholder();
        a.b(0x83, 0x3d).u32(0x00993c4c).b(0x00);                    // cmp dword [CBomberAttrMan], 0
        int jNoAttr = a.je32Placeholder();
        a.b(0x33, 0xff);                                            // xor edi, edi (inventory index)
        int invTop = a.pos();
        a.b(0x57);                                                  // push edi
        a.b(0x8b, 0x0d).u32(0x00993e68);                            // mov ecx, [inventory manager]
        a.call32(0x006711e5);                                       // eax = inventory object (or null)
        a.b(0x85, 0xc0);                                            // test eax, eax
        int jInvNull = a.je32Placeholder();
        a.b(0x89, 0x04, 0x24);                                      // mov [esp], eax (inv)
        a.b(0x33, 0xdb);                                            // xor ebx, ebx
        int slotTop = a.pos();
        a.b(0x8b, 0x0c, 0x24);                                      // mov ecx, [esp] (inv)
        a.b(0x53);                                                  // push ebx
        a.call32(0x0065975c);                                       // eax = bomberId of inventory slot i
        // 0x0065975c returns the SLOT INDEX itself (ebx, 0..7) when that slot carries no override card
        // (0x0065978c: mov eax, esi; ret 4). Without this guard every empty inventory - including 2P in a
        // single-player room, whose 0x006711e5 manager pointer is non-null - would repaint all 8 base
        // avatars and wipe the other player's super-character icons.
        a.b(0x39, 0xd8);                                            // cmp eax, ebx (no card -> base slot id)
        int jSkipBase = a.je32Placeholder();
        a.b(0x83, 0xf8, 0x08);                                      // cmp eax, 8
        int jSkipLow = a.jb32Placeholder();                         // unsigned < 8 -> plain base bomber, skip
        a.b(0x83, 0xf8, 0x0d);                                      // cmp eax, 0x0d (Random)
        int jSkipRandom = a.je32Placeholder();
        a.b(0x89, 0x44, 0x24, 0x04);                                // mov [esp+4], eax (bomberId)
        // native validity range check first, then GMT6's widened 0..31 attribute check
        a.b(0x8b, 0x0d).u32(0x00993c4c);                            // mov ecx, [CBomberAttrMan]
        a.b(0xff, 0x74, 0x24, 0x04);                                // push dword [esp+4]
        a.call32(0x0051969c);                                       // native IsValidBomber
        a.b(0x85, 0xc0);                                            // test eax, eax
        int jValid = a.jne32Placeholder();
        a.b(0x8b, 0x0d).u32(0x00993c4c);                            // mov ecx, [CBomberAttrMan]
        a.b(0xff, 0x74, 0x24, 0x04);                                // push dword [esp+4]
        a.call32(0x006b426d);                                       // extended 0..31 attribute slot check
        a.b(0x85, 0xc0);                                            // test eax, eax
        int jSlotNext = a.je32Placeholder();
        int haveId = a.pos();
        a.patchRel32(jValid, haveId);
        a.b(0xff, 0x74, 0x24, 0x04);                                // push dword [esp+4] (bomberId)
        a.b(0x8b, 0x0d).u32(0x0099548c);                            // mov ecx, [name table]
        a.call32(0x004d71b7);                                       // eax = stlp_std::string* name
        emitStlpStrToSprite(a);
        a.b(0x69, 0xd3, 0x18, 0x02, 0x00, 0x00);                    // imul edx, ebx, 0x218
        a.b(0x89, 0x84, 0x16).u32(0x36a8);                          // mov [esi + edx + 0x36a8], eax
        int slotNext = a.pos();
        a.patchRel32(jSlotNext, slotNext);
        a.patchRel32(jSkipBase, slotNext);
        a.patchRel32(jSkipLow, slotNext);
        a.patchRel32(jSkipRandom, slotNext);
        a.b(0x43);                                                  // inc ebx
        a.b(0x83, 0xfb, 0x08);                                      // cmp ebx, 8
        a.jl32(slotTop);
        int invNext = a.pos();
        a.patchRel32(jInvNull, invNext);
        a.b(0x47);                                                  // inc edi
        a.b(0x83, 0xff, 0x02);                                      // cmp edi, 2
        a.jl32(invTop);

        int done = a.pos();
        a.patchRel32(jDone1, done);
        a.patchRel32(jDone2, done);
        a.patchRel32(jDone3, done);
        a.patchRel32(jDone4, done);
        a.patchRel32(jDone5, done);
        a.patchRel32(jNoNames, done);
        a.patchRel32(jNoInv, done);
        a.patchRel32(jNoAttr, done);
        a.b(0x83, 0xc4, 0x08);                                      // add esp, 8
        a.b(0x61);                                                  // popad
        a.b(0x9d);                                                  // popfd
        // Replay the 6 overwritten prologue bytes of 0x00523157, then continue the original body
        a.b(0x55, 0x8b, 0xec, 0x56, 0x8b, 0xf1);                    // push ebp; mov ebp,esp; push esi; mov esi,ecx
        a.jmp32(0x0052315d);
        if (ADDR_PREPARE_REFRESH_HOOK + a.pos() > 0x00b9de00) throw new IllegalStateException("PrepareStageRefreshHook overflow: " + a.pos());
        return a.toBytes();
    }

    /**
     * Converts the stlp_std::string* in eax into its C string (SSO aware, verified against CA.exe
     * 0x00402380 / 0x00b95400 / 0x00b95800: cstr = s when [s+0x14] == s+0x10, else [s]), then resolves the
     * CImageLib sprite through 0x0075e980 -> 0x0075ec60(cstr, 0, 0, 0) and leaves the CDataI16* in eax.
     */
    private static void emitStlpStrToSprite(Asm a) {
        a.b(0x8d, 0x50, 0x10);                                      // lea edx, [eax+0x10]
        a.b(0x39, 0x50, 0x14);                                      // cmp dword [eax+0x14], edx
        int jSso = a.jePlaceholder();
        a.b(0x8b, 0x00);                                            // mov eax, [eax] (heap buffer)
        a.patchRel8(jSso, a.pos());
        a.b(0x6a, 0x00, 0x6a, 0x00, 0x6a, 0x00);                    // push 0; push 0; push 0
        a.b(0x50);                                                  // push eax (name)
        a.call32(0x0075e980);                                       // eax = CImageLib*
        a.b(0x8b, 0xc8);                                            // mov ecx, eax
        a.call32(0x0075ec60);                                       // __thiscall Get(cstr,0,0,0) -> CDataI16*
    }

    private static byte[] call5(int fromVa, int toVa) {
        Asm a = new Asm(fromVa);
        a.call32(toVa);
        return a.toBytes();
    }

    private static void emitSetObfIntEsi(Asm a, int fieldOff, int value) {
        if (value >= -128 && value <= 127) a.b(0x6a, value & 0xFF);
        else a.b(0x68).u32(value);
        a.b(0x8d, 0x8e).u32(fieldOff);                              // lea ecx, [esi + fieldOff]
        a.call32(0x0044b4d1);                                       // CObfuscatedInt::Set
    }

    private static void emitSetObfIntEdi(Asm a, int fieldOff, int value) {
        if (value >= -128 && value <= 127) a.b(0x6a, value & 0xFF);
        else a.b(0x68).u32(value);
        a.b(0x8d, 0x8f).u32(fieldOff);                              // lea ecx, [edi + fieldOff]
        a.call32(0x0044b4d1);                                       // CObfuscatedInt::Set
    }

    private static void emitWriteBoardsEax(Asm a) {
        a.b(0x8b, 0x96, 0xcc, 0x30, 0x00, 0x00);
        a.b(0x85, 0xd2, 0x74, 0x06);
        a.b(0x89, 0x82, 0x04, 0xe0, 0x03, 0x00);
        a.b(0x8b, 0x96, 0xd4, 0x30, 0x00, 0x00);
        a.b(0x85, 0xd2, 0x74, 0x06);
        a.b(0x89, 0x82, 0x04, 0xe0, 0x03, 0x00);
    }

    // ==================== Utilities ====================

    private static int vaToRaw(byte[] data, int va) {
        int rva = va - IMAGE_BASE;
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int peOff = bb.getInt(0x3C);
        if (peOff <= 0 || peOff + 24 >= data.length || data[peOff] != 'P' || data[peOff + 1] != 'E') {
            throw new IllegalStateException("Invalid PE header");
        }
        int numSec = bb.getShort(peOff + 6) & 0xFFFF;
        int optSize = bb.getShort(peOff + 20) & 0xFFFF;
        int secTable = peOff + 24 + optSize;
        for (int i = 0; i < numSec; i++) {
            int off = secTable + i * 40;
            int secVa = bb.getInt(off + 12);
            int secRSize = bb.getInt(off + 16);
            int secRaw = bb.getInt(off + 20);
            if (rva >= secVa && rva < secVa + secRSize) {
                return secRaw + (rva - secVa);
            }
        }
        throw new IllegalStateException(String.format("VA 0x%08x not mapped in PE raw sections", va));
    }

    private static void expandSectionVirtualSize(byte[] data, String secName, int minVSize) {
        ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int peOff = bb.getInt(0x3C);
        int numSec = bb.getShort(peOff + 6) & 0xFFFF;
        int optSize = bb.getShort(peOff + 20) & 0xFFFF;
        int secTable = peOff + 24 + optSize;
        for (int i = 0; i < numSec; i++) {
            int off = secTable + i * 40;
            StringBuilder sb = new StringBuilder();
            for (int j = 0; j < 8; j++) {
                byte b = data[off + j];
                if (b == 0) break;
                sb.append((char) (b & 0xFF));
            }
            if (secName.equals(sb.toString())) {
                int vSize = bb.getInt(off + 8);
                int rSize = bb.getInt(off + 16);
                if (minVSize > rSize) {
                    throw new IllegalStateException(secName + " SizeOfRawData too small: 0x" + Integer.toHexString(rSize));
                }
                if (vSize < minVSize) {
                    bb.putInt(off + 8, minVSize);
                }
                return;
            }
        }
        throw new IllegalStateException("PE section not found: " + secName);
    }

    private static byte[] jmpWithNops(int fromVa, int toVa, int totalLen) {
        Asm a = new Asm(fromVa);
        a.jmp32(toVa);
        while (a.pos() < totalLen) a.b(0x90);
        return a.toBytes();
    }

    /** True when the site still holds the vanilla bytes, or already holds our own hook. */
    private static boolean alreadyGmt6Hook(byte[] data, int siteVa, byte[] vanilla, int caveVa) {
        int off = vaToRaw(data, siteVa);
        if (matchesAt(data, off, vanilla)) return true;
        if (off >= 0 && off + 5 <= data.length && (data[off] & 0xFF) == 0xE9) {
            int target = siteVa + 5 + le32(data, off + 1);
            if (target == caveVa) return true;
            // 0x0051d2f2 is a 16 byte hook: only the leading jmp matters
            return false;
        }
        return false;
    }

    /**
     * True when a historic hook site still holds its vanilla bytes, or already holds the 5-byte jump an
     * older GMT wrote there (used to accept vanilla / GMT1..GMT8 images as in-place upgrade sources).
     */
    private static boolean legacySiteOk(byte[] data, int siteVa, byte[] vanilla, int caveVa) {
        if (matchesAt(data, vaToRaw(data, siteVa), vanilla)) return true;
        return jmpTarget(data, siteVa, vanilla.length) == caveVa;
    }

    /** Returns the 32-bit jmp/call target at siteVa, or -1 when the leading byte is not E9/E8. */
    private static int jmpTarget(byte[] data, int siteVa, int totalLen) {
        int off = vaToRaw(data, siteVa);
        if (off < 0 || off + 5 > data.length) return -1;
        int op = data[off] & 0xFF;
        if (op != 0xE9 && op != 0xE8) return -1;
        return siteVa + 5 + le32(data, off + 1);
    }

    /** True when the site still holds the vanilla call, or already calls our helper. */
    private static boolean alreadyCallHook(byte[] data, int siteVa, byte[] vanilla, int caveVa) {
        int off = vaToRaw(data, siteVa);
        if (matchesAt(data, off, vanilla)) return true;
        if (off >= 0 && off + 5 <= data.length && (data[off] & 0xFF) == 0xE8) {
            return siteVa + 5 + le32(data, off + 1) == caveVa;
        }
        return false;
    }

    private static int le32(byte[] data, int off) {
        return (data[off] & 0xFF) | ((data[off + 1] & 0xFF) << 8)
            | ((data[off + 2] & 0xFF) << 16) | ((data[off + 3] & 0xFF) << 24);
    }

    /** Sets IMAGE_FILE_LARGE_ADDRESS_AWARE in the in-memory PE header (idempotent). */
    private static void ensureLaaBit(byte[] data) {
        if (data.length < 0x40) throw new IllegalStateException("CA.exe 文件过短");
        int peOff = le32(data, 0x3C);
        if (peOff <= 0 || peOff + 24 >= data.length || data[peOff] != 'P' || data[peOff + 1] != 'E') {
            throw new IllegalStateException("不是有效的 PE 文件");
        }
        int chars = (data[peOff + 22] & 0xFF) | ((data[peOff + 23] & 0xFF) << 8);
        chars |= 0x0020;
        data[peOff + 22] = (byte) (chars & 0xFF);
        data[peOff + 23] = (byte) ((chars >>> 8) & 0xFF);
    }

    /**
     * P0-5 pre-write self check: PE header, .stock VirtualSize, LAA flag, GMT9 magic, the three restored
     * historic sites, and every single hook site / helper cave produced by this patch. Any mismatch aborts
     * before CA.exe is touched.
     */
    private static void verifyPatchedImage(byte[] data) {
        int peOff = le32(data, 0x3C);
        if (peOff <= 0 || peOff + 24 >= data.length || data[peOff] != 'P' || data[peOff + 1] != 'E') {
            throw new IllegalStateException("自检失败: PE 头无效");
        }
        int chars = (data[peOff + 22] & 0xFF) | ((data[peOff + 23] & 0xFF) << 8);
        if ((chars & 0x0020) == 0) throw new IllegalStateException("自检失败: LAA 标志未置位");
        int numSec = (data[peOff + 6] & 0xFF) | ((data[peOff + 7] & 0xFF) << 8);
        int optSize = (data[peOff + 20] & 0xFF) | ((data[peOff + 21] & 0xFF) << 8);
        int secTable = peOff + 24 + optSize;
        int stockVSize = -1;
        for (int i = 0; i < numSec; i++) {
            int off = secTable + i * 40;
            StringBuilder sb = new StringBuilder();
            for (int j = 0; j < 8 && data[off + j] != 0; j++) sb.append((char) (data[off + j] & 0xFF));
            if (".stock".equals(sb.toString())) stockVSize = le32(data, off + 8);
        }
        if (stockVSize < 0x0e00) throw new IllegalStateException("自检失败: .stock VirtualSize 未扩展: 0x" + Integer.toHexString(stockVSize));
        if (!matchesAt(data, vaToRaw(data, ADDR_GM_MAGIC), MAGIC_GMT9)) {
            throw new IllegalStateException("自检失败: GMT9 魔数缺失");
        }
        // GMT9: all three historic sites MUST be bit-for-bit vanilla again. Hooking 0x0045f8f8 blocked
        // bomb placement, 0x0045f66e was a render-only check and 0x0046d959 was OnSuperManEnd.
        if (!matchesAt(data, vaToRaw(data, SITE_CAN_DROP_BOMB), EXP_CAN_DROP_BOMB)) {
            throw new IllegalStateException("自检失败: 0x0045f8f8 (CanDropBomb) 未还原为原版 6 字节");
        }
        if (!matchesAt(data, vaToRaw(data, SITE_LEGACY_RENDER_F8), EXP_LEGACY_RENDER_F8)) {
            throw new IllegalStateException("自检失败: 0x0045f66e (CanBeTrapped, 仅渲染) 未还原为原版 5 字节");
        }
        if (!matchesAt(data, vaToRaw(data, SITE_LEGACY_SUPERMAN_END), EXP_LEGACY_SUPERMAN_END)) {
            throw new IllegalStateException("自检失败: 0x0046d959 (OnSuperManEnd) 未还原为原版 7 字节");
        }

        int[][] jmpSites = {
            {0x00532b49, 0x00b95480, 13},
            {0x00556b1d, 0x00b954c0, 7},
            {0x00553afc, 0x00b95580, 25},
            {SITE_CAN_BE_HIT_WAVE, 0x00b956b0, 6},
            {SITE_CAN_BE_HIT_HAZARD, 0x00b956e0, 9},
            {0x00469529, 0x00b95710, 6},
            {0x005863a6, ADDR_MON_COLLISION_HOOK, 6},
            {0x0054d1cc, ADDR_ON_MON_HIT_HOOK, 10},
            {0x0046dae4, ADDR_ON_DIE_HOOK, 7},
            {0x00b9d0f9, ADDR_INF_SUPPLY_HOOK, 8},
            {0x0051d2f2, ADDR_PREPARE_BTN_HOOK, 16},
            {SITE_INV_DIRTY, ADDR_INV_DIRTY_HOOK, 5},
            {SITE_PREPARE_UPD, ADDR_PREPARE_REFRESH_HOOK, 6},
        };
        for (int[] s : jmpSites) {
            int off = vaToRaw(data, s[0]);
            if ((data[off] & 0xFF) != 0xE9) {
                throw new IllegalStateException(String.format("自检失败: 0x%08x 首字节不是 jmp", s[0]));
            }
            int target = s[0] + 5 + le32(data, off + 1);
            if (target != s[1]) {
                throw new IllegalStateException(String.format("自检失败: 0x%08x 跳转目标 0x%08x != 0x%08x", s[0], target, s[1]));
            }
            for (int i = 5; i < s[2]; i++) {
                if ((data[off + i] & 0xFF) != 0x90) {
                    throw new IllegalStateException(String.format("自检失败: 0x%08x 尾部填充不是 nop", s[0]));
                }
            }
        }
        int[][] callSites = {
            {0x00519b1e, ADDR_SAFE_BASE_0_7},
            {0x00519c36, ADDR_SAFE_BASE_0_7},
            {0x00519ed6, ADDR_SAFE_BASE_0_7},
            {0x0051a18e, ADDR_SAFE_BASE_0_7},
            {0x006a7842, ADDR_VALID_EXT_BOMBER},
            {0x006a7be2, ADDR_VALID_EXT_BOMBER},
            {0x005ce3f3, ADDR_VALID_EXT_BOMBER},
            {0x005ceaa6, ADDR_VALID_EXT_BOMBER},
        };
        for (int[] s : callSites) {
            int off = vaToRaw(data, s[0]);
            if ((data[off] & 0xFF) != 0xE8) {
                throw new IllegalStateException(String.format("自检失败: 0x%08x 首字节不是 call", s[0]));
            }
            int target = s[0] + 5 + le32(data, off + 1);
            if (target != s[1]) {
                throw new IllegalStateException(String.format("自检失败: 0x%08x call 目标 0x%08x != 0x%08x", s[0], target, s[1]));
            }
        }
        int[] caves = {
            ADDR_INV_DIRTY_HOOK, ADDR_GMTM_TIMER_CAVE, ADDR_PREPARE_REFRESH_HOOK,
            ADDR_LIVE_STAT_HOOK, ADDR_PREPARE_BTN_HOOK, ADDR_SAFE_BASE_0_7, ADDR_VALID_EXT_BOMBER,
            0x00b95480, 0x00b954c0, 0x00b95580, 0x00b956b0, 0x00b956e0, 0x00b95710,
            ADDR_MON_COLLISION_HOOK, ADDR_ON_MON_HIT_HOOK, ADDR_ON_DIE_HOOK, ADDR_INF_SUPPLY_HOOK,
        };
        for (int va : caves) {
            if (data[vaToRaw(data, va)] == 0) {
                throw new IllegalStateException(String.format("自检失败: 代码洞 0x%08x 为空", va));
            }
        }
    }

    private static boolean matchesAt(byte[] data, int off, byte[] expected) {
        if (off < 0 || off + expected.length > data.length) return false;
        for (int i = 0; i < expected.length; i++) {
            if (data[off + i] != expected[i]) return false;
        }
        return true;
    }

    private static void writeAt(byte[] data, int off, byte[] src) {
        System.arraycopy(src, 0, data, off, src.length);
    }

    private static void ensureBackup(Path caPath) throws IOException {
        Path bak = caPath.getParent().getParent().resolve("CA.exe.bak");
        if (!Files.exists(bak)) {
            Files.copy(caPath, bak);
        }
    }

    private static void writeFileBytes(Path path, byte[] data) throws IOException {
        try (OutputStream out = Files.newOutputStream(path)) {
            out.write(data);
        }
    }

    private static void writeFileBytesAtomic(Path path, byte[] data) throws IOException {
        writeFileBytesAtomic(path, data, false);
    }

    /**
     * P0-5: never write CA.exe in place. Write CA.exe.tmp next to it, read it back, optionally re-run the
     * full GMT9 self check on the bytes that actually landed on disk, then swap atomically (with a plain
     * REPLACE_EXISTING fallback when the file system rejects ATOMIC_MOVE).
     */
    private static void writeFileBytesAtomic(Path path, byte[] data, boolean verifyGmt8) throws IOException {
        Path tmp = path.resolveSibling(path.getFileName().toString() + ".tmp");
        try {
            writeFileBytes(tmp, data);
            byte[] written = Files.readAllBytes(tmp);
            if (written.length != data.length) {
                throw new IOException("临时文件长度不一致: " + written.length + " != " + data.length);
            }
            if (verifyGmt8) verifyPatchedImage(written);
            try {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException notAtomic) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {}
        }
    }

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static final class Asm {
        private final int baseVa;
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

        Asm(int baseVa) { this.baseVa = baseVa; }
        int pos() { return buf.size(); }

        Asm b(int... bytes) {
            for (int v : bytes) buf.write(v & 0xFF);
            return this;
        }

        Asm u32(int v) {
            buf.write(v & 0xFF);
            buf.write((v >>> 8) & 0xFF);
            buf.write((v >>> 16) & 0xFF);
            buf.write((v >>> 24) & 0xFF);
            return this;
        }

        Asm jmp32(int targetVa) { int nextVa = baseVa + pos() + 5; return b(0xe9).u32(targetVa - nextVa); }
        Asm call32(int targetVa) { int nextVa = baseVa + pos() + 5; return b(0xe8).u32(targetVa - nextVa); }
        Asm jl32(int targetOff) { int nextOff = pos() + 6; return b(0x0f, 0x8c).u32(targetOff - nextOff); }

        int jePlaceholder() { b(0x74, 0x00); return pos() - 1; }
        int jnePlaceholder() { b(0x75, 0x00); return pos() - 1; }
        int jaePlaceholder() { b(0x73, 0x00); return pos() - 1; }
        int jncPlaceholder() { b(0x73, 0x00); return pos() - 1; }
        int jcPlaceholder() { b(0x72, 0x00); return pos() - 1; }
        int jlePlaceholder() { b(0x7e, 0x00); return pos() - 1; }
        int jsPlaceholder() { b(0x78, 0x00); return pos() - 1; }

        int jmp32Placeholder() { b(0xe9); int off = pos(); u32(0); return off; }
        int je32Placeholder() { b(0x0f, 0x84); int off = pos(); u32(0); return off; }
        int jne32Placeholder() { b(0x0f, 0x85); int off = pos(); u32(0); return off; }
        int jnc32Placeholder() { b(0x0f, 0x83); int off = pos(); u32(0); return off; }
        int jae32Placeholder() { b(0x0f, 0x83); int off = pos(); u32(0); return off; }
        int jb32Placeholder()  { b(0x0f, 0x82); int off = pos(); u32(0); return off; }

        void patchRel8(int immOffset, int targetOff) {
            int rel = targetOff - (immOffset + 1);
            if (rel < -128 || rel > 127) throw new IllegalStateException("rel8 out of range: " + rel);
            byte[] cur = buf.toByteArray();
            cur[immOffset] = (byte) rel;
            buf.reset();
            buf.write(cur, 0, cur.length);
        }

        void patchRel32(int immOffset, int targetOff) {
            int rel = targetOff - (immOffset + 4);
            byte[] cur = buf.toByteArray();
            cur[immOffset]     = (byte) (rel & 0xFF);
            cur[immOffset + 1] = (byte) ((rel >>> 8) & 0xFF);
            cur[immOffset + 2] = (byte) ((rel >>> 16) & 0xFF);
            cur[immOffset + 3] = (byte) ((rel >>> 24) & 0xFF);
            buf.reset();
            buf.write(cur, 0, cur.length);
        }

        byte[] padTo(int size) {
            if (pos() > size) throw new IllegalStateException("Slot overflow: " + pos() + " > " + size);
            return Arrays.copyOf(buf.toByteArray(), size);
        }

        byte[] toBytes() { return buf.toByteArray(); }
    }
}
