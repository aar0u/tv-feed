package io.github.tvfeed;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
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
        Path dumpDirectory = Files.createDirectory(directory.resolve("dumps"));
        Path stale = Files.createFile(dumpDirectory.resolve("dump-00000000-0000-0000-0000-000000000000.bin"));
        Path interrupted = Files.createFile(dumpDirectory.resolve(".tvfeed-interrupted.tmp"));
        Path unrelated = Files.createFile(dumpDirectory.resolve("keep.txt"));
        InetSocketAddress loopback = new InetSocketAddress(FeedServer.LOOPBACK, 0);
        HttpServer server = HttpServer.create(loopback, 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        String series = base + "/series?lang=zh&sort=1";
        byte[] archive = archive();
        AtomicInteger downloads = new AtomicInteger();
        AtomicReference<URL> notified = new AtomicReference<>();
        server.createContext("/render", exchange -> {
            JSONObject body = requestBody(exchange);
            check(body.getString("url").equals(series), "render keeps the original query string");
            check(body.getString("waitFor").equals("span[itemprop=\"episodeNumber\"]"), "render waits for an episode marker");
            String html = "<div id=\"season-1\"><span itemprop=\"episodeNumber\">04</span><a href=\"/download/wrong\">"
                    + "<div id=\"season-2\"><span itemprop=\"episodeNumber\">3</span>"
                    + "<span itemprop=\"episodeNumber\">004</span><a href=\"/download/season2?a=1&amp;b=2\">";
            send(exchange, html.getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/download", exchange -> {
            JSONObject body = requestBody(exchange);
            check(body.getString("url").equals(base + "/download/season2?a=1&b=2"), "download keeps all query parameters");
            check(!body.has("waitFor"), "download does not wait for an HTML selector");
            downloads.incrementAndGet();
            send(exchange, archive);
        });
        server.createContext("/action", exchange -> {
            String query = URLDecoder.decode(exchange.getRequestURI().getRawQuery(), "UTF-8");
            String prefix = "do=refresh&type=subtitle&path=";
            check(query.startsWith(prefix), "device refresh request");
            notified.set(new URL(query.substring(prefix.length())));
            send(exchange, new byte[0]);
        });
        server.start();
        Dumps dumps = new Dumps(dumpDirectory);
        try (FeedServer feed = new FeedServer(loopback, null, dumps)) {
            Thread listener = new Thread(() -> {
                try { feed.serve(); } catch (IOException error) { throw new AssertionError(error); }
            });
            listener.setDaemon(true);
            listener.start();
            URL device = new URL(base);
            URL origin = new URL("http", FeedServer.LOOPBACK, feed.port(), "/");
            Subtitles subtitles = new Subtitles(cache, null, dumps);
            try {
                subtitles.send(device, origin, series, base, "S2E03", 1, "srt");
                throw new AssertionError("episode with no download link must not use the next episode's subtitle");
            } catch (IOException error) {
                check(error.getMessage().equals("Episode 3 download link not found.") && downloads.get() == 0,
                        "stop at the next episode marker");
            }
            String selected = subtitles.send(device, origin, series, base, "S2E04", 9, "srt");
            URL first = notified.get();
            check(selected.equals("subs/part 2.srt") && first.getPort() == feed.port()
                    && first.getPath().startsWith("/dump/") && first.getPath().endsWith("/subs%2Fpart%202.srt"),
                    "device receives a local dump with the selected file's extension");
            check(!Files.exists(stale) && !Files.exists(interrupted) && Files.exists(unrelated),
                    "first push clears only managed files from the previous run");
            Path firstFile = dumpDirectory.resolve("dump-" + first.getPath().split("/")[2] + ".bin");
            check(Files.size(firstFile) == "second".length(), "the dump is stored on disk");
            new Subtitles(cache, null, dumps).send(device, origin, series, base, "S2E04", 1, "srt");
            check(downloads.get() == 1, "archive cache persists across instances");
            check(readDump(notified.get(), 200).equals("other"), "the second push serves the new selection");
            subtitles.push(device, origin, "Local caption.SRT", "local file".getBytes(StandardCharsets.UTF_8));
            check(notified.get().getPath().endsWith("/Local%20caption.SRT") && readDump(notified.get(), 200).equals("local file"),
                    "local subtitle uses the same dump and refresh flow");
            check(readDump(new URL(first, "ignore.ass"), 200).equals("second"),
                    "an earlier dump is unchanged and served by ID, regardless of its URL filename");
            byte[] config = "subscription config".getBytes(StandardCharsets.UTF_8);
            Files.write(cache, config);
            new Subtitles(cache, cache, dumps).send(device, origin, series, base, "S2E04", 2, "srt");
            check(java.util.Arrays.equals(Files.readAllBytes(cache), config), "subtitle caching must not overwrite the subscription config");
            byte[] block = new byte[4 * 1024 * 1024];
            for (int i = 0; i < 4; i++) dumps.put(block, "application/octet-stream");
            readDump(first, 404);
            check(!Files.exists(firstFile), "eviction deletes the dump file");
        } finally {
            server.stop(0);
            Files.deleteIfExists(cache);
            try (DirectoryStream<Path> files = Files.newDirectoryStream(dumpDirectory)) {
                for (Path file : files) Files.deleteIfExists(file);
            }
            Files.deleteIfExists(dumpDirectory);
            Files.deleteIfExists(directory);
        }
        System.out.println("OKTV subtitle search, cache, local dump and refresh checks passed");
    }

    private static JSONObject requestBody(HttpExchange exchange) throws IOException {
        check(exchange.getRequestMethod().equals("POST") && exchange.getRequestURI().getRawQuery() == null,
                "Browser Fetch receives the target URL as POST JSON");
        return new JSONObject(new String(Configs.readBytes(exchange.getRequestBody()), StandardCharsets.UTF_8));
    }

    private static String readDump(URL url, int status) throws IOException {
        HttpURLConnection request = (HttpURLConnection) url.openConnection(java.net.Proxy.NO_PROXY);
        request.setReadTimeout(3_000);
        try {
            check(request.getResponseCode() == status, "dump response status");
            if (status != 200) return "";
            check("application/x-subrip".equals(request.getContentType()), "stored content type");
            try (InputStream input = request.getInputStream()) {
                return new String(Configs.readBytes(input), StandardCharsets.UTF_8);
            }
        } finally {
            request.disconnect();
        }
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
