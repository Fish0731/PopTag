package bnbemu.gm;

import bnbemu.data.FxdynMapInfo;
import bnbemu.data.FxdynRecord;
import bnbemu.data.LocalChineseNames;
import bnbemu.packet.ShopCatalog;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.Deflater;

/**
 * Runtime registry for ported CN 057 classic maps (/data/cn_classic_maps.tsv).
 *
 * FxdynMapInfo enforces check(expansion.size == 109) and latin1 on local-map-expansion.json,
 * so we keep local-map-expansion.json untouched at its original 109 entries and atomically
 * append all verified CN 057 classic PvP maps into FxdynMapInfo's Lazy delegates +
 * LocalChineseNames.officialMapNames right at server startup.
 */
public final class ClassicMapRegistry {
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static volatile int installedCount = 0;
    /** Cached client/fx.idx mapName(lowercase) -> CMapResourceList index (parsed once). */
    private static volatile Map<String, Integer> FX_MAP_INDEX = null;

    private ClassicMapRegistry() {}

    public static int getInstalledCount() {
        return installedCount;
    }

    public static void installClassicMaps() {
        if (!INSTALLED.compareAndSet(false, true)) return;
        try {
            List<FxdynRecord> extras = loadClassicMapsTsv();
            if (extras.isEmpty()) {
                return;
            }

            // 1. Force clean lazy initialization of vanilla FxdynMapInfo & LocalChineseNames first
            List<FxdynRecord> baseGame = FxdynMapInfo.INSTANCE.getGameRecords();
            List<FxdynRecord> baseLocalized = FxdynMapInfo.INSTANCE.getLocalizedRecords();
            FxdynMapInfo.INSTANCE.getLocalizedPlain();
            FxdynMapInfo.INSTANCE.getMapHash();
            FxdynMapInfo.INSTANCE.getPacketBlob();

            // 2. Deduplicate by id & lowercase name
            Set<Integer> usedIds = new HashSet<>();
            Set<String> usedNames = new HashSet<>();
            for (FxdynRecord r : baseGame) {
                usedIds.add(r.getId());
                usedNames.add(r.getName().toLowerCase(Locale.ROOT));
            }

            List<FxdynRecord> extraValid = new ArrayList<>();
            Map<String, String> extraNameMap = new LinkedHashMap<>();
            for (FxdynRecord r : extras) {
                String lower = r.getName().toLowerCase(Locale.ROOT);
                if (usedIds.contains(r.getId()) || usedNames.contains(lower)) continue;
                usedIds.add(r.getId());
                usedNames.add(lower);
                extraValid.add(r);
                extraNameMap.put(r.getName(), r.getDisplay());
            }
            int added = extraValid.size();

            // 2b. Fix inverted theme headers (MonSealRandom/MonTurtleRandom/MonRobotRandom/TombRandom/MonUnlimitedRandom
            //     originally appeared AFTER their children in local-map-expansion.json, causing CA.exe's sequential map tree
            //     to attach them under the previous folder!) AND insert the 277 classic PvP maps directly under their own
            //     theme headers instead of dumping them at the end of the table.
            //     Apply the EXACT same ordering to BOTH gameRecords and localizedRecords so mapId indices stay 100% synced!
            // 2c. CRITICAL (CA.exe 0x0051f485 -> 0x00566c64 & 0x00567467 CMapResourceList::Load):
            //     FxdynRecord.sortOrder IS the 0-based index of Map/<name> inside client/fx.idx!
            //     When Step 7 adds 349 classic maps into fx.idx (274 -> 623 Map/* entries), EVERY map's fx.idx index shifts.
            //     Recompute sortOrder from the actual live client/fx.idx for ALL records so _strnicmp(serverName, entries[sortOrder])
            //     matches 100% on both original 2010 maps AND classic 057 maps!
            Map<String, Integer> fxMapIdx = loadFxIdxMapResourceIndices();
            List<FxdynRecord> mergedGame = remapSortOrders(buildOrderedRecords(baseGame, extraValid), fxMapIdx);
            List<FxdynRecord> mergedLocalized = remapSortOrders(buildOrderedRecords(baseLocalized, extraValid), fxMapIdx);

            // 3. Register Chinese map titles into LocalChineseNames.officialMapNames$delegate
            if (!extraNameMap.isEmpty()) {
                registerOfficialMapNames(extraNameMap);
            }

            // 4. Rebuild localizedPlain, compressed SSD block, mapHash, and packetBlob
            //    CRITICAL (CA.exe 0x0078bb71 -> 0x0074ee50 & 0x00532011):
            //    mapHash MUST be adler32Zero(compBlock, 5, payloadLen) over the COMPRESSED SSD payload!
            List<FxdynRecord> roGame = Collections.unmodifiableList(mergedGame);
            List<FxdynRecord> roLocalized = Collections.unmodifiableList(mergedLocalized);
            byte[] newLocalizedPlain = FxdynMapInfo.INSTANCE.serializePlain(roLocalized);
            byte[] compBlock = buildCompressedSsdBlock(newLocalizedPlain);
            int newHash = ShopCatalog.INSTANCE.adler32Zero(compBlock, 5, compBlock.length - 5);

            // 5. Update FxdynMapInfo Lazy delegates (zlib-compress SSD block so DynamicMapInfo stays ~9 KB!)
            //    P1-4: records$delegate MUST be replaced too! CreatePracticeSessionReq reads getRecords()
            //    directly and would otherwise still see the stale 109-entry vanilla table with old sortOrder.
            setLazyDelegateValue(FxdynMapInfo.class, "records$delegate", roGame);
            setLazyDelegateValue(FxdynMapInfo.class, "plain$delegate", FxdynMapInfo.INSTANCE.serializePlain(roGame));
            setLazyDelegateValue(FxdynMapInfo.class, "gameRecords$delegate", roGame);
            setLazyDelegateValue(FxdynMapInfo.class, "localizedRecords$delegate", roLocalized);
            setLazyDelegateValue(FxdynMapInfo.class, "localizedPlain$delegate", newLocalizedPlain);
            setLazyDelegateValue(FxdynMapInfo.class, "mapHash$delegate", Integer.valueOf(newHash));

            byte[] encodedBlock = FxdynMapInfo.INSTANCE.encodeBuffer(compBlock);
            byte[] newBlob = new byte[4 + encodedBlock.length];
            int obfLen = encodedBlock.length ^ -1765125227;
            newBlob[0] = (byte) ((obfLen >>> 24) & 0xFF);
            newBlob[1] = (byte) ((obfLen >>> 16) & 0xFF);
            newBlob[2] = (byte) ((obfLen >>> 8) & 0xFF);
            newBlob[3] = (byte) (obfLen & 0xFF);
            System.arraycopy(encodedBlock, 0, newBlob, 4, encodedBlock.length);
            setLazyDelegateValue(FxdynMapInfo.class, "packetBlob$delegate", newBlob);

            installedCount = added;
            System.out.println("[ClassicMaps] 已热加载 " + added + " 张经典国服 057 地图"
                    + " (总计 " + roLocalized.size() + " 条地图记录, blob=" + newBlob.length
                    + "B, hash=0x" + Integer.toHexString(newHash) + ")");
        } catch (Throwable t) {
            System.err.println("[ClassicMaps] 加载经典地图表失败: " + t);
            t.printStackTrace(System.err);
        }
    }

