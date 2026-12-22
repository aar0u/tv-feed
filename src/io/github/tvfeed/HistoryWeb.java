package io.github.tvfeed;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

final class HistoryWeb implements FeedServer.Routes {
    private static final String JSON = "application/json";
    private static final String CONFIG = "oktv:config";
    private static final String DEVICES = "oktv:devices";
    private static final String ADDRESS_RULE = "Use a private IPv4 HTTP(S) address or an https:// domain, without a path.";
    private static final int MAX_SETTINGS = 8192;
    private final GitHubAssets.Bundled assets;
    private final Path runtime;
    private final Path subscriptionConfig;
    private final Dumps dumps;
    private final Subtitles subtitles;
    private final AtomicReference<HistorySync> active = new AtomicReference<>();
    private final Object cloudLock = new Object();
    private volatile UpstashHistory store;

    HistoryWeb(GitHubAssets.Bundled assets, Path runtime, Path subscriptionConfig, Path dumpDirectory) {
        this.assets = assets;
        this.runtime = runtime;
        this.subscriptionConfig = subscriptionConfig;
        dumps = new Dumps(dumpDirectory);
        subtitles = new Subtitles(runtime.resolveSibling(".tvfeed-subtitles.cache"), subscriptionConfig, dumps);
        try {
            if (!runtimeConflicts() && Files.size(runtime) <= MAX_SETTINGS) {
                store = UpstashHistory.fromJson(new JSONObject(new String(Files.readAllBytes(runtime), StandardCharsets.UTF_8)));
            }
        } catch (IOException | JSONException ignored) {
            // A missing or invalid runtime.json must not disable subscriptions.
        }
    }

    private boolean runtimeConflicts() throws IOException {
        return subscriptionConfig != null && AtomicFiles.sameFile(runtime, subscriptionConfig);
    }

    @Override public boolean background(String target) {
        return target.startsWith("/api/") || dumps.background(target);
    }

    @Override public boolean handle(Socket socket, BufferedInputStream input, String method, String target,
                                    Map<String, String> headers, long deadline) throws IOException {
        HistorySync sync = active.get();
        if (sync != null && sync.handle(socket, input, method, target, headers, deadline)) return true;
        if (dumps.handle(socket, input, method, target, headers, deadline)) return true;
        if (method.equals("GET") && staticAsset(socket, target)) return true;
        if (!background(target)) return false;
        int query = target.indexOf('?');
        String path = query < 0 ? target : target.substring(0, query);
        String host = headers.getOrDefault("host", "");
        boolean get = method.equals("GET");
        if (!localHost(socket, host) || get && "cross-site".equals(headers.get("sec-fetch-site"))
                || !get && !("http://" + host).equals(headers.get("origin"))) {
            error(socket, "403 Forbidden", "Open the OKTV page at the service's IP address.");
            return true;
        }
        boolean localSubtitle = path.equals("/api/sub-local") && method.equals("POST");
        JSONObject body = null;
        if (!localSubtitle && (method.equals("POST") || method.equals("PUT"))) {
            try {
                if (!JSON.equals(headers.get("content-type"))) throw new IOException();
                body = new JSONObject(FeedServer.readBody(socket, input, headers, deadline, MAX_SETTINGS));
            } catch (IOException | JSONException | IllegalArgumentException error) {
                error(socket, "400 Bad Request", "Expected a JSON object.");
                return true;
            }
        }
        try {
            UpstashHistory cloud = store;
            if (path.equals("/api/runtime") && method.equals("POST")) configure(socket, body);
            else if (path.equals("/api/config") && get && cloud == null) json(socket, new JSONObject());
            else if (path.equals("/api/devices") && get && cloud == null) sendDevices(socket, new JSONArray());
            else if (cloud == null) error(socket, "409 Conflict", "Save runtime.json first.");
            else if (path.equals("/api/discover") && get) discover(socket, cloud);
            else if (path.equals("/api/devices")) devices(socket, cloud, method, queryHost(target, query), body);
            else if (path.equals("/api/config") && get) json(socket, readConfig(cloud));
            else if (path.equals("/api/config") && method.equals("POST")) {
                updateConfig(cloud, body, "subSearchURL", "proxyHost", "lastEp", "lastIdx", "lastFmt");
                json(socket, new JSONObject().put("status", "saved"));
            } else if (path.equals("/api/hist-direct") && method.equals("POST")) history(socket, cloud, body);
            else if (localSubtitle) sendLocalSubtitle(socket, cloud, input, headers, deadline);
            else if (path.equals("/api/sub-direct") && method.equals("POST")) findSubtitle(socket, cloud, body);
            else error(socket, "404 Not Found", "Unknown API route.");
        } catch (IllegalArgumentException | JSONException error) {
            error(socket, "400 Bad Request", "Invalid request data.");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } catch (Exception error) {
            FeedLog.warn("OKTV " + FeedLog.label(path) + " failed reason=" + error.getClass().getSimpleName());
            error(socket, "502 Bad Gateway", "Could not complete the request. Check Upstash and the device connection.");
        }
        return true;
    }

