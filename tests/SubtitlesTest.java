package io.github.tvfeed;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class SubtitlesTest {
    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("oktv-subtitle-test-");
        Path cache = directory.resolve("subtitle.cache");
        HttpServer server = HttpServer.create(new InetSocketAddress(FeedServer.LOOPBACK, 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        byte[] archive = archive();
        AtomicInteger downloads = new AtomicInteger();
        AtomicReference<String> uploaded = new AtomicReference<>();
        AtomicReference<String> notified = new AtomicReference<>();
        server.createContext("/url", exchange -> {
            String url = URLDecoder.decode(exchange.getRequestURI().getRawQuery(), "UTF-8");
            if (url.contains("/download/season2")) {
                downloads.incrementAndGet();
                send(exchange, archive);
            } else {
                String html = "<div id=\"season-1\"><span itemprop=\"episodeNumber\">04</span><a href=\"/download/wrong\">"
                        + "<div id=\"season-2\"><span itemprop=\"episodeNumber\">3</span>"
                        + "<span itemprop=\"episodeNumber\">004</span><a href=\"/download/season2\">";
                send(exchange, html.getBytes(StandardCharsets.UTF_8));
            }
        });
        server.createContext("/sub/", exchange -> {
            check(exchange.getRequestHeaders().getFirst("X-File-Name").equals("subs%2Fpart%202.srt"), "encoded upload filename");
            uploaded.set(new String(Configs.readBytes(exchange.getRequestBody()), StandardCharsets.UTF_8));
            send(exchange, new byte[0]);
        });
        server.createContext("/action", exchange -> {
            notified.set(URLDecoder.decode(exchange.getRequestURI().getRawQuery(), "UTF-8"));
            send(exchange, new byte[0]);
        });
        server.start();
        try {
            URL device = new URL(base);
            Subtitles subtitles = new Subtitles(cache, null);
            try {
                subtitles.send(device, base + "/series", base, "S2E03", 1, "srt");
                throw new AssertionError("episode with no download link must not use the next episode's subtitle");
            } catch (IOException error) {
                check(error.getMessage().equals("Episode 3 download link not found.") && downloads.get() == 0,
                        "stop at the next episode marker");
            }
            String selected = subtitles.send(device, base + "/series", base, "S2E04", 9, "srt");
            check(selected.equals("subs/part 2.srt") && uploaded.get().equals("second"), "clamp subtitle index and upload selected content");
            check(notified.get().equals("do=refresh&type=subtitle&path=" + base + "/sub/subs%2Fpart%202.srt"), "FongMi refresh uses uploaded URL");
            new Subtitles(cache, null).send(device, base + "/series", base, "S2E04", 2, "srt");
            check(downloads.get() == 1, "archive cache persists across instances");
            byte[] config = "subscription config".getBytes(StandardCharsets.UTF_8);
            Files.write(cache, config);
            new Subtitles(cache, cache).send(device, base + "/series", base, "S2E04", 2, "srt");
            check(java.util.Arrays.equals(Files.readAllBytes(cache), config), "subtitle caching must not overwrite the subscription config");
        } finally {
            server.stop(0);
            Files.deleteIfExists(cache);
            Files.deleteIfExists(directory);
        }
        System.out.println("OKTV subtitle search, cache, upload and refresh checks passed");
    }

    private static byte[] archive() throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(data)) {
            for (String name : new String[]{"first.srt", "ignore.ass", "subs/part 2.srt"}) {
                zip.putNextEntry(new ZipEntry(name));
                zip.write((name.startsWith("subs/") ? "second" : "other").getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return data.toByteArray();
    }

    private static void send(HttpExchange exchange, byte[] bytes) throws IOException {
        try (HttpExchange request = exchange) {
            request.sendResponseHeaders(200, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length != 0) request.getResponseBody().write(bytes);
        }
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