    /**
     * Reorders flag==0 records cleanly for CA.exe's sequential folder tree:
     * 1) Moves inverted folder headers (subtype 1 or 6 whose children precede them, e.g. MonSealRandom,
     *    MonTurtleRandom, MonRobotRandom, TombRandom, MonUnlimitedRandom) right BEFORE their first child.
     *    NOTE: Leaves indices [0..65] (HotRandom, Wriggle, MonPen, Monster) completely untouched!
     * 2) Inserts classic PvP extra maps directly after the last existing map in their matching theme folder
     *    (located by that theme's own subtype==1 folder header, avoiding HotRandom[0..6]).
     */
    private static List<FxdynRecord> buildOrderedRecords(List<FxdynRecord> base, List<FxdynRecord> extras) {
        List<FxdynRecord> list = new ArrayList<>(base);

        // Pass 1: Move inverted headers before their group's first child (only for records after index 65
        // so HotRandom/Wriggle/MonPen[13]/Monster[44] indices never shift!).
        List<String> invertedHeaders = List.of(
            "MonSealRandom",
            "MonTurtleRandom",
            "MonRobotRandom",
            "TombRandom",
            "MonUnlimitedRandom"
        );
        for (String headerName : invertedHeaders) {
            int hdrIdx = -1;
            for (int i = 0; i < list.size(); i++) {
                FxdynRecord r = list.get(i);
                if (r.getFlag() == 0 && headerName.equalsIgnoreCase(r.getName())) {
                    hdrIdx = i;
                    break;
                }
            }
            if (hdrIdx < 0) continue;
            FxdynRecord hdr = list.get(hdrIdx);
            int tid = hdr.getThemeId();
            int firstChildIdx = -1;
            for (int i = 66; i < hdrIdx; i++) {
                FxdynRecord r = list.get(i);
                if (r.getFlag() == 0 && r.getThemeId() == tid) {
                    firstChildIdx = i;
                    break;
                }
            }
            if (firstChildIdx >= 0 && firstChildIdx < hdrIdx) {
                list.remove(hdrIdx);
                list.add(firstChildIdx, hdr);
            }
        }

        // Pass 2: Group classic PvP extras by themeId and insert after each theme's own folder block
        if (extras.isEmpty()) {
            return list;
        }
        Map<Integer, List<FxdynRecord>> byTheme = new LinkedHashMap<>();
        for (FxdynRecord r : extras) {
            byTheme.computeIfAbsent(r.getThemeId(), k -> new ArrayList<>()).add(r);
        }
        List<FxdynRecord> unplaced = new ArrayList<>();
        for (Map.Entry<Integer, List<FxdynRecord>> entry : byTheme.entrySet()) {
            int tid = entry.getKey();
            List<FxdynRecord> groupExtras = entry.getValue();
            // Find the theme's own subtype==1 folder header (skip HotRandom at index 0)
            int hdrIdx = -1;
            for (int i = 1; i < list.size(); i++) {
                FxdynRecord r = list.get(i);
                if (r.getFlag() == 0 && r.getSubtype() == 1 && r.getThemeId() == tid) {
                    hdrIdx = i;
                    break;
                }
            }
            if (hdrIdx < 0) {
                unplaced.addAll(groupExtras);
                continue;
            }
            // Advance past all existing children immediately following this folder header
            int insertPos = hdrIdx + 1;
            while (insertPos < list.size()) {
                FxdynRecord cur = list.get(insertPos);
                if (cur.getFlag() == 0 && cur.getSubtype() == 0 && cur.getThemeId() == tid) {
                    insertPos++;
                } else {
                    break;
                }
            }
            list.addAll(insertPos, groupExtras);
        }
        if (!unplaced.isEmpty()) {
            list.addAll(unplaced);
        }
        return list;
    }

