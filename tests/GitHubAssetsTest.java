package io.github.tvfeed;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

public final class GitHubAssetsTest {
    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/online", exchange -> respond(exchange, 200, "{\"source\":\"github\"}"));
        server.createContext("/missing", exchange -> respond(exchange, 404, "missing"));
        server.createContext("/broken", exchange -> respond(exchange, 200, "not JSON"));
        server.createContext("/unknown-script", exchange -> respond(exchange, 200, "[{\"api\":\"./js/unknown.js\"}]"));
        server.createContext("/slow", GitHubAssetsTest::trickle);
        server.start();
        try {
            URL base = new URL("http", "127.0.0.1", server.getAddress().getPort(), "/");
            GitHubAssets assets = new GitHubAssets(path -> new ByteArrayInputStream(
                    "{\"source\":\"bundled\"}".getBytes(StandardCharsets.UTF_8)));
            check(read(assets, base, "online").equals("github"), "prefers live asset");
            check(read(assets, base, "missing").equals("bundled"), "fallback on HTTP error");
            check(read(assets, base, "broken").equals("bundled"), "fallback on invalid JSON");
            GitHubAssets siteAssets = new GitHubAssets(path -> new ByteArrayInputStream(
                    "[{\"api\":\"./js/hongguo_gzip.js\"}]".getBytes(StandardCharsets.UTF_8)));
            check(siteAssets.read("sites.json", new URL(base, "unknown-script"), GitHubAssets::sites)
                    .getJSONObject(0).getString("api").equals("./js/hongguo_gzip.js"), "fallback on an unroutable script");
            long started = System.nanoTime();
            check(read(assets, base, "slow").equals("bundled"), "fallback on timeout");
            check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 3_000, "timeout is bounded");
            check(read(assets, base, "online").equals("bundled"), "failed host is briefly skipped");
            check(GitHubAssets.Asset.script("/js/../defaults.json") == null, "script routes are allowlisted");
        } finally {
            server.stop(0);
        }
        System.out.println("GitHub-first asset checks passed");
    }

    private static String read(GitHubAssets assets, URL base, String path) throws Exception {
        return assets.read("test.json", new URL(base, path), data ->
                new JSONObject(new String(data, StandardCharsets.UTF_8)).getString("source"));
    }

    private static void trickle(HttpExchange exchange) throws IOException {
        exchange.sendResponseHeaders(200, 0);
        try (HttpExchange ignored = exchange) {
            for (int i = 0; i < 18; i++) {
                exchange.getResponseBody().write(' ');
                exchange.getResponseBody().flush();
                Thread.sleep(250);
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, data.length);
        try (HttpExchange ignored = exchange) {
            exchange.getResponseBody().write(data);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
