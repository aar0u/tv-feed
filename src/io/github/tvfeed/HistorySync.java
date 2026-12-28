package io.github.tvfeed;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

final class HistorySync implements FeedServer.Routes {
    private static final String SYNC = "/action?do=sync&mode=";
    private static final String FORM = "application/x-www-form-urlencoded";
    private static final String CALLBACK = "/history/callback/";
    private static final int MAX_FORM = 4 * 1024 * 1024;
    private static final int MAX_RESPONSE = 8 * 1024 * 1024;

    interface Store {
        Backup load(boolean withConfig) throws IOException, JSONException;
        void save(Backup backup) throws IOException, JSONException;
    }

    static final class Backup {
        final JSONObject config;
        final JSONArray targets;

        Backup(JSONObject config, JSONArray targets) {
            this.config = config;
            this.targets = targets;
        }
    }

    private static final class Callback {
        final String path = CALLBACK + UUID.randomUUID();
        final CompletableFuture<Backup> result = new CompletableFuture<>();
        final InetAddress peer;

        Callback(InetAddress peer) {
            this.peer = peer;
        }
    }

    private static final class ExplicitConfigRequired extends IOException {}

    private final URL device;
    private final InetAddress bind;
    private final Store store;
    private volatile Callback pending;

    HistorySync(URL device, InetAddress bind, Store store) {
        this.device = device;
        this.bind = bind;
        this.store = store;
    }

    @Override public boolean handle(Socket socket, BufferedInputStream input, String method, String target,
                                    Map<String, String> headers, long deadline) throws IOException {
        if (!target.startsWith(CALLBACK)) return false;
        acceptCallback(socket, input, method, target, headers, deadline);
        return true;
    }

    private InetAddress relayAddress(InetAddress peer) throws IOException {
        InetAddress address = bind;
        if (bind.isAnyLocalAddress()) {
            try (DatagramSocket route = new DatagramSocket()) {
                route.connect(peer, device.getPort() < 0 ? 80 : device.getPort());
                address = route.getLocalAddress();
            }
        }
        if (address.isLoopbackAddress() && !peer.isLoopbackAddress()) throw new IOException("The target device cannot reach a loopback-only listener.");
        return address;
    }

    void run(boolean restore, int port) throws IOException {
        String failure = "could not read backup";
        try {
            Backup old = store.load(!restore);
            int previous = old.targets == null ? 0 : old.targets.length();
            FeedLog.info("History backup loaded records=" + previous);
            if (restore && (old.targets == null || rows(old.targets).isEmpty())) {
                failure = "No history backup.";
                throw new IOException();
            }
            failure = "Could not read the target device's active configuration.";
            Backup current;
            try {
                current = capture(port, null);
            } catch (ExplicitConfigRequired error) {
                if (restore) {
                    failure = "Could not identify the target device's active config URL; no history was restored.";
                    throw error;
                }
                if (old.config == null || old.config.optString("url", "").trim().isEmpty()) {
                    failure = "The target device requires a config URL, but the existing backup has none.";
                    throw error;
                }
                failure = "The target device could not export history for the existing backup's config URL.";
                FeedLog.info("History capture retry using backup configuration");
                current = capture(port, old.config);
            }
            FeedLog.info("History target exported records=" + current.targets.length());
            if (restore) {
                failure = "The target device did not accept the history.";
                JSONArray send = keepNewer(rows(old.targets), rows(current.targets));
                String body = "config=" + encode(current.config.toString()) + "&targets=" + encode(send.toString());
                // Without force, FongMi only adds rows, so the next capture would bring back history deleted on another device.
                if (!post(new URL(action(0) + "&force=true"), FORM, body, null).trim().equals("OK")) throw new IOException();
                FeedLog.info("History forward accepted records=" + previous);
            } else {
                failure = "could not save history backup";
                List<JSONObject> recent = rows(current.targets);
                if (recent.isEmpty()) {
                    failure = "The target device's history is empty; backup unchanged.";
                    throw new IOException();
                }
                Backup updated = old.targets == null ? current : new Backup(current.config, merge(rows(old.targets), recent));
                store.save(updated);
                FeedLog.info("History backup saved records=" + updated.targets.length());
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("History sync interrupted.");
        } catch (Exception error) {
            throw new IOException(failure);
        }
    }

    private Backup capture(int port, JSONObject config) throws Exception {
        InetAddress peer = InetAddress.getByName(device.getHost());
        InetAddress address = relayAddress(peer);
        String host = address.getHostAddress();
        String relay = "http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + port;
        // When FongMi is on this device, it calls the LAN listener from the LAN address, not loopback.
        Callback callback = new Callback(peer.isLoopbackAddress() ? address : peer);
        pending = callback;
        try {
            JSONObject self = new JSONObject().put("uuid", "tv-feed").put("name", "TV Feed")
                    .put("type", 1).put("ip", relay + callback.path);
            // FongMi 5.9.2 exports its active VOD config when no URL is supplied.
            String request = config == null ? "{\"type\":0}" : config.toString();
            String response = post(action(2), FORM, "config=" + encode(request) + "&device=" + encode(self.toString()), null);
            if (response.trim().equals("OK")) return callback.result.get(5, TimeUnit.SECONDS);
            JSONObject data = new JSONObject(response);
            return backup(data.getJSONObject("config"), data.getJSONArray("targets"));
        } finally {
            pending = null;
        }
    }

    private URL action(int mode) throws IOException {
        return new URL(device, SYNC + mode + "&type=history");
    }

    private void acceptCallback(Socket socket, InputStream input, String method, String target,
                                Map<String, String> headers, long deadline) throws IOException {
        Callback callback = pending;
        if (callback == null || callback.result.isDone() || !socket.getInetAddress().equals(callback.peer)
                || !method.equals("POST") || !target.equals(callback.path + SYNC + "0&type=history")) {
            reply(socket, "404 Not Found", "not found");
            return;
        }
        try {
            if (!FORM.equals(headers.get("content-type"))) throw new IOException();
            String body = FeedServer.readBody(socket, input, headers, deadline, MAX_FORM);
            Map<String, String> fields = new HashMap<>();
            for (String field : body.split("&")) {
                int equal = field.indexOf('=');
                if (equal > 0) fields.put(field.substring(0, equal), URLDecoder.decode(field.substring(equal + 1), "UTF-8"));
            }
            Backup data = backup(new JSONObject(fields.getOrDefault("config", "")),
                    new JSONArray(fields.getOrDefault("targets", "")));
            reply(socket, "200 OK", "OK");
            callback.result.complete(data);
        } catch (IOException | JSONException | IllegalArgumentException error) {
            reply(socket, "400 Bad Request", "invalid callback");
            callback.result.completeExceptionally(error);
        }
    }

    private static Backup backup(JSONObject config, JSONArray targets) throws IOException, JSONException {
        if (config.getString("url").trim().isEmpty() || config.optInt("type", 0) != 0) throw new IOException();
        return new Backup(config, targets);
    }

    private static List<JSONObject> rows(JSONArray array) throws IOException, JSONException {
        List<JSONObject> rows = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            JSONObject row = array.getJSONObject(i);
            rowId(row);
            row.getLong("createTime");
            rows.add(row);
        }
        return rows;
    }

