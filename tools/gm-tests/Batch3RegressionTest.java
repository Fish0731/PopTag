import bnbemu.gm.ClientPatcher;
import bnbemu.gm.GmBootstrap;
import bnbemu.gm.GmService;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Batch 3 isolated regression test (P0-5 / P1-5 / P1-6 / P1-7).
 *
 * Never touches the real client: every CA.exe experiment runs on a %TEMP% copy of CA.exe.bak, and the
 * account store is redirected with -Dbnbemu.accountsDir=<temp>.
 *   java -Dbnbemu.accountsDir="%TEMP%\poptag-batch3-test" -cp "<build>\classes;<game>\server\classes;<libs>" Batch3RegressionTest
 */
public final class Batch3RegressionTest {

    private static int passed = 0;
    private static final List<String> FAILURES = new ArrayList<>();

    public static void main(String[] args) {
        String accountsDir = System.getProperty("bnbemu.accountsDir", "");
        System.out.println("[TEST] accountsDir = " + accountsDir);
        if (accountsDir.isBlank() || !accountsDir.toLowerCase(Locale.ROOT).contains("temp")) {
            System.out.println("[TEST] REFUSING: -Dbnbemu.accountsDir must point at a temp dir");
            System.exit(2);
        }

        run("P1-6 matchGeneration 单调递增且旧代次立即失效", Batch3RegressionTest::testMatchGeneration);
        run("P1-6 房间线程超时不重复执行 (cancelled)", Batch3RegressionTest::testRoomExecutorCancel);
        run("P1-5 清箱统一使用原生 owner 9 隔离池 + 并发限流", Batch3RegressionTest::testClearBoxOwner);
        run("P1-7 GMTM 剩余毫秒协议", Batch3RegressionTest::testGmtmRemainingMs);
        run("P0-5 CA.exe 原子写 + 并发锁 + GMT9 自检", Batch3RegressionTest::testAtomicPatchAndLock);

        System.out.println();
        System.out.println("[TEST] PASSED=" + passed + " FAILED=" + FAILURES.size());
        for (String f : FAILURES) System.out.println("[TEST] FAIL: " + f);
        System.exit(FAILURES.isEmpty() ? 0 : 1);
    }

    private interface Check { void run() throws Exception; }

