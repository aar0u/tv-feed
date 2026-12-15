package io.github.tvfeed;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public final class FeedServerTest {
    public static void main(String[] args) throws Exception {
        System.setProperty("https.proxyHost", FeedServer.LOOPBACK);
        System.setProperty("https.proxyPort", "1");
        InetSocketAddress loopback = new InetSocketAddress(FeedServer.LOOPBACK, 0);
        HttpServer upstream = HttpServer.create(loopback, 0);
        upstream.createContext("/primary", exchange -> sendSite(exchange, "primary", "Primary Site"));
        upstream.createContext("/secondary", exchange -> sendSite(exchange, "secondary", "Secondary Site"));
        Path directory = Files.createTempDirectory("tv-feed-test-");
        Path cache = directory.resolve("config.cache");
        Path backup = directory.resolve("config.cache.bak");
        String url = "http://127.0.0.1:" + upstream.getAddress().getPort();
        String sources = url + "/primary\n" + url + "/secondary\n\n";
        upstream.start();
        try {
            String response;
            try (FeedServer server = startFeed(loopback, cache, sources)) {
                response = get(server.port(), "/", 200);
                check(response.contains("Primary Site") && response.contains("Secondary Site"),
                        "subscription merges both upstream feeds");
                check(get(server.port(), "/js/9anime.js?v=1", 200).equals("export default 123;"), "bundled script served");
            } finally {
                upstream.stop(0);
            }
            Files.move(cache, backup);
            Files.write(cache, utf8("interrupted old Android cache write"));
            try (FeedServer server = startFeed(loopback, cache, sources)) {
                check(get(server.port(), "/", 200).equals(response), "offline restart recovers old Android cache backup");
            }
            try (FeedServer server = startFeed(loopback, cache, sources + "changed filter")) {
                get(server.port(), "/", 503);
            }
        } finally {
            Files.deleteIfExists(backup);
            Files.deleteIfExists(cache);
            Files.deleteIfExists(directory);
        }
        System.out.println("Shared subscription server checks passed");
    }

    private static FeedServer startFeed(InetSocketAddress address, Path cache, String sources) throws IOException {
        GitHubAssets assets = new GitHubAssets(path -> {
            if (path.equals("sites.json")) {
                return new ByteArrayInputStream(utf8("[{\"api\":\"./js/9anime.js\",\"key\":\"local\",\"name\":\"Local\"}]"));
            }
            if (path.equals("js/9anime.js")) return new ByteArrayInputStream(utf8("export default 123;"));
            throw new FileNotFoundException(path);
        });
        Subscription subscription = new Subscription(() -> sources, assets, cache, message -> {});
        FeedServer server = new FeedServer(address, subscription);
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