    /**
     * Parses client/fx.idx in exact archive order (matching CA.exe 0x00567467 CMapResourceList::Load)
     * and returns mapName(lowercase) -> 0-based CMapResourceList index for every "Map/*" entry.
     */
    private static Map<String, Integer> loadFxIdxMapResourceIndices() {
        Map<String, Integer> cached = FX_MAP_INDEX;
        if (cached != null && !cached.isEmpty()) return cached;
        Map<String, Integer> map = new HashMap<>();
        Path[] candidates = new Path[] {
            Paths.get("..", "client", "fx.idx"),
            Paths.get("client", "fx.idx")
        };
        Path idxPath = null;
        for (Path p : candidates) {
            if (Files.isRegularFile(p)) {
                idxPath = p.toAbsolutePath().normalize();
                break;
            }
        }
        if (idxPath == null) {
            System.err.println("[ClassicMaps] 警告: 未找到 client/fx.idx，跳过地图资源索引重映射");
            return map;
        }
        try {
            byte[] b = Files.readAllBytes(idxPath);
            if (b.length < 16) return map;
            int f1 = le32(b, 4);
            int count1 = le32(b, 8);
            int f3 = le32(b, 12);
            int trueCount = count1 ^ f1;
            int nlen = trueCount ^ f3;
            int pos = 16;
            byte[] prev = new byte[] {
                (byte) (nlen & 0xFF),
                (byte) ((nlen >>> 8) & 0xFF),
                (byte) ((nlen >>> 16) & 0xFF),
                (byte) ((nlen >>> 24) & 0xFF)
            };
            int mapIdx = 0;
            for (int i = 0; i < trueCount; i++) {
                if (nlen <= 0 || nlen > 512 || pos + nlen + 16 > b.length) break;
                byte[] pl = new byte[nlen];
                for (int j = 0; j < nlen; j++) {
                    pl[j] = (byte) (b[pos + j] ^ (j < 4 ? prev[j] : pl[j - 4]));
                }
                pos += nlen;
                String entryName = new String(pl, StandardCharsets.ISO_8859_1);
                if (entryName.regionMatches(true, 0, "Map/", 0, 4)) {
                    String mapName = entryName.substring(4).toLowerCase(Locale.ROOT);
                    map.putIfAbsent(mapName, mapIdx);
                    mapIdx++;
                }
                if (nlen >= 4) {
                    System.arraycopy(pl, nlen - 4, prev, 0, 4);
                } else {
                    byte[] nextPrev = new byte[4];
                    System.arraycopy(prev, nlen, nextPrev, 0, 4 - nlen);
                    System.arraycopy(pl, 0, nextPrev, 4 - nlen, nlen);
                    prev = nextPrev;
                }
                // Skip 4 uint32 fields (off, size, flags, crc), maintaining XOR-CBC prev
                for (int f = 0; f < 4; f++) {
                    byte[] dec = new byte[4];
                    for (int j = 0; j < 4; j++) dec[j] = (byte) (b[pos + j] ^ prev[j]);
                    pos += 4;
                    prev = dec;
                }
                if (i + 1 < trueCount) {
                    if (pos + 4 > b.length) break;
                    byte[] dec = new byte[4];
                    for (int j = 0; j < 4; j++) dec[j] = (byte) (b[pos + j] ^ prev[j]);
                    pos += 4;
                    nlen = le32(dec, 0);
                    prev = dec;
                }
            }
            System.out.println("[ClassicMaps] 已从 " + idxPath.getFileName() + " 解析 " + mapIdx + " 张地图资源索引");
        } catch (Throwable t) {
            System.err.println("[ClassicMaps] 解析 client/fx.idx 失败: " + t);
        }
        FX_MAP_INDEX = Collections.unmodifiableMap(map);
        return map;
    }