    private static void run(String name, Check c) {
        try {
            c.run();
            passed++;
            System.out.println("[PASS] " + name);
        } catch (Throwable t) {
            FAILURES.add(name + " -> " + t);
            System.out.println("[FAIL] " + name + " -> " + t);
            t.printStackTrace(System.out);
        }
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static int staticInt(Class<?> cls, String name) throws Exception {
        Field f = cls.getDeclaredField(name);
        f.setAccessible(true);
        return f.getInt(null);
    }

    private static void expectThrow(String needle, Check c) throws Exception {
        try {
            c.run();
        } catch (Throwable t) {
            String msg = String.valueOf(t.getMessage());
            check(msg.contains(needle), "expected message containing [" + needle + "] but got: " + msg);
            return;
        }
        throw new AssertionError("expected an exception containing [" + needle + "]");
    }

    // ---------------------------------------------------------------- P1-6

    private static void testMatchGeneration() throws Exception {
        long before = GmService.currentMatchGeneration();
        check(GmService.isMatchGenerationCurrent(before), "current generation must be live");
        long g1 = GmService.bumpMatchGeneration("test-1");
        check(g1 > before, "generation must increase monotonically");
        check(!GmService.isMatchGenerationCurrent(before), "older generation must be stale");
        check(GmService.isMatchGenerationCurrent(g1), "new generation must be live");
        long g2 = GmService.bumpMatchGeneration("test-2");
        check(g2 == g1 + 1, "generation must bump by exactly 1: " + g1 + " -> " + g2);
        check(!GmService.isMatchGenerationCurrent(g1), "previous generation must go stale");
        check(GmService.isMatchGenerationCurrent(-1L), "unknown generation (-1) must never be filtered");
        System.out.println("        generation " + before + " -> " + g1 + " -> " + g2);
    }

    private static void testRoomExecutorCancel() throws Exception {
        // No room executor running here -> runOnRoomExecutorPublic runs inline and must not set cancelled.
        final AtomicInteger ran = new AtomicInteger();
        GmService.runOnRoomExecutorPublic(ran::incrementAndGet);
        check(ran.get() == 1, "inline room task must run exactly once");

        // A task that keeps failing must surface its error instead of silently succeeding.
        expectThrow("boom", () -> GmService.runOnRoomExecutorPublic(() -> {
            throw new IllegalStateException("boom");
        }));
    }

    // ---------------------------------------------------------------- P1-5

    private static void testClearBoxOwner() throws Exception {
        check(staticInt(GmService.class, "BOMB_OWNER_NOT_BOMBER") == 9,
            "clear-box must use the engine's native CBombOwnerNotBomber owner slot 9");
        check(staticInt(GmService.class, "BOMB_OWNER_NOT_BOMBER_SLOTS") == 114,
            "CBombOwnerNotBomber owns 0x72 = 114 independent bomb entity slots");

        // Without a running match the call must be rejected and the in-flight gate must be released again,
        // otherwise a single failed click would lock clear-box forever.
        for (int i = 0; i < 3; i++) {
            expectThrow("对局", GmService::clearMapBoxes);
        }
        Field gate = GmService.class.getDeclaredField("CLEAR_BOX_IN_FLIGHT");
        gate.setAccessible(true);
        Object inFlight = gate.get(null);
        java.lang.reflect.Method get = inFlight.getClass().getMethod("get");
        check(!Boolean.TRUE.equals(get.invoke(inFlight)), "clear-box gate must be released after a failure");
        System.out.println("        ownerSlot=9 / 114 slots / gate released after rejection");
    }

    // ---------------------------------------------------------------- P1-7

    private static void testGmtmRemainingMs() throws Exception {
        check(GmService.computeGmtmRemainingMs(false, 180) == 180_000, "180s limit must become 180000 ms");
        check(GmService.computeGmtmRemainingMs(false, 30) == 30_000, "30s limit must become 30000 ms");
        check(GmService.computeGmtmRemainingMs(true, 180) == 0, "unlimited must send 0 (HUD counts up)");
        check(GmService.computeGmtmRemainingMs(false, 0) == 0, "zero limit must stay 0");
        check(GmService.computeGmtmRemainingMs(false, -5) == 0, "negative limits must clamp to 0");

        GmBootstrap.GmTimerSyncPkt pkt = new GmBootstrap.GmTimerSyncPkt(2, 180_000);
        Field mode = pkt.getClass().getDeclaredField("mode");
        Field ms = pkt.getClass().getDeclaredField("remainingMs");
        mode.setAccessible(true);
        ms.setAccessible(true);
        check(mode.getInt(pkt) == 2, "GMTM mode must be forwarded");
        check(ms.getInt(pkt) == 180_000, "GMTM payload must carry remaining milliseconds");
        System.out.println("        GMTM(mode=2, remainingMs=180000)");
    }

    // ---------------------------------------------------------------- P0-5

    private static void testAtomicPatchAndLock() throws Exception {
        Path bak = Path.of(System.getProperty("poptag.caBak", "CA.exe.bak"));
        check(Files.exists(bak), "CA.exe.bak missing: " + bak);
        Path work = Path.of(System.getProperty("java.io.tmpdir"), "poptag-batch3-patch");
        Files.createDirectories(work);
        Path target = work.resolve("CA_batch3.exe");
        Files.copy(bak, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);

        final int threads = 4;
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicInteger ok = new AtomicInteger();
        final List<Throwable> errors = java.util.Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < threads; i++) {
            Thread t = new Thread(() -> {
                try {
                    start.await();
                    Map<String, Object> res = ClientPatcher.applyAllPatches(target);
                    if ("GMT9".equals(res.get("version"))) ok.incrementAndGet();
                    else errors.add(new AssertionError("unexpected version " + res.get("version")));
                } catch (Throwable e) {
                    errors.add(e);
                } finally {
                    done.countDown();
                }
            }, "patch-" + i);
            t.setDaemon(true);
            t.start();
        }
        start.countDown();
        check(done.await(120, TimeUnit.SECONDS), "concurrent patching did not finish");
        check(errors.isEmpty(), "concurrent patching failed: " + errors);
        check(ok.get() == threads, "every concurrent applyAllPatches must succeed, got " + ok.get());

        Map<String, Object> st = ClientPatcher.checkTimerPatch(target);
        check("GMT9".equals(st.get("version")), "patched image must be GMT9: " + st.get("version"));
        check(Boolean.TRUE.equals(st.get("gmt9Enabled")), "gmt9Enabled must be true");
        check(Boolean.TRUE.equals(st.get("gmt8Enabled")), "gmt8Enabled must stay true on GMT9 (god mode kept)");
        check(Boolean.TRUE.equals(st.get("gmt7Enabled")), "gmt7Enabled must stay true on GMT9 (avatar refresh kept)");
        check(Boolean.TRUE.equals(st.get("invRefreshEnabled")), "invRefreshEnabled must be true");
        check(Boolean.TRUE.equals(st.get("compatible")), "patched image must report compatible");
        check(Boolean.TRUE.equals(ClientPatcher.checkLaa(target).get("enabled")), "LAA must be enabled");

        // GMT9: the three historic god-mode sites must be untouched vanilla again - 0x0045f8f8 blocked
        // bomb placement, 0x0045f66e was only reached from CGameMap::Render and 0x0046d959 was
        // OnSuperManEnd. True God Mode now gates 0x0046040d (CanBeHitByWave) and 0x0045d11c (CanBeHitHazard).
        byte[] patched = Files.readAllBytes(target);
        byte[] dropBomb = rawAt(patched, 0x0045f8f8, 6);
        check(java.util.Arrays.equals(dropBomb, new byte[]{0x56, (byte) 0x8b, (byte) 0xf1, (byte) 0x8d, 0x4e, 0x08}),
            "0x0045f8f8 (CanDropBomb) must stay vanilla, got " + hex(dropBomb));
        byte[] trapped = rawAt(patched, 0x0045f66e, 5);
        check(java.util.Arrays.equals(trapped, new byte[]{0x56, (byte) 0x8b, (byte) 0xf1, (byte) 0x8b, 0x06}),
            "0x0045f66e (CanBeTrapped, render-only) must be vanilla again, got " + hex(trapped));
        byte[] superEnd = rawAt(patched, 0x0046d959, 7);
        check(java.util.Arrays.equals(superEnd, new byte[]{0x6a, 0x20, (byte) 0xb8, (byte) 0xab, 0x06,
                (byte) 0x80, 0x00}),
            "0x0046d959 (OnSuperManEnd) must be vanilla again, got " + hex(superEnd));

        checkJmpTarget(patched, 0x0046040d, 6, 0x00b956b0, "CanBeHitByWave");
        checkJmpTarget(patched, 0x0045d11c, 9, 0x00b956e0, "CanBeHitHazard");
        System.out.println("        CanDropBomb@0x45f8f8 / CanBeTrapped@0x45f66e / OnSuperManEnd@0x46d959 vanilla, "
            + "CanBeHitByWave@0x46040d -> 0xb956b0, CanBeHitHazard@0x45d11c -> 0xb956e0");

        // atomic swap leaves no CA_batch3.exe.tmp behind
        try (var stream = Files.list(work)) {
            boolean leftover = stream.anyMatch(p -> p.getFileName().toString().endsWith(".tmp"));
            check(!leftover, "atomic write left a .tmp file behind");
        }

        // idempotent: patching an already GMT9 image must not rewrite/break it
        byte[] before = Files.readAllBytes(target);
        ClientPatcher.applyTimerPatch(target);
        byte[] after = Files.readAllBytes(target);
        check(java.util.Arrays.equals(before, after), "re-patching a GMT9 image must be a no-op");
        System.out.println("        " + threads + " concurrent applyAllPatches -> GMT9, no .tmp, idempotent");
    }

