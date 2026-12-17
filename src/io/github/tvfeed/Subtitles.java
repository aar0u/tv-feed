package io.github.tvfeed;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

final class Subtitles {
    private static final Pattern EPISODE = Pattern.compile("^(?:s?(\\d+)\\s*e\\s*|e?)(\\d+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SEASON = Pattern.compile("id=\"season-\\d+\"");
    private static final String EPISODE_NUMBER = "itemprop=\"episodeNumber\"";
    private static final Pattern DOWNLOAD_LINK = Pattern.compile("href=\"(/download/[^\"]+)\"");
    private static final int ARCHIVE_LIMIT = 16 * 1024 * 1024;
    static final int ENTRY_LIMIT = 4 * 1024 * 1024;
    private static final int INFLATED_LIMIT = 64 * 1024 * 1024;
    private final Path cache;
    private final Path subscriptionConfig;
    private final Dumps dumps;

    Subtitles(Path cache, Path subscriptionConfig, Dumps dumps) {
        this.cache = cache;
        this.subscriptionConfig = subscriptionConfig;
        this.dumps = dumps;
    }

    synchronized String send(URL device, URL feed, String searchUrl, String proxyHost, String episode, int index, String format) throws IOException {
        Matcher input = EPISODE.matcher(episode.trim());
        if (!input.matches()) throw new IOException("Invalid episode format.");
        if (!format.equals("srt") && !format.equals("ass")) throw new IOException("Subtitle format must be SRT or ASS.");
        URL search = httpUrl(searchUrl);
        URL proxy = httpUrl(proxyHost.contains("://") ? proxyHost : "http://" + proxyHost);
        String season = input.group(1), ep = input.group(2);
        byte[] key = cacheKey(search, proxy, season, ep);
        byte[] archive = cacheConflicts() ? null : cached(key);
        boolean downloaded = archive == null;
        FeedLog.info("Subtitle search device=" + device + " episode=" + FeedLog.label(episode.trim())
                + " index=" + index + " format=" + format + " zip=" + (downloaded ? "miss" : "hit"));
        if (downloaded) {
            String html = new String(fetch(proxy, "/render", search, ENTRY_LIMIT, "span[" + EPISODE_NUMBER + "]"), StandardCharsets.UTF_8);
            archive = fetch(proxy, "/download", downloadLink(search, html, season, ep), ARCHIVE_LIMIT, null);
            if (archive.length < 4 || archive[0] != 'P' || archive[1] != 'K') throw new IOException("Downloaded subtitle is not a ZIP archive.");
        }
        Entry subtitle = select(archive, format, index);
        if (downloaded && !cacheConflicts()) AtomicFiles.replace(cache, key, archive);
        push(device, feed, subtitle.name, subtitle.content);
        return subtitle.name;
    }

    void push(URL device, URL feed, String filename, byte[] contents) throws IOException {
        String type = contentType(filename);
        if (type == null) throw new IOException("Subtitle format must be SRT or ASS.");
        String file = encode(filename).replace("+", "%20");
        String dump = dumps.put(contents, type);
        URL download = new URL(feed, dump + "/" + file);
        FeedLog.info("Subtitle stored " + dump + " file=" + FeedLog.label(filename) + " bytes=" + contents.length
                + " notifying=" + device);
        request("device refresh", new URL(device, "/action?do=refresh&type=subtitle&path=" + encode(download.toExternalForm())), null, 0);
    }

    static String contentType(String filename) {
        String name = filename.toLowerCase(Locale.ROOT);
        if (name.endsWith(".srt")) return "application/x-subrip";
        if (name.endsWith(".ass")) return "text/x-ssa";
        return null;
    }

    private static URL downloadLink(URL search, String html, String season, String episode) throws IOException {
        if (season != null) {
            int start = html.indexOf("id=\"season-" + season + "\"");
            if (start < 0) throw new IOException("Season " + season + " not found.");
            Matcher next = SEASON.matcher(html);
            html = html.substring(start, next.find(start + 1) ? next.start() : html.length());
        }
        String ep = episode.replaceFirst("^0+(?!$)", "");
        Matcher marker = Pattern.compile(EPISODE_NUMBER + "[^>]*>\\s*0*" + Pattern.quote(ep)
                + "\\s*</span>").matcher(html);
        if (marker.find()) {
            int next = html.indexOf(EPISODE_NUMBER, marker.end());
            Matcher link = DOWNLOAD_LINK.matcher(html).region(marker.end(), next < 0 ? html.length() : next);
            if (link.find()) return new URL(search, link.group(1).replace("&amp;", "&"));
        }
        throw new IOException("Episode " + ep + " download link not found.");
    }

