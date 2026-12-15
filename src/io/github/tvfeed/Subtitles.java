package io.github.tvfeed;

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
    private static final int ENTRY_LIMIT = 4 * 1024 * 1024;
    private static final int INFLATED_LIMIT = 64 * 1024 * 1024;
    private final Path cache;
    private final Path subscriptionConfig;

    Subtitles(Path cache, Path subscriptionConfig) {
        this.cache = cache;
        this.subscriptionConfig = subscriptionConfig;
    }

    synchronized String send(URL device, String searchUrl, String proxyHost, String episode, int index, String format) throws IOException {
        Matcher input = EPISODE.matcher(episode.trim());
        if (!input.matches()) throw new IOException("Invalid episode format.");
        if (!format.equals("srt") && !format.equals("ass")) throw new IOException("Subtitle format must be SRT or ASS.");
        URL search = httpUrl(searchUrl);
        URL proxy = httpUrl(proxyHost.contains("://") ? proxyHost : "http://" + proxyHost);
        String season = input.group(1), ep = input.group(2);
        byte[] key = cacheKey(search, proxy, season, ep);
        byte[] archive = cacheConflicts() ? null : cached(key);
        boolean downloaded = archive == null;
        if (downloaded) {
            String html = new String(request(proxied(proxy, search), null, null, ENTRY_LIMIT), StandardCharsets.UTF_8);
            archive = request(proxied(proxy, downloadLink(search, html, season, ep)), null, null, ARCHIVE_LIMIT);
            if (archive.length < 4 || archive[0] != 'P' || archive[1] != 'K') throw new IOException("Downloaded subtitle is not a ZIP archive.");
        }
        Entry subtitle = select(archive, format, index);
        if (downloaded && !cacheConflicts()) AtomicFiles.replace(cache, key, archive);
        String file = encode(subtitle.name).replace("+", "%20");
        URL upload = under(proxy, "/sub/" + file);
        request(upload, subtitle.content, file, 0);
        request(new URL(device, "/action?do=refresh&type=subtitle&path=" + encode(upload.toExternalForm())), null, null, 0);
        return subtitle.name;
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

    private static URL proxied(URL proxy, URL target) throws IOException {
        return under(proxy, "/url?url=" + encode(target.toExternalForm()) + "&raw=1");
    }

    private static URL under(URL proxy, String path) throws IOException {
        return new URL(proxy.toExternalForm().replaceFirst("/+$", "") + path);
    }

    private static String encode(String value) throws IOException {
        return URLEncoder.encode(value, "UTF-8");
    }

    private static byte[] request(URL url, byte[] content, String filename, int limit) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(8000);
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/91.0.4472.124 Safari/537.36");
            if (content != null) {
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(content.length);
                connection.setRequestProperty("Content-Type", "application/octet-stream");
                connection.setRequestProperty("X-File-Name", filename);
                try (OutputStream out = connection.getOutputStream()) { out.write(content); }
            }
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw new IOException("Subtitle request failed (HTTP " + status + ").");
            if (limit == 0) return new byte[0];
            try (InputStream in = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                copy(in, out, limit);
                return out.toByteArray();
            }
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
