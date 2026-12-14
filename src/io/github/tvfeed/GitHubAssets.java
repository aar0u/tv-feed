package io.github.tvfeed;

import org.json.JSONArray;
import org.json.JSONException;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class GitHubAssets {
    private static final String GITHUB = "https://raw.githubusercontent.com/aar0u/";
    private static final String SPIDERS = GITHUB + "CatVodSpiderJS/main/";
    private static final int NETWORK_TIMEOUT_MS = 1_200;
    private static final int WAIT_MS = 2_000;
    private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(30);

    enum Asset {
        DEFAULTS("defaults.json", GITHUB + "tv-feed/main/defaults.json"),
        SITES("sites.json", SPIDERS + "proxy/src/config/sites.json"),
        NINE_ANIME("js/9anime.js", SPIDERS + "js/9anime.js"),
        HONGGUO("js/hongguo.js", SPIDERS + "js/hongguo.js"),
        HONGGUO_GZIP("js/hongguo_gzip.js", SPIDERS + "js/hongguo_gzip.js");

        final String path;
        final String url;

        Asset(String path, String url) {
            this.path = path;
            this.url = url;
        }

        static Asset script(String requestPath) {
            if (!requestPath.startsWith("/js/")) return null;
            String path = requestPath.substring(1);
            for (Asset asset : values()) {
                if (path.equals(asset.path)) return asset;
            }
            return null;
        }
    }

    interface Bundled {
        InputStream open(String path) throws IOException;
    }

    interface Decode<T> {
        T parse(byte[] data) throws JSONException;
    }

    private final Bundled bundled;
    private long retryAt = System.nanoTime();
    private volatile boolean downloading;

    GitHubAssets(Bundled bundled) {
        this.bundled = bundled;
    }

    byte[] read(Asset asset) throws IOException {
        byte[] data = remote(new URL(asset.url));
        return data == null ? readBundled(asset.path) : data;
    }

    <T> T read(Asset asset, Decode<T> decode) throws IOException, JSONException {
        return read(asset.path, new URL(asset.url), decode);
    }

    <T> T read(String path, URL url, Decode<T> decode) throws IOException, JSONException {
        byte[] data = remote(url);
        if (data != null) {
            try {
                return decode.parse(data);
            } catch (JSONException | IllegalArgumentException ignored) {
            }
        }
        return decode.parse(readBundled(path));
    }

    static JSONArray sites(byte[] data) throws JSONException {
        JSONArray sites = new JSONArray(new String(data, StandardCharsets.UTF_8));
        for (int i = 0; i < sites.length(); i++) {
            String path = sites.getJSONObject(i).getString("api");
            if (path.startsWith("./js/") && Asset.script(path.substring(1)) == null) {
                throw new JSONException("Unknown local script in sites.json");
            }
        }
        return sites;
    }

    static byte[] encodeSubscription(String json) {
        // FongMi resolves ./ paths before parsing JSON; leave unrelated slash escapes intact.
        if (json.contains(".\\/js\\/")) {
            for (Asset asset : Asset.values()) {
                if (!asset.path.startsWith("js/")) continue;
                String api = "\"api\":\"./" + asset.path + "\"";
                json = json.replace(api.replace("/", "\\/"), api);
            }
        }
        return json.getBytes(StandardCharsets.UTF_8);
    }

    private byte[] remote(URL url) throws IOException {
        if (downloading || System.nanoTime() - retryAt < 0) return null;
        downloading = true;
        FutureTask<byte[]> attempt = new FutureTask<>(() -> {
            try {
                return download(url);
            } finally {
                // A timed-out caller can fall back while DNS or a read is still in progress.
                downloading = false;
            }
        });
        Thread worker = new Thread(attempt, "TvFeedGitHub");
        worker.setDaemon(true);
        worker.start();
        try {
            return attempt.get(WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException | ExecutionException error) {
            retryAt = System.nanoTime() + RETRY_NANOS;
            return null;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while loading asset", error);
        }
    }

    private byte[] readBundled(String path) throws IOException {
        try (InputStream input = bundled.open(path)) {
            return Configs.readBytes(input);
        }
    }

    private static byte[] download(URL url) throws IOException {
        HttpURLConnection request = (HttpURLConnection) url.openConnection();
        request.setInstanceFollowRedirects(false);
        request.setConnectTimeout(NETWORK_TIMEOUT_MS);
        request.setReadTimeout(NETWORK_TIMEOUT_MS);
        try {
            if (request.getResponseCode() != 200) return null;
            String type = request.getContentType();
            if (type != null && type.toLowerCase(Locale.ROOT).startsWith("text/html")) return null;
            try (InputStream input = request.getInputStream()) {
                byte[] data = Configs.readBytes(input);
                return data.length == 0 ? null : data;
            }
        } finally {
            request.disconnect();
        }
    }
}