    /**
     * P1-4: true when the given map name really exists inside client/fx.idx and, when sortOrder is
     * provided, its archive index matches. Used to gate mid-match forced map switches before any
     * packet is sent to CA.exe (a bogus name/index makes CMapResourceList::Load fail in-match).
     * Returns true when fx.idx could not be parsed at all, so a missing client file never blocks play.
     */
    public static boolean isValidClientMap(String mapName, int sortOrder) {
        if (mapName == null || mapName.isBlank()) return false;
        Map<String, Integer> idx = loadFxIdxMapResourceIndices();
        if (idx.isEmpty()) return true;
        Integer real = idx.get(mapName.trim().toLowerCase(Locale.ROOT));
        if (real == null) return false;
        return sortOrder < 0 || real == sortOrder;
    }

    /** P1-4: virtual random/folder entries (e.g. MonPenRandom) can never be forced mid-match. */
    public static boolean isVirtualRandomMap(String mapName) {
        if (mapName == null) return false;
        return mapName.trim().toLowerCase(Locale.ROOT).contains("random");
    }

    private static List<FxdynRecord> remapSortOrders(List<FxdynRecord> records, Map<String, Integer> fxMapIdx) {
        if (fxMapIdx == null || fxMapIdx.isEmpty()) {
            return records;
        }
        List<FxdynRecord> out = new ArrayList<>(records.size());
        for (FxdynRecord r : records) {
            String lower = r.getName().toLowerCase(Locale.ROOT);
            Integer newIdx = fxMapIdx.get(lower);
            if (newIdx == null && "monunlimitedrandom".equals(lower)) {
                newIdx = fxMapIdx.get("monunlimited01");
            }
            if (newIdx != null && newIdx != r.getSortOrder()) {
                out.add(new FxdynRecord(
                    r.getId(),
                    r.getFlag(),
                    r.getName(),
                    r.getDisplay(),
                    r.getSubtype(),
                    r.getThemeId(),
                    r.getGroup(),
                    r.getStage(),
                    r.getTail0(),
                    r.getTail1(),
                    r.getTailRgb(),
                    r.getTailFlags(),
                    newIdx,
                    r.getTailType(),
                    r.getTailReserved()
                ));
            } else {
                out.add(r);
            }
        }
        return out;
    }

    private static int le32(byte[] b, int off) {
        return (b[off] & 0xFF)
            | ((b[off + 1] & 0xFF) << 8)
            | ((b[off + 2] & 0xFF) << 16)
            | ((b[off + 3] & 0xFF) << 24);
    }