    private boolean staticAsset(Socket socket, String target) throws IOException {
        String file;
        String type;
        switch (target) {
            case "/history":
            case "/history/": file = "history.html"; type = "text/html; charset=utf-8"; break;
            case "/manifest.json": file = "manifest.json"; type = "application/manifest+json"; break;
            case "/icons/icon-192.png":
            case "/icons/icon-512.png": file = target.substring(1); type = "image/png"; break;
            default: return false;
        }
        try (InputStream input = assets.open(file)) {
            FeedServer.respond(socket.getOutputStream(), "200 OK", type, Configs.readBytes(input));
        }
        return true;
    }

    private static boolean localHost(Socket socket, String host) {
        try {
            URL origin = new URL("http://" + host);
            String ip = origin.getHost();
            InetAddress local = socket.getLocalAddress();
            int port = origin.getPort() == -1 ? 80 : origin.getPort();
            return port == socket.getLocalPort() && (ip.equals(local.getHostAddress())
                    || ip.startsWith("[") && ip.endsWith("]") && InetAddress.getByName(ip).equals(local));
        } catch (IOException error) {
            return false;
        }
    }

    private void configure(Socket socket, JSONObject payload) throws IOException, JSONException {
        UpstashHistory next;
        try {
            next = UpstashHistory.fromJson(payload);
        } catch (IOException | JSONException error) {
            error(socket, "400 Bad Request", "runtime.json must contain upstashURL and upstashToken.");
            return;
        }
        synchronized (cloudLock) {
            if (runtimeConflicts()) {
                error(socket, "409 Conflict", "History settings and the subscription config must use different files.");
                return;
            }
            AtomicFiles.replace(runtime, next.json().toString().getBytes(StandardCharsets.UTF_8));
            store = next;
        }
        FeedLog.info("OKTV runtime settings saved");
        json(socket, new JSONObject().put("status", "saved"));
    }

    private void discover(Socket socket, UpstashHistory cloud) throws Exception {
        FeedLog.info("Device discovery started on " + socket.getLocalAddress().getHostAddress());
        Map<String, String> found = DeviceDiscovery.scan(socket.getLocalAddress());
        JSONArray devices;
        synchronized (cloudLock) {
            Map<String, String> saved = readDevices(cloud);
            int before = saved.size();
            for (Map.Entry<String, String> device : found.entrySet()) {
                saved.putIfAbsent("http://" + device.getKey() + ":" + DeviceDiscovery.PORT, device.getValue());
            }
            devices = deviceList(saved);
            if (saved.size() != before) cloud.set(DEVICES, devices.toString());
        }
        FeedLog.info("Device discovery found=" + found.size() + " registered=" + devices.length());
        sendDevices(socket, devices);
    }

    private void devices(Socket socket, UpstashHistory cloud, String method, String old, JSONObject body) throws IOException, JSONException {
        if (method.equals("GET")) {
            sendDevices(socket, deviceList(readDevices(cloud)));
            return;
        }
        JSONArray list;
        synchronized (cloudLock) {
            Map<String, String> devices = readDevices(cloud);
            if (method.equals("DELETE")) {
                if (devices.remove(old) == null) {
                    error(socket, "404 Not Found", "This device is no longer in the list.");
                    return;
                }
            } else if (method.equals("POST") || method.equals("PUT")) {
                String host = body.getString("ip").trim().replaceFirst("/+$", "");
                String name = body.getString("name").trim();
                if (name.isEmpty() || deviceUrl(host) == null) {
                    error(socket, "400 Bad Request", name.isEmpty() ? "Enter a device name." : ADDRESS_RULE);
                    return;
                }
                if (devices.containsKey(host) && (method.equals("POST") || !host.equals(old))) {
                    error(socket, "409 Conflict", "A device already uses that address.");
                    return;
                }
                if (method.equals("PUT") && devices.remove(old) == null) {
                    error(socket, "404 Not Found", "This device is no longer in the list.");
                    return;
                }
                devices.put(host, name);
            } else {
                error(socket, "405 Method Not Allowed", "Unsupported method.");
                return;
            }
            list = deviceList(devices);
            cloud.set(DEVICES, list.toString());
        }
        FeedLog.info("Device registry updated method=" + method + " registered=" + list.length());
        sendDevices(socket, list);
    }

