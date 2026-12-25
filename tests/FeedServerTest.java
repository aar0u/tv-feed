package io.github.tvfeed;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

public final class FeedServerTest {
    public static void main(String[] args) throws Exception {
        System.setProperty("https.proxyHost", FeedServer.LOOPBACK);
        System.setProperty("https.proxyPort", "1");
        InetSocketAddress loopback = new InetSocketAddress(FeedServer.LOOPBACK, 0);
        HttpServer upstream = HttpServer.create(loopback, 0);
        upstream.createContext("/primary", exchange -> sendSite(exchange, "primary", "Primary Site"));
        upstream.createContext("/secondary", exchange -> sendSite(exchange, "secondary", "Secondary Site"));
        upstream.createContext("/slow", FeedServerTest::trickle);
        Path directory = Files.createTempDirectory("tv-feed-test-");
        Path cache = directory.resolve("config.cache");
        Path backup = directory.resolve("config.cache.bak");
        Path runtime = directory.resolve("runtime.json");
        Path subscription = directory.resolve("config.json");
        String url = "http://127.0.0.1:" + upstream.getAddress().getPort();
        String sources = url + "/primary\n" + url + "/secondary\n\n";
        upstream.start();
        try {
            String response;
            try (FeedServer server = startFeed(loopback, cache, runtime, sources)) {
                response = get(server.port(), "/", 200);
                check(response.contains("Primary Site") && response.contains("Secondary Site"),
                        "subscription merges both upstream feeds");
                check(get(server.port(), "/js/9anime.js?v=1", 200).equals("export default 123;"), "bundled script served");
                get(server.port(), "/js/unknown.js", 404);
                checkIdleConnections(server);
                checkRuntimeSave(server, runtime);
                checkAssets(url, directory);
            } finally {
                upstream.stop(0);
            }
            Files.move(cache, backup);
            Files.write(cache, utf8("interrupted old Android cache write"));
            try (FeedServer server = startFeed(loopback, cache, runtime, sources)) {
                check(get(server.port(), "/", 200).equals(response), "offline restart recovers old Android cache backup");
            }
            try (FeedServer server = startFeed(loopback, cache, runtime, sources + "changed filter")) {
                get(server.port(), "/", 503);
            }
        } finally {
            try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
                for (Path file : files) Files.delete(file);
            }
            Files.deleteIfExists(directory);
        }
        System.out.println("Shared subscription server checks passed");
    }

    private static FeedServer startFeed(InetSocketAddress address, Path cache, Path runtime, String sources) throws IOException {
        GitHubAssets.Bundled bundled = path -> {
            if (path.equals("sites.json")) {
                return new ByteArrayInputStream(utf8("[{\"api\":\"./js/9anime.js\",\"key\":\"local\",\"name\":\"Local\"}]"));
            }
            if (path.equals("js/9anime.js")) return new ByteArrayInputStream(utf8("export default 123;"));
            throw new FileNotFoundException(path);
        };
        Subscription subscription = new Subscription(() -> sources, new GitHubAssets(bundled, cache.getParent()), cache);
        FeedServer server = new FeedServer(address, subscription,
                new HistoryWeb(bundled, runtime, runtime.resolveSibling("config.json"), runtime.resolveSibling("dumps")));
        Thread worker = new Thread(() -> {
            try {
                server.serve();
            } catch (IOException error) {
                throw new AssertionError(error);
            }
        });
        worker.setDaemon(true);
        worker.start();
        return server;
    }

    private static void checkIdleConnections(FeedServer server) throws Exception {
        try (Socket first = new Socket(FeedServer.LOOPBACK, server.port());
             Socket second = new Socket(FeedServer.LOOPBACK, server.port())) {
            long start = System.nanoTime();
            get(server.port(), "/js/unknown.js", 404);
            check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1_500, "idle connections must not delay requests");
        }
    }

    private static void checkRuntimeSave(FeedServer server, Path runtime) throws Exception {
        check(DeviceDiscovery.hosts(InetAddress.getByName("198.51.100.4")).isEmpty(), "do not scan non-private networks");
        String config = "{\"upstashURL\":\"https://example.invalid\",\"upstashToken\":\"mock-token\"}";
        saveRuntime(server, "http://example.invalid", config, 403);
        check(!Files.exists(runtime), "cross-origin request must not write settings");
        saveRuntime(server, "http://127.0.0.1:" + server.port(), config, 200);
        check(new JSONObject(new String(Files.readAllBytes(runtime), StandardCharsets.UTF_8)).similar(new JSONObject(config)),
                "preserve runtime.json fields");
        Files.createSymbolicLink(runtime.resolveSibling("config.json"), runtime.getFileName());
        saveRuntime(server, "http://127.0.0.1:" + server.port(), config.replace("mock-token", "different-token"), 409);
        check(new JSONObject(new String(Files.readAllBytes(runtime), StandardCharsets.UTF_8)).similar(new JSONObject(config)),
                "saving history settings must not overwrite a newly aliased subscription config");
    }

    private static void saveRuntime(FeedServer server, String origin, String config, int status) throws IOException {
        byte[] data = utf8(config);
        String headers = "POST /api/runtime HTTP/1.1\r\nHost: 127.0.0.1:" + server.port()
                + "\r\nOrigin: " + origin + "\r\nContent-Type: application/json\r\nContent-Length: " + data.length + "\r\n\r\n";
        try (Socket socket = new Socket(FeedServer.LOOPBACK, server.port())) {
            socket.setSoTimeout(3_000);
            socket.getOutputStream().write(utf8(headers + config));
            BufferedReader response = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            String line = response.readLine();
            check(line != null && line.startsWith("HTTP/1.1 " + status + " "), "runtime save expected HTTP " + status);
        }
    }

    private static void checkAssets(String upstream, Path directory) throws Exception {
        byte[] bundled = utf8("[{\"api\":\"./js/9anime.js\"}]");
        GitHubAssets assets = new GitHubAssets(path -> new ByteArrayInputStream(bundled), directory);
        URL online = new URL(upstream + "/primary");
        check(assets.read("sites.json", online, data -> new String(data, StandardCharsets.UTF_8)).contains("Primary Site"),
                "prefer remote asset");
        check(assets.read("sites.json", online, GitHubAssets::sites).length() == 1, "invalid remote manifest uses fallback");
        long start = System.nanoTime();
        check(assets.read("sites.json", new URL(upstream + "/slow"), GitHubAssets::sites).length() == 1
                        && TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 3_000,
                "trickling asset falls back within the overall deadline");
        // GitHub is now in its retry cooldown, as it is when unreachable.
        check(assets.read("sites.json", online, data -> new String(data, StandardCharsets.UTF_8)).contains("Primary Site"),
                "unreachable GitHub falls back to the last download, not the bundled copy");
    }

    private static void trickle(HttpExchange exchange) throws IOException {
        try (HttpExchange request = exchange) {
            request.sendResponseHeaders(200, 0);
            for (int i = 0; i < 18; i++) {
                request.getResponseBody().write(' ');
                request.getResponseBody().flush();
                Thread.sleep(250);
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private static void sendSite(HttpExchange exchange, String key, String name) throws IOException {
        byte[] data = utf8("{\"sites\":[{\"key\":\"" + key + "\",\"name\":\"" + name + "\"}]}");
        try (HttpExchange request = exchange) {
            request.sendResponseHeaders(200, data.length);
            request.getResponseBody().write(data);
        }
    }

    private static String get(int port, String path, int status) throws Exception {
        HttpURLConnection request = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        request.setConnectTimeout(3_000);
        request.setReadTimeout(5_000);
        try {
            check(request.getResponseCode() == status, "HTTP status for " + path);
            try (InputStream input = status == 200 ? request.getInputStream() : request.getErrorStream()) {
                return new String(Configs.readBytes(input), StandardCharsets.UTF_8);
            }
        } finally {
            request.disconnect();
        }
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