    private static final class Entry {
        final String name;
        final byte[] content;

        Entry(String name, byte[] content) {
            this.name = name;
            this.content = content;
        }
    }

    private static Entry select(byte[] archive, String format, int index) throws IOException {
        Entry selected = null;
        int remaining = INFLATED_LIMIT;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                boolean match = !entry.isDirectory() && entry.getName().toLowerCase(Locale.ROOT).endsWith("." + format);
                ByteArrayOutputStream content = match ? new ByteArrayOutputStream() : null;
                int size = copy(zip, content, Math.min(remaining, match ? ENTRY_LIMIT : INFLATED_LIMIT));
                remaining -= size;
                if (match) {
                    selected = new Entry(entry.getName(), content.toByteArray());
                    if (--index <= 0) return selected;
                }
            }
        }
        if (selected == null) throw new IOException("ZIP contains no " + format + " subtitle.");
        return selected;
    }

    private boolean cacheConflicts() throws IOException {
        return subscriptionConfig != null && AtomicFiles.sameFile(cache, subscriptionConfig);
    }

    private byte[] cached(byte[] key) throws IOException {
        if (!Files.isRegularFile(cache) || Files.size(cache) > ARCHIVE_LIMIT + key.length) return null;
        try (InputStream input = Files.newInputStream(cache)) {
            for (byte b : key) if (input.read() != (b & 255)) return null;
            ByteArrayOutputStream archive = new ByteArrayOutputStream();
            copy(input, archive, ARCHIVE_LIMIT);
            return archive.toByteArray();
        }
    }

    private static byte[] cacheKey(URL search, URL proxy, String season, String ep) {
        try {
            String key = search.toExternalForm() + "\n" + proxy.toExternalForm() + "\n" + season + "\n" + ep;
            return MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException error) {
            throw new AssertionError(error);
        }
    }

    private static URL httpUrl(String value) throws IOException {
        URL url = new URL(value);
        if (!(url.getProtocol().equals("http") || url.getProtocol().equals("https")) || url.getHost().isEmpty()
                || url.getUserInfo() != null || url.getRef() != null) throw new IOException("Invalid subtitle URL.");
        return url;
    }

    private static byte[] fetch(URL proxy, String path, URL target, int limit, String waitFor) throws IOException {
        if (proxy.getQuery() != null) throw new IOException("Invalid Browser Fetch address.");
        URL endpoint = new URL(proxy.toExternalForm().replaceFirst("/+$", "") + path);
        JSONObject body = new JSONObject();
        try {
            body.put("url", target.toExternalForm());
            if (waitFor != null) body.put("waitFor", waitFor);
        } catch (JSONException error) {
            throw new IOException("Could not encode the Browser Fetch request.", error);
        }
        return request("Browser Fetch " + path, endpoint, body.toString().getBytes(StandardCharsets.UTF_8), limit);
    }

    private static String encode(String value) throws IOException {
        return URLEncoder.encode(value, "UTF-8");
    }

    private static byte[] request(String action, URL url, byte[] body, int limit) throws IOException {
        long start = System.nanoTime();
        FeedLog.info("Subtitle " + action + " started");
        HttpURLConnection connection = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        int status = 0;
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(body == null ? 8_000 : 45_000);
            if (body != null) {
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setFixedLengthStreamingMode(body.length);
                try (OutputStream out = connection.getOutputStream()) { out.write(body); }
            }
            status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw new IOException("Subtitle request failed (HTTP " + status + ").");
            if (limit == 0) {
                FeedLog.info("Subtitle " + action + " accepted status=" + status + " elapsed=" + FeedLog.elapsed(start));
                return new byte[0];
            }
            try (InputStream in = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                copy(in, out, limit);
                FeedLog.info("Subtitle " + action + " finished status=" + status + " bytes=" + out.size()
                        + " elapsed=" + FeedLog.elapsed(start));
                return out.toByteArray();
            }
        } catch (IOException error) {
            FeedLog.warn("Subtitle " + action + " failed reason=" + error.getClass().getSimpleName()
                    + (status > 0 ? " status=" + status : "") + " elapsed=" + FeedLog.elapsed(start));
            throw error;
        } finally {
            connection.disconnect();
        }
    }

    private static int copy(InputStream input, OutputStream output, int limit) throws IOException {
        int size = 0;
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            size += count;
            if (size > limit) throw new IOException("Subtitle data exceeds size limit.");
            if (output != null) output.write(buffer, 0, count);
        }
        return size;
    }
}