    private static List<FxdynRecord> loadClassicMapsTsv() throws Exception {
        InputStream in = ClassicMapRegistry.class.getResourceAsStream("/data/cn_classic_maps.tsv");
        if (in == null) {
            return Collections.emptyList();
        }
        List<FxdynRecord> list = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split("\t", -1);
                if (parts.length < 8) continue;
                int id = Integer.parseInt(parts[0].trim());
                String name = parts[1].trim();
                String display = parts[2].trim();
                int themeId = Integer.parseInt(parts[3].trim());
                String group = parts[4].trim();
                String stage = parts[5].trim();
                int sortOrder = Integer.parseInt(parts[6].trim());
                int tailType = Integer.parseInt(parts[7].trim());
                list.add(new FxdynRecord(
                        id,
                        0, // flag = 0 (visible in normal PvP waiting room)
                        name,
                        display,
                        0, // subtype
                        themeId,
                        group,
                        stage,
                        1, // tail0
                        1, // tail1
                        "ffffff",
                        "00000000",
                        sortOrder,
                        tailType,
                        "00000000"
                ));
            }
        }
        return list;
    }

    @SuppressWarnings("unchecked")
    private static void registerOfficialMapNames(Map<String, String> extra) {
        try {
            // Trigger initialization via a harmless map lookup first
            List<FxdynRecord> base = FxdynMapInfo.INSTANCE.getGameRecords();
            if (!base.isEmpty()) {
                LocalChineseNames.INSTANCE.map(base.get(0));
            }
            Field delField = LocalChineseNames.class.getDeclaredField("officialMapNames$delegate");
            delField.setAccessible(true);
            Object lazy = delField.get(null);
            Field valField = lazy.getClass().getDeclaredField("_value");
            valField.setAccessible(true);
            Map<String, String> existing = (Map<String, String>) valField.get(lazy);
            Map<String, String> merged = new LinkedHashMap<>();
            if (existing != null) merged.putAll(existing);
            for (Map.Entry<String, String> e : extra.entrySet()) {
                merged.putIfAbsent(e.getKey(), e.getValue());
            }
            valField.set(lazy, Collections.unmodifiableMap(merged));
        } catch (Throwable t) {
            System.err.println("[ClassicMaps] 注册地图中文名失败 (非致命): " + t);
        }
    }

    private static byte[] buildCompressedSsdBlock(byte[] plain) {
        Deflater deflater = new Deflater(Deflater.BEST_COMPRESSION);
        try {
            deflater.setInput(plain);
            deflater.finish();
            ByteArrayOutputStream comp = new ByteArrayOutputStream(Math.max(1024, plain.length / 4));
            byte[] buf = new byte[8192];
            while (!deflater.finished()) {
                int n = deflater.deflate(buf);
                if (n <= 0) throw new IllegalStateException("DynamicMapInfo zlib compressor made no progress");
                comp.write(buf, 0, n);
            }
            byte[] zbytes = comp.toByteArray();
            int payloadLen = 5 + zbytes.length; // cflag(1) + rawLen(4) + zbytes
            byte[] out = new byte[5 + payloadLen];
            out[0] = 0x18;
            out[1] = (byte) (payloadLen & 0xFF);
            out[2] = (byte) ((payloadLen >>> 8) & 0xFF);
            out[3] = (byte) ((payloadLen >>> 16) & 0xFF);
            out[4] = (byte) ((payloadLen >>> 24) & 0xFF);
            out[5] = 1; // zlib compressed (CA.exe 0x0078bb89)
            int rawLen = plain.length;
            out[6] = (byte) (rawLen & 0xFF);
            out[7] = (byte) ((rawLen >>> 8) & 0xFF);
            out[8] = (byte) ((rawLen >>> 16) & 0xFF);
            out[9] = (byte) ((rawLen >>> 24) & 0xFF);
            System.arraycopy(zbytes, 0, out, 10, zbytes.length);
            return out;
        } finally {
            deflater.end();
        }
    }

    private static void setLazyDelegateValue(Class<?> owner, String fieldName, Object newValue) throws Exception {
        Field delField = owner.getDeclaredField(fieldName);
        delField.setAccessible(true);
        Object lazy = delField.get(null);
        Field valField = lazy.getClass().getDeclaredField("_value");
        valField.setAccessible(true);
        valField.set(lazy, newValue);
    }
}
