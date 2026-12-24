package io.github.tvfeed;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

final class Subscription {
    private static final long FRESH = TimeUnit.MINUTES.toNanos(5);
    private static final long RETRY = TimeUnit.SECONDS.toNanos(15);
    private static final int MAX_BYTES = 4 * 1_048_576;
    private static final Object CACHE_LOCK = new Object();

    private final Supplier<String> settings;
    private final GitHubAssets assets;
    private final Path cacheFile;
    private String activeSources = "";
    private byte[] cached;
    private long nextRefresh = System.nanoTime();

    Subscription(Supplier<String> settings, GitHubAssets assets, Path cacheFile) {
        this.settings = settings;
        this.assets = assets;
        this.cacheFile = cacheFile.toAbsolutePath();
    }

    synchronized byte[] config(BooleanSupplier stopped) {
        String sources = settings.get();
        if (!sources.equals(activeSources)) {
            activeSources = sources;
            nextRefresh = System.nanoTime();
            cached = sources.isEmpty() ? null : readCache(sources);
        }
        if (sources.isEmpty() || System.nanoTime() - nextRefresh < 0) {
            FeedLog.info("Subscription " + (sources.isEmpty() ? "not configured"
                    : cached == null ? "retry cooldown; no cache" : "using memory cache bytes=" + cached.length));
            return cached;
        }
        long cooldown = RETRY;
        try {
            String[] values = sources.split("\n", -1);
            JSONArray local = assets.read(GitHubAssets.Asset.SITES, GitHubAssets::sites);
            String[] filters = SiteRules.filterSettings(values);
            JSONObject config = Configs.fetchMerged(values[0], values[1], local, filters[0], filters[1]);
            byte[] data = GitHubAssets.encodeSubscription(config.toString());
            if (stopped.getAsBoolean()) return cached;
            if (data.length > MAX_BYTES) throw new IOException("Merged config too large");
            cached = data;
            cooldown = FRESH;
            writeCache(sources, data, stopped);
            FeedLog.info("Subscription refreshed bytes=" + data.length);
        } catch (Exception error) {
            FeedLog.warn("Subscription " + (cooldown == FRESH ? "cache write failed; serving fresh data"
                    : cached == null ? "refresh failed; no cache" : "refresh failed; serving cached data")
                    + " reason=" + error.getClass().getSimpleName());
        } finally {
            nextRefresh = System.nanoTime() + cooldown;
        }
        return cached;
    }

    // Overlapping asset reads would skip GitHub and fall back to the bundled copy.
    synchronized byte[] script(GitHubAssets.Asset script) throws IOException {
        return assets.read(script);
    }

    private byte[] readCache(String sources) {
        byte[] data;
        synchronized (CACHE_LOCK) {
            try (DataInputStream input = new DataInputStream(Files.newInputStream(recoverCache()))) {
                if (!input.readUTF().equals(sources)) return null;
                int length = input.readInt();
                if (length < 1 || length > MAX_BYTES) throw new IOException("Invalid cache size");
                data = new byte[length];
                input.readFully(data);
            } catch (NoSuchFileException ignored) {
                return null;
            } catch (IOException error) {
                FeedLog.warn("Could not read cached config: " + error.getClass().getSimpleName());
                return null;
            }
        }
        FeedLog.info("Subscription loaded disk cache bytes=" + data.length);
        return GitHubAssets.encodeSubscription(new String(data, StandardCharsets.UTF_8));
    }

    private Path recoverCache() throws IOException {
        // Older Android versions of AtomicFile leave the previous good file at .bak.
        Path backup = cacheFile.resolveSibling(cacheFile.getFileName() + ".bak");
        if (Files.exists(backup)) {
            Files.move(backup, cacheFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
        return cacheFile;
    }

    private void writeCache(String sources, byte[] data, BooleanSupplier stopped) throws IOException {
        synchronized (CACHE_LOCK) {
            if (stopped.getAsBoolean()) return;
            Path temp = Files.createTempFile(cacheFile.getParent(), ".tv-feed-", ".tmp");
            try {
                try (FileOutputStream file = new FileOutputStream(temp.toFile());
                     DataOutputStream output = new DataOutputStream(file)) {
                    output.writeUTF(sources);
                    output.writeInt(data.length);
                    output.write(data);
                    output.flush();
                    file.getFD().sync();
                }
                Files.move(temp, cacheFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }
}