    /** Asserts {@code va} holds a 5-byte E9 jump to {@code targetVa} followed by nop fill up to {@code len}. */
    private static void checkJmpTarget(byte[] data, int va, int len, int targetVa, String label) {
        byte[] site = rawAt(data, va, len);
        check((site[0] & 0xFF) == 0xE9,
            label + "@0x" + Integer.toHexString(va) + " must start with a jmp, got " + hex(site));
        int target = va + 5 + ((site[1] & 0xFF) | ((site[2] & 0xFF) << 8)
            | ((site[3] & 0xFF) << 16) | ((site[4] & 0xFF) << 24));
        check(target == targetVa, label + " hook target must be 0x" + Integer.toHexString(targetVa)
            + ", got 0x" + Integer.toHexString(target));
        for (int i = 5; i < len; i++) {
            check((site[i] & 0xFF) == 0x90,
                label + "@0x" + Integer.toHexString(va) + " nop padding broken at +" + i);
        }
    }

    /** Maps a VA through the PE section table and returns {@code n} raw bytes (x86 image base 0x00400000). */
    private static byte[] rawAt(byte[] data, int va, int n) {
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int peOff = bb.getInt(0x3C);
        int numSec = bb.getShort(peOff + 6) & 0xFFFF;
        int optSize = bb.getShort(peOff + 20) & 0xFFFF;
        int secTable = peOff + 24 + optSize;
        int rva = va - 0x00400000;
        for (int i = 0; i < numSec; i++) {
            int off = secTable + i * 40;
            int secVa = bb.getInt(off + 12);
            int secRSize = bb.getInt(off + 16);
            int secRaw = bb.getInt(off + 20);
            if (rva >= secVa && rva < secVa + secRSize) {
                int raw = secRaw + (rva - secVa);
                return java.util.Arrays.copyOfRange(data, raw, raw + n);
            }
        }
        throw new IllegalStateException("VA 0x" + Integer.toHexString(va) + " not mapped");
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte v : b) sb.append(String.format("%02x ", v));
        return sb.toString().trim();
    }
}
