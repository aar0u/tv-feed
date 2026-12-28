package io.github.tvfeed;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class HistorySyncTest {
    private static final String FORM = "application/x-www-form-urlencoded";
    private static final String PREVIOUS = "{\"url\":\"http://127.0.0.1:18788/?playlist=0\",\"type\":0}";
    private static final String CURRENT = "{\"url\":\"http://127.0.0.1:18788/?playlist=1\",\"type\":0}";
    private static final String RECENT = "[{\"key\":\"s@@@recent@@@2\",\"vodName\":\"Watched here\",\"createTime\":20}]";
    private static final String OLD = "[{\"key\":\"s@@@old@@@1\",\"createTime\":10,\"opening\":-9223372036854775807},"
            + "{\"key\":\"s@@@deleted@@@1\",\"createTime\":25}]";

    public static void main(String[] args) throws Exception {
        for (String host : new String[]{"http://192.168.1.20:9978", "https://10.0.0.2", "https://tv.example.com", "https://tv.example.com:8443"}) {
            check(HistoryWeb.deviceUrl(host) != null, "accept device " + host);
        }
        for (String host : new String[]{"http://tv.example.com", "https://8.8.8.8", "https://localhost", "https://2130706433",
                "https://127.1", "https://[::1]", "https://user@tv.example.com", "https://tv.example.com/path", "ftp://tv.example.com", ""}) {
            check(HistoryWeb.deviceUrl(host) == null, "reject device " + host);
        }
        InetSocketAddress loopback = new InetSocketAddress(FeedServer.LOOPBACK, 0);
        HttpServer fongmi = HttpServer.create(loopback, 0);
        AtomicReference<HistorySync.Backup> saved = new AtomicReference<>(
                new HistorySync.Backup(new JSONObject(PREVIOUS), new JSONArray(OLD)));
        AtomicReference<HistorySync.Backup> restored = new AtomicReference<>();
        HistorySync.Store store = new HistorySync.Store() {
            @Override public HistorySync.Backup load(boolean withConfig) {
                HistorySync.Backup backup = saved.get();
                return withConfig ? backup : new HistorySync.Backup(null, backup.targets);
            }

            @Override public void save(HistorySync.Backup backup) {
                saved.set(backup);
            }
        };
        AtomicBoolean legacy = new AtomicBoolean();
        fongmi.createContext("/action", exchange -> device(exchange, restored, legacy.get()));
        fongmi.start();
        HistorySync history = new HistorySync(new URL("http", "127.0.0.1", fongmi.getAddress().getPort(), ""), loopback.getAddress(), store);
        FeedServer.Routes routes = (socket, input, method, target, headers, deadline) -> {
            if (!target.equals("/api/restore")) return history.handle(socket, input, method, target, headers, deadline);
            history.run(true, socket.getLocalPort());
            FeedServer.respond(socket.getOutputStream(), "200 OK", "text/plain", new byte[]{'O', 'K'});
            return true;
        };
        try (FeedServer server = new FeedServer(loopback, null, routes)) {
            Thread listener = new Thread(() -> {
                try { server.serve(); } catch (IOException error) { throw new AssertionError(error); }
            });
            listener.setDaemon(true);
            listener.start();
            check(HistorySync.post(new URL("http", "127.0.0.1", server.port(), "/api/restore"), FORM, "", null).equals("OK"), "restore waits for callback on the same listener");
            check(restored.get().config.getString("url").equals(new JSONObject(CURRENT).getString("url")), "restore uses target device URL");
            check(restored.get().targets.similar(new JSONArray(OLD)), "restore sends backup rows unmodified, without reading its config");
            HistorySync.Backup backup = saved.get();
            String stale = "{\"key\":\"t@@@other@@@1\",\"vodName\":\"Watched here\",\"createTime\":10}";
            String ahead = "{\"key\":\"s@@@recent@@@1\",\"createTime\":30}";
            saved.set(new HistorySync.Backup(backup.config, new JSONArray("[" + stale + "]")));
            history.run(true, server.port());
            check(restored.get().targets.similar(new JSONArray(RECENT)), "restore keeps the device's newer row for the same title from another site");
            saved.set(new HistorySync.Backup(backup.config, new JSONArray("[" + ahead + "]")));
            history.run(true, server.port());
            check(restored.get().targets.similar(new JSONArray("[" + ahead + "]")), "restore keeps the backup row when it is newer");
            saved.set(backup);
            history.run(false, server.port());
            JSONArray merged = saved.get().targets;
            check(saved.get().config.similar(new JSONObject(CURRENT)), "capture remembers the last device config");
            check(merged.length() == 2 && merged.getJSONObject(0).getString("key").equals("s@@@recent@@@2"), "merge drops deletions in capture window");
            check(merged.getJSONObject(1).getLong("opening") == -9223372036854775807L, "changing URL preserves older rows and signed long fields");
            legacy.set(true);
            history.run(false, server.port());
            restored.set(null);
            try {
                history.run(true, server.port());
                throw new AssertionError("legacy restore must not use the backup URL");
            } catch (IOException error) {
                check(error.getMessage().contains("active config URL") && restored.get() == null,
                        "legacy restore stops without sending history under the backup URL");
            }
        } finally {
            fongmi.stop(0);
        }
        System.out.println("FongMi history checks passed");
    }

    private static void device(HttpExchange exchange, AtomicReference<HistorySync.Backup> restored, boolean legacy) throws IOException {
        try (HttpExchange request = exchange) {
            Map<String, String> fields = new HashMap<>();
            for (String field : new String(Configs.readBytes(request.getRequestBody()), StandardCharsets.UTF_8).split("&")) {
                String[] parts = field.split("=", 2);
                fields.put(parts[0], URLDecoder.decode(parts[1], "UTF-8"));
            }
            JSONObject config = new JSONObject(fields.get("config"));
            String action = request.getRequestURI().getRawQuery();
            if ("do=sync&mode=2&type=history".equals(action)) {
                if (legacy) {
                    byte[] response;
                    if (config.has("url")) {
                        check(config.getString("url").equals(new JSONObject(CURRENT).getString("url")), "legacy uses saved URL");
                        response = ("{\"config\":" + CURRENT + ",\"targets\":" + RECENT + "}").getBytes(StandardCharsets.UTF_8);
                        request.sendResponseHeaders(200, response.length);
                    } else {
                        response = "FongMi 配置地址为空".getBytes(StandardCharsets.UTF_8);
                        request.sendResponseHeaders(500, response.length);
                    }
                    request.getResponseBody().write(response);
                    return;
                }
                check(!config.has("url"), "capture asks for the current config");
                String callback = new JSONObject(fields.get("device")).getString("ip");
                String result = HistorySync.post(new URL(callback + "/action?do=sync&mode=0&type=history"), FORM,
                        "config=" + URLEncoder.encode(CURRENT, "UTF-8") + "&targets=" + URLEncoder.encode(RECENT, "UTF-8"), null);
                check(result.equals("OK"), "callback was served while device export was still waiting");
            } else {
                check("do=sync&mode=0&type=history&force=true".equals(action), "restore replaces the device's history");
                restored.set(new HistorySync.Backup(config, new JSONArray(fields.get("targets"))));
            }
            request.sendResponseHeaders(200, 2);
            request.getResponseBody().write(new byte[]{'O', 'K'});
        }
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }
}
