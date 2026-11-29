package bnbemu.gm;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * Local-only (127.0.0.1) real-time GM HTTP server powered by JDK 21 jdk.httpserver.
 */
public final class GmHttpServer {
    private static HttpServer server;

    private GmHttpServer() {}

    public static synchronized void start(int port) {
        if (server != null) return;
        try {
            HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
            s.setExecutor(Executors.newFixedThreadPool(4, r -> {
                Thread t = new Thread(r, "poptag-gm-http");
                t.setDaemon(true);
                return t;
            }));
            s.createContext("/", GmHttpServer::handleRoot);
            s.createContext("/assets/", GmHttpServer::handleAssets);
            s.createContext("/api/", GmHttpServer::handleApi);
            s.start();
            server = s;
            GmService.log("实时 GM 控制台已启动: http://127.0.0.1:" + port);
        } catch (IOException e) {
            System.err.println("[GM] 无法绑定本地 GM 端口 " + port + ": " + e.getMessage());
        }
    }

    private static void handleRoot(HttpExchange ex) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "text/plain; charset=utf-8", "Method Not Allowed");
                return;
            }
            byte[] html;
            try (InputStream in = GmHttpServer.class.getResourceAsStream("/gm/index.html")) {
                if (in == null) {
                    sendText(ex, 500, "text/plain; charset=utf-8", "Missing /gm/index.html resource");
                    return;
                }
                html = in.readAllBytes();
            }
            Headers h = ex.getResponseHeaders();
            h.set("Content-Type", "text/html; charset=utf-8");
            h.set("Cache-Control", "no-store");
            ex.sendResponseHeaders(200, html.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(html);
            }
        } catch (Throwable t) {
            sendError(ex, 500, t);
        }
    }

    private static void handleAssets(HttpExchange ex) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
                sendText(ex, 405, "text/plain; charset=utf-8", "Method Not Allowed");
                return;
            }
            String reqPath = ex.getRequestURI().getPath();
            String file = reqPath.startsWith("/assets/") ? reqPath.substring("/assets/".length()) : "";
            if (file.isEmpty() || file.contains("..") || file.startsWith("/") || file.contains("\\") || file.contains("//")) {
                sendText(ex, 404, "text/plain; charset=utf-8", "Asset Not Found");
                return;
            }
            byte[] data;
            try (InputStream in = GmHttpServer.class.getResourceAsStream("/gm/assets/" + file)) {
                if (in == null) {
                    sendText(ex, 404, "text/plain; charset=utf-8", "Asset Not Found: " + file);
                    return;
                }
                data = in.readAllBytes();
            }
            String lower = file.toLowerCase();
            String ct = lower.endsWith(".png") ? "image/png"
                : (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) ? "image/jpeg"
                : lower.endsWith(".ico") ? "image/x-icon"
                : lower.endsWith(".svg") ? "image/svg+xml"
                : "application/octet-stream";
            Headers h = ex.getResponseHeaders();
            h.set("Content-Type", ct);
            h.set("Cache-Control", "public, max-age=3600");
            ex.sendResponseHeaders(200, data.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(data);
            }
        } catch (Throwable t) {
            sendError(ex, 500, t);
        }
    }

    private static void handleApi(HttpExchange ex) throws IOException {
        try {
            String method = ex.getRequestMethod().toUpperCase();
            if ("OPTIONS".equals(method)) {
                ex.getResponseHeaders().set("Allow", "GET, POST, OPTIONS");
                ex.sendResponseHeaders(204, -1);
                return;
            }
            String path = ex.getRequestURI().getPath();
            Map<String, String> query = parseQuery(ex.getRequestURI().getRawQuery());
            Map<String, Object> body = "POST".equals(method) ? readJsonBody(ex) : Map.of();

            Object result = switch (method + " " + path) {
                case "GET /api/status" -> GmService.getStatus();
                case "GET /api/accounts" -> Map.of("accounts", GmService.listAccounts());
                case "GET /api/account" -> GmService.getAccountDetail(query.getOrDefault("key", ""));
                case "POST /api/account/gold" -> GmService.setGold(
                    GmJson.str(body, "accountKey", ""),
                    GmJson.intVal(body, "gold", 3_000_000)
                );
                case "POST /api/account/level" -> GmService.setLevel(
                    GmJson.str(body, "accountKey", ""),
                    GmJson.intVal(body, "level", 1),
                    GmJson.intVal(body, "expRemainder", 0)
                );
                case "POST /api/account/item/give" -> GmService.giveItem(
                    GmJson.str(body, "accountKey", ""),
                    GmJson.intVal(body, "itemId", 0),
                    GmJson.intVal(body, "count", 1),
                    GmJson.str(body, "mode", "add")
                );
                case "POST /api/account/item/delete" -> GmService.deleteItem(
                    GmJson.str(body, "accountKey", ""),
                    GmJson.intVal(body, "itemId", 0)
                );
                case "POST /api/account/bag/clear" -> GmService.clearBag(
                    GmJson.str(body, "accountKey", ""),
                    GmJson.boolVal(body, "keepExpansion", true)
                );
                case "POST /api/account/preset" -> GmService.applyPreset(
                    GmJson.str(body, "accountKey", ""),
                    GmJson.str(body, "preset", "")
                );
                case "POST /api/account/backup" -> GmService.backupAccount(
                    GmJson.str(body, "accountKey", "")
                );
                case "GET /api/items" -> GmService.searchItems(
                    query.getOrDefault("q", ""),
                    parseInt(query.get("cat"), -1),
                    "true".equalsIgnoreCase(query.get("shopOnly")),
                    parseInt(query.get("page"), 1),
                    parseInt(query.get("size"), 50)
                );
                case "GET /api/maps" -> Map.of("maps", GmService.searchMaps(query.getOrDefault("q", "")));
                case "GET /api/room" -> GmService.getRoomState();
                case "POST /api/room/notice" -> GmService.broadcastNotice(GmJson.str(body, "message", ""));
                case "POST /api/room/revive" -> GmService.reviveSlot(GmJson.intVal(body, "slot", 0));
                case "POST /api/room/kill-monsters" -> GmService.killAllMonsters(GmJson.str(body, "mode", ""));
                case "POST /api/room/clear-boxes" -> GmService.clearMapBoxes();
                case "POST /api/room/kill-ai" -> GmService.killAllAi();
                case "POST /api/room/win" -> GmService.winMatch();
                case "POST /api/room/return-room" -> GmService.returnToRoom();
                case "POST /api/room/select-map" -> GmService.selectMap(
                    GmJson.intVal(body, "mapId", 0),
                    GmJson.intVal(body, "themeId", -1)
                );
                case "POST /api/room/timers" -> GmService.updateTimers(
                    GmJson.intVal(body, "aiBattleTimeLimitSec", 180),
                    GmJson.intVal(body, "monsterTimeLimitSec", 120),
                    GmJson.longVal(body, "returnToRoomDelayMs", 10000L),
                    GmJson.boolVal(body, "unlimitedTime", false),
                    GmJson.boolVal(body, "resetDefault", false)
                );
                // Live Bomber State & Mods (GMT2). P1-10: {"field":"god","enabled":true} toggles a
                // single field; the legacy full-group payload stays supported for compatibility.
                case "GET /api/player/mods" -> GmService.getPlayerMods();
                case "POST /api/player/mods" -> handlePlayerMods(body);
                case "POST /api/match/infinite-time" -> GmService.setInfiniteTime(
                    GmJson.boolVal(body, "enabled", false)
                );
                case "POST /api/player/stats" -> GmService.applyPlayerStats(
                    GmJson.intVal(body, "slotMask", 0),
                    GmJson.intVal(body, "bombs", 0),
                    GmJson.intVal(body, "power", 0),
                    GmJson.intVal(body, "speed", 0)
                );
                case "POST /api/player/abilities" -> GmService.applyPlayerAbilities(
                    GmJson.intVal(body, "slotMask", 0),
                    GmJson.intVal(body, "kick", -1),
                    GmJson.intVal(body, "throwGlove", -1),
                    GmJson.intVal(body, "passBox", -1)
                );
                case "POST /api/player/max" -> GmService.applyPlayerMaxPreset(
                    GmJson.intVal(body, "slotMask", 0)
                );
                case "POST /api/player/drop" -> GmService.dropItemAtPlayer(
                    GmJson.intVal(body, "slot", 0),
                    GmJson.intVal(body, "itemType", 45)
                );
                // 26-Character System (Base + Native Super + Extended + 314 Showcase)
                case "GET /api/characters" -> CharacterRegistry.getCatalogView(query.getOrDefault("key", ""));
                case "POST /api/characters/buy" -> CharacterRegistry.buyCharacterCard(
                    GmJson.str(body, "accountKey", ""),
                    GmJson.intVal(body, "bomberId", -1)
                );
                case "POST /api/characters/select" -> CharacterRegistry.selectRoomCharacter(
                    GmJson.intVal(body, "slot", 0),
                    GmJson.intVal(body, "bomberId", 0)
                );
                case "POST /api/characters/equip" -> CharacterRegistry.setCharacterEquipped(
                    GmJson.str(body, "accountKey", ""),
                    GmJson.intVal(body, "bomberId", -1),
                    GmJson.boolVal(body, "equipped", true)
                );
                case "POST /api/characters/unlock-all" -> CharacterRegistry.setUnlockAll(
                    GmJson.boolVal(body, "enabled", false),
                    GmJson.str(body, "accountKey", "")
                );
                // Classic CN Progression (Level Rewards + Quests)
                case "GET /api/progression" -> ProgressionService.getOverview(query.getOrDefault("key", ""));
                case "POST /api/progression/claim" -> ProgressionService.claimReward(
                    GmJson.str(body, "accountKey", ""),
                    GmJson.str(body, "type", "all"),
                    GmJson.str(body, "id", "")
                );
                case "POST /api/progression/config" -> ProgressionService.updateConfig(
                    GmJson.boolVal(body, "levelRewardsEnabled", true),
                    GmJson.boolVal(body, "autoClaimMilestones", true),
                    GmJson.boolVal(body, "autoClaimQuests", false)
                );
                // Native Quest & Init.xml Systems (T5)
                case "GET /api/native/systems" -> NativeQuestService.getSystemsOverview(query.getOrDefault("key", ""));
                case "POST /api/native/systems" -> NativeQuestService.updateSystems(body);
                // Economy & Tools
                case "GET /api/economy" -> GmService.getEconomy();
                case "POST /api/economy" -> GmService.updateEconomy(body);
                case "POST /api/shop/one-gold" -> GmService.setOneGoldShop(GmJson.boolVal(body, "enabled", false));
                case "GET /api/tools/laa" -> GmService.checkClientLaa();
                case "POST /api/tools/laa" -> GmService.applyClientLaa();
                case "GET /api/tools/timer-patch" -> GmService.checkClientTimerPatch();
                case "POST /api/tools/timer-patch" -> GmService.applyClientTimerPatch();
                case "GET /api/logs" -> GmService.getLogs();
                default -> null;
            };

            if (result == null) {
                sendJson(ex, 404, Map.of("ok", false, "error", "Not Found: " + method + " " + path));
            } else {
                sendJson(ex, 200, result);
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            sendJson(ex, 400, Map.of("ok", false, "error", e.getMessage() != null ? e.getMessage() : e.toString()));
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            sendError(ex, 500, t);
        }
    }

    private static Object handlePlayerMods(Map<String, Object> body) throws Exception {
        String field = GmJson.str(body, "field", "");
        if (field != null && !field.isBlank()) {
            return GmService.updatePlayerModField(
                field,
                GmJson.boolVal(body, "enabled", false),
                GmJson.str(body, "value", ""),
                GmJson.intVal(body, "slotMask", 1)
            );
        }
        return GmService.updatePlayerMods(
            GmJson.intVal(body, "godMask", 0),
            GmJson.intVal(body, "auraMask", 0),
            GmJson.intVal(body, "antiDevilMask", 0),
            GmJson.intVal(body, "passMask", 0),
            GmJson.boolVal(body, "autoMaxOnStart", false),
            GmJson.boolVal(body, "infiniteSupplies", false),
            GmJson.boolVal(body, "monsterDropsEnabled", true),
            GmJson.str(body, "defaultKillMode", "animated")
        );
    }

    private static Map<String, Object> readJsonBody(HttpExchange ex) throws IOException {
        byte[] raw = ex.getRequestBody().readAllBytes();
        String txt = new String(raw, StandardCharsets.UTF_8);
        return GmJson.parseObject(txt);
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return map;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq >= 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            } else if (!pair.isEmpty()) {
                map.put(URLDecoder.decode(pair, StandardCharsets.UTF_8), "");
            }
        }
        return map;
    }

    private static int parseInt(String s, int def) {
        if (s == null || s.isBlank()) return def;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static void sendJson(HttpExchange ex, int status, Object obj) throws IOException {
        sendText(ex, status, "application/json; charset=utf-8", GmJson.stringify(obj));
    }

    private static void sendError(HttpExchange ex, int status, Throwable t) throws IOException {
        String msg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
        sendJson(ex, status, Map.of("ok", false, "error", msg));
    }

    private static void sendText(HttpExchange ex, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", contentType);
        h.set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }
}
