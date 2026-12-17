package io.github.tvfeed;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

final class Dumps implements FeedServer.Routes {
    private static final String PREFIX = "/dump/";
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final int MAX_ENTRIES = 64;
    private static final Pattern CACHE_FILE = Pattern.compile("dump-[0-9a-f-]{36}\\.bin");
    private static final byte[] NOT_FOUND = "Not found".getBytes(StandardCharsets.UTF_8);
    private final Path directory;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private boolean initialized;
    private int bytes;

    Dumps(Path directory) {
        this.directory = directory;
    }

    synchronized String put(byte[] contents, String type) throws IOException {
        if (contents.length > MAX_BYTES) throw new IOException("Dump exceeds the cache size limit.");
        prepare();
        Iterator<Entry> oldest = entries.values().iterator();
        while (bytes + contents.length > MAX_BYTES || entries.size() >= MAX_ENTRIES) {
            if (!oldest.hasNext()) throw new IOException("Dump cache is busy.");
            Entry entry = oldest.next();
            if (entry.readers != 0) continue;
            Files.deleteIfExists(entry.file);
            bytes -= entry.length;
            oldest.remove();
        }
        String id = UUID.randomUUID().toString();
        Path file = directory.resolve("dump-" + id + ".bin");
        AtomicFiles.replace(file, contents);
        entries.put(id, new Entry(file, contents.length, type));
        bytes += contents.length;
        return PREFIX + id;
    }

    private void prepare() throws IOException {
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid dump cache directory.");
        if (initialized) return;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
            for (Path file : files) {
                if ((CACHE_FILE.matcher(file.getFileName().toString()).matches() || AtomicFiles.isTemporaryFile(file))
                        && !Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(file);
            }
        }
        initialized = true;
    }

    @Override public boolean background(String target) {
        return target.startsWith(PREFIX);
    }

    @Override public boolean handle(Socket socket, BufferedInputStream input, String method, String target,
                                    Map<String, String> headers, long deadline) throws IOException {
        if (!background(target)) return false;
        if (!method.equals("GET")) {
            FeedServer.respond(socket.getOutputStream(), "405 Method Not Allowed", "text/plain", new byte[0]);
            return true;
        }
        int end = target.indexOf('/', PREFIX.length());
        String id = end < 0 ? "" : target.substring(PREFIX.length(), end);
        Entry entry = end < 0 ? null : acquire(id);
        if (entry == null) {
            notFound(socket);
            return true;
        }
        try {
            InputStream data;
            try {
                data = Files.newInputStream(entry.file);
            } catch (NoSuchFileException error) {
                notFound(socket);
                return true;
            }
            try (InputStream file = data) {
                FeedServer.respond(socket.getOutputStream(), "200 OK", entry.type, entry.length, file);
                FeedLog.info("Dump served " + PREFIX + id + " peer=" + socket.getInetAddress().getHostAddress()
                        + " status=200 bytes=" + entry.length);
            }
        } finally {
            release(entry);
        }
        return true;
    }

    private static void notFound(Socket socket) throws IOException {
        FeedLog.warn("Dump not found peer=" + socket.getInetAddress().getHostAddress() + " status=404");
        FeedServer.respond(socket.getOutputStream(), "404 Not Found", "text/plain", NOT_FOUND);
    }

    private synchronized Entry acquire(String id) {
        Entry entry = entries.get(id);
        if (entry != null) entry.readers++;
        return entry;
    }

    private synchronized void release(Entry entry) {
        entry.readers--;
    }

    private static final class Entry {
        final Path file;
        final int length;
        final String type;
        int readers;

        Entry(Path file, int length, String type) {
            this.file = file;
            this.length = length;
            this.type = type;
        }
    }
}