    private static String queryHost(String target, int query) throws IOException {
        if (query < 0 || !target.startsWith("ip=", query + 1)) return "";
        return URLDecoder.decode(target.substring(query + 4), "UTF-8");
    }

    private static Map<String, String> readDevices(UpstashHistory cloud) throws IOException, JSONException {
        String data = cloud.get(DEVICES);
        JSONArray items = data == null || data.equals("null") ? new JSONArray() : new JSONArray(data);
        Map<String, String> devices = new LinkedHashMap<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject device = items.getJSONObject(i);
            devices.put(device.getString("ip"), device.getString("name"));
        }
        return devices;
    }

    private static JSONArray deviceList(Map<String, String> devices) throws JSONException {
        JSONArray list = new JSONArray();
        for (Map.Entry<String, String> device : devices.entrySet()) {
            list.put(new JSONObject().put("ip", device.getKey()).put("name", device.getValue()));
        }
        return list;
    }

    private static void sendDevices(Socket socket, JSONArray devices) throws IOException, JSONException {
        json(socket, new JSONObject().put("devices", devices));
    }

    private static JSONObject readConfig(UpstashHistory cloud) throws IOException, JSONException {
        String saved = cloud.get(CONFIG);
        JSONObject config = saved == null || saved.equals("null") ? new JSONObject() : new JSONObject(saved);
        if (config.optString("subSearchURL", "").isEmpty()) config.put("subSearchURL", "https://www.opensubtitles.org/en/ssearch/sublanguageid-eng/idmovie-22054");
        return config;
    }

    private void updateConfig(UpstashHistory cloud, JSONObject patch, String... keys) throws IOException, JSONException {
        synchronized (cloudLock) {
            JSONObject config = readConfig(cloud);
            for (String key : keys) {
                if (key.equals("lastIdx")) {
                    if (patch.optInt(key, 0) >= 1) config.put(key, patch.optInt(key));
                } else if (!patch.optString(key, "").isEmpty()) config.put(key, patch.optString(key));
            }
            cloud.set(CONFIG, config.toString());
        }
    }

    private void history(Socket socket, UpstashHistory cloud, JSONObject body) throws IOException, JSONException {
        String host = body.optString("host", ""), mode = body.optString("mode", "capture");
        boolean restore = mode.equals("forward");
        if (!restore && !mode.isEmpty() && !mode.equals("capture")) {
            error(socket, "400 Bad Request", "Invalid history mode.");
            return;
        }
        URL device = deviceUrl(host);
        String name = readDevices(cloud).get(host);
        if (name == null) {
            error(socket, "400 Bad Request", "Scan or add a device first.");
            return;
        }
        if (device == null) {
            error(socket, "400 Bad Request", ADDRESS_RULE);
            return;
        }
        HistorySync sync = new HistorySync(device, socket.getLocalAddress(), cloud);
        if (!active.compareAndSet(null, sync)) {
            error(socket, "409 Conflict", "History sync already running.");
            return;
        }
        try {
            FeedLog.info("History " + (restore ? "forward" : "capture") + " device=" + device);
            sync.run(restore, socket.getLocalPort());
            String message = restore ? "Forward done" : "Capture done";
            if (!restore) {
                try {
                    JSONObject capture = new JSONObject().put("lastCaptureDev", name)
                            .put("lastCaptureTime", Instant.now().toString());
                    updateConfig(cloud, capture, "lastCaptureDev", "lastCaptureTime");
                } catch (IOException | JSONException error) {
                    message += "; could not save the capture timestamp";
                }
            }
            FeedLog.info("History " + message + " device=" + device);
            json(socket, new JSONObject().put("status", "ok").put("message", message));
        } catch (IOException error) {
            error(socket, "502 Bad Gateway", error.getMessage());
        } finally {
            active.set(null);
        }
    }

    private void findSubtitle(Socket socket, UpstashHistory cloud, JSONObject body) throws IOException, JSONException {
        URL device = subtitleDevice(socket, cloud, body.optString("host", ""));
        if (device == null) return;
        URL feed = subtitleOrigin(socket);
        JSONObject config = readConfig(cloud);
        String proxy = config.optString("proxyHost", "").trim();
        if (proxy.isEmpty()) {
            error(socket, "400 Bad Request", "Set the Browser Fetch address in OKTV config.");
            return;
        }
        try {
            String format = body.optString("format", "ass");
            String name = subtitles.send(device, feed, config.getString("subSearchURL"), proxy,
                    body.optString("ep", ""), Math.max(1, body.optInt("index", 1)), format.isEmpty() ? "ass" : format);
            json(socket, new JSONObject().put("status", "ok").put("message", "Subtitle sent: " + name));
        } catch (IOException error) {
            error(socket, "502 Bad Gateway", "Subtitle download or device notification failed.");
        }
    }

    private void sendLocalSubtitle(Socket socket, UpstashHistory cloud, InputStream input, Map<String, String> headers,
                                   long deadline) throws IOException, JSONException {
        String host = URLDecoder.decode(headers.getOrDefault("x-device", ""), "UTF-8");
        URL device = subtitleDevice(socket, cloud, host);
        if (device == null) return;
        URL feed = subtitleOrigin(socket);
        String filename = URLDecoder.decode(headers.getOrDefault("x-filename", ""), "UTF-8");
        if (!"application/octet-stream".equals(headers.get("content-type"))) {
            error(socket, "415 Unsupported Media Type", "Expected a local subtitle file.");
            return;
        }
        if (filename.length() > 255 || filename.indexOf('/') >= 0 || filename.indexOf('\\') >= 0
                || filename.matches("(?s).*\\p{Cntrl}.*") || Subtitles.contentType(filename) == null) {
            error(socket, "400 Bad Request", "Choose an SRT or ASS subtitle file.");
            return;
        }
        byte[] contents;
        try {
            contents = FeedServer.readBodyBytes(socket, input, headers, deadline, Subtitles.ENTRY_LIMIT);
        } catch (IOException | IllegalArgumentException error) {
            error(socket, "400 Bad Request", "Expected a non-empty subtitle file up to 4 MiB.");
            return;
        }
        try {
            FeedLog.info("Subtitle local upload device=" + device + " file=" + FeedLog.label(filename) + " bytes=" + contents.length);
            subtitles.push(device, feed, filename, contents);
            json(socket, new JSONObject().put("status", "ok").put("message", "Subtitle sent: " + filename));
        } catch (IOException error) {
            error(socket, "502 Bad Gateway", "Could not store or send the subtitle.");
        }
    }

    private static URL subtitleDevice(Socket socket, UpstashHistory cloud, String host) throws IOException, JSONException {
        URL device = deviceUrl(host);
        if (!readDevices(cloud).containsKey(host)) {
            error(socket, "400 Bad Request", "Scan or add a device first.");
            return null;
        }
        if (device == null || !isIpv4(device)) {
            error(socket, "400 Bad Request", "Subtitles need a device with a private IPv4 address.");
            return null;
        }
        if (socket.getLocalAddress().isLoopbackAddress() && !InetAddress.getByName(device.getHost()).isLoopbackAddress()) {
            error(socket, "400 Bad Request", "Open OKTV at its LAN address to send subtitles to another device.");
            return null;
        }
        return device;
    }

    private static URL subtitleOrigin(Socket socket) throws IOException {
        return new URL("http", socket.getLocalAddress().getHostAddress(), socket.getLocalPort(), "/");
    }

    private static boolean isIpv4(URL url) {
        return url.getHost().matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}");
    }

    static URL deviceUrl(String host) {
        try {
            URL url = new URL(host);
            if (url.getUserInfo() != null || url.getRef() != null
                    || url.getQuery() != null || !url.getPath().isEmpty() || url.getPort() == 0 || url.getPort() > 65535
                    || !(url.getProtocol().equals("http") || url.getProtocol().equals("https"))) return null;
            if (!isIpv4(url)) {
                return url.getProtocol().equals("https")
                        && url.getHost().matches("(?i)([a-z0-9-]+\\.)+[a-z][a-z0-9-]+") ? url : null;
            }
            InetAddress address = InetAddress.getByName(url.getHost());
            return address instanceof Inet4Address && (address.isLoopbackAddress() || LanAddress.isPrivateIpv4(address)) ? url : null;
        } catch (IOException error) {
            return null;
        }
    }

    private static void json(Socket socket, JSONObject response) throws IOException {
        FeedServer.respond(socket.getOutputStream(), "200 OK", JSON, response.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void error(Socket socket, String status, String message) throws IOException {
        FeedLog.warn("OKTV status=" + status + " reason=" + message);
        try {
            JSONObject data = new JSONObject().put("status", "error").put("error", message);
            FeedServer.respond(socket.getOutputStream(), status, JSON, data.toString().getBytes(StandardCharsets.UTF_8));
        } catch (JSONException error) {
            throw new IOException(error);
        }
    }
}