    private static String rowId(JSONObject row) throws IOException, JSONException {
        String[] key = row.getString("key").split("@@@", 3);
        if (key.length < 2 || key[0].isEmpty() || key[1].isEmpty()) throw new IOException();
        return key[0] + "@@@" + key[1];
    }

    // Forward replaces the device's history, so a title watched there since keeps the device's row.
    // Like FongMi, the same name is the same title and the later createTime wins.
    private static JSONArray keepNewer(List<JSONObject> backup, List<JSONObject> device) throws IOException, JSONException {
        JSONArray send = new JSONArray();
        for (JSONObject row : backup) {
            String id = rowId(row), name = row.optString("vodName");
            JSONObject newest = row;
            for (JSONObject other : device) {
                boolean same = id.equals(rowId(other)) || !name.isEmpty() && name.equals(other.optString("vodName"));
                if (same && other.getLong("createTime") > newest.getLong("createTime")) newest = other;
            }
            send.put(newest);
        }
        return send;
    }

    private static JSONArray merge(List<JSONObject> old, List<JSONObject> recent) throws IOException, JSONException {
        long cutoff = Long.MAX_VALUE;
        Map<String, JSONObject> merged = new LinkedHashMap<>();
        for (JSONObject row : recent) {
            cutoff = Math.min(cutoff, row.getLong("createTime"));
            merged.put(rowId(row), row);
        }
        // Only infer deletions within the captured window, assuming this device has received the backup.
        for (JSONObject row : old) {
            String id = rowId(row);
            JSONObject match = merged.get(id);
            long time = row.getLong("createTime");
            if (match == null ? time < cutoff : time > match.getLong("createTime")) merged.put(id, row);
        }
        List<JSONObject> sorted = new ArrayList<>(merged.values());
        sorted.sort(Comparator.comparingLong((JSONObject row) -> row.optLong("createTime")).reversed());
        return new JSONArray(sorted);
    }

    static String post(URL url, String type, String body, String token) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) (token == null ? url.openConnection(Proxy.NO_PROXY) : url.openConnection());
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(3_000);
            connection.setReadTimeout(5_000);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", type);
            if (token != null) connection.setRequestProperty("Authorization", "Bearer " + token);
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(data.length);
            try (OutputStream out = connection.getOutputStream()) { out.write(data); }
            int status = connection.getResponseCode();
            if (status != 200) {
                if (status == 500 && token == null && "do=sync&mode=2&type=history".equals(url.getQuery())
                        && rejectsMissingConfig(connection.getErrorStream())) throw new ExplicitConfigRequired();
                throw new IOException();
            }
            try (InputStream in = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = in.read(buffer)) >= 0) {
                    if (out.size() + count > MAX_RESPONSE) throw new IOException();
                    out.write(buffer, 0, count);
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static boolean rejectsMissingConfig(InputStream error) throws IOException {
        if (error == null) return false;
        try (InputStream in = error; ByteArrayOutputStream text = new ByteArrayOutputStream()) {
            for (int i = 0; i < 128; i++) {
                int b = in.read();
                if (b < 0) return new String(text.toByteArray(), StandardCharsets.UTF_8).trim().equals("FongMi 配置地址为空");
                text.write(b);
            }
            return false;
        }
    }

    private static String encode(String value) throws IOException {
        return URLEncoder.encode(value, "UTF-8");
    }

    private static void reply(Socket socket, String code, String text) throws IOException {
        FeedServer.respond(socket.getOutputStream(), code, "text/plain; charset=utf-8", text.getBytes(StandardCharsets.UTF_8));
    }
}
