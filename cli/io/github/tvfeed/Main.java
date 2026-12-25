package io.github.tvfeed;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;

public final class Main {
    public static void main(String[] args) {
        if (args.length > 1 || (args.length == 1 && args[0].equals("--help"))) {
            System.out.println("Usage: java -jar tv-feed.jar [config.json]");
            if (args.length > 1) System.exit(2);
            return;
        }
        String logFormat = "java.util.logging.SimpleFormatter.format";
        if (System.getProperty(logFormat) == null && System.getProperty("java.util.logging.config.file") == null
                && System.getProperty("java.util.logging.config.class") == null) {
            System.setProperty(logFormat, "%1$tF %1$tT %4$s %5$s%6$s%n");
        }
        try {
            boolean useDefaults = args.length == 0;
            run(Paths.get(useDefaults ? "config.json" : args[0]).toAbsolutePath(), useDefaults);
        } catch (Exception error) {
            System.err.println("TV Feed could not start or listen (" + error.getClass().getSimpleName()
                    + "). Check the config file, listen address and history settings.");
            System.exit(1);
        }
    }

    private static void run(Path config, boolean useDefaults) throws IOException, JSONException {
        GitHubAssets assets = new GitHubAssets(Main::asset, config.getParent());
        JSONObject json = initialConfig(config, useDefaults, assets);
        String listen = json.has("listen") ? json.getString("listen") : null;
        int port = json.has("port") ? Integer.parseInt(json.get("port").toString()) : FeedServer.DEFAULT_PORT;
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid port");
        InetAddress bind = LanAddress.resolve(listen);
        FileSources settings = new FileSources(config, sources(json));
        Path cache = config.resolveSibling(config.getFileName() + ".cache");
        Subscription feed = new Subscription(settings::read, assets, cache);
        Path runtime = config.resolveSibling("runtime.json");
        if (AtomicFiles.sameFile(runtime, config)) runtime = config.resolveSibling("history-runtime.json");
        HistoryWeb history = new HistoryWeb(Main::asset, runtime, config,
                config.resolveSibling(config.getFileName() + ".dumps"));
        try (FeedServer server = new FeedServer(new InetSocketAddress(bind, port), feed, history)) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> close(server), "TvFeedShutdown"));
            String base = FeedServer.url(bind, server.port());
            System.out.printf("Feed:     %s%nWeb:      %shistory%n", base, base);
            if (server.hasLoopbackAlias()) {
                System.out.println("Loopback: " + FeedServer.url(LanAddress.LOOPBACK_ADDRESS, server.port()));
            }
            if (bind.isAnyLocalAddress()) {
                System.out.println("Use this machine's LAN IP instead of the wildcard address.");
            }
            if (!bind.isLoopbackAddress()) System.out.println("Expose the server only to a trusted LAN.");
            server.serve();
        }
    }

    private static JSONObject initialConfig(Path path, boolean useDefaults, GitHubAssets assets) throws IOException, JSONException {
        try {
            return readConfig(path);
        } catch (NoSuchFileException error) {
            if (!useDefaults) throw error;
        }
        String[] defaults = assets.read(GitHubAssets.Asset.DEFAULTS, Configs::defaults);
        JSONObject config = new JSONObject().put("primary", defaults[0]).put("secondary", defaults[1]);
        try {
            Files.write(path, (config.toString(2) + "\n").getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE_NEW);
        } catch (FileAlreadyExistsException error) {
            return readConfig(path);
        }
        System.out.println("Created " + path);
        return config;
    }

    private static JSONObject readConfig(Path path) throws IOException, JSONException {
        try (InputStream input = Files.newInputStream(path)) {
            return new JSONObject(new String(Configs.readBytes(input), StandardCharsets.UTF_8));
        }
    }

    private static String sources(JSONObject config) throws JSONException {
        return String.join("\n", Configs.normalizeUrl(config.getString("primary")),
                Configs.normalizeUrl(config.getString("secondary")),
                Configs.normalizeKeywords(config.has("include") ? config.getString("include") : SiteRules.DEFAULT_INCLUDE),
                Configs.normalizeKeywords(config.has("exclude") ? config.getString("exclude") : SiteRules.DEFAULT_EXCLUDE));
    }

    private static InputStream asset(String path) throws IOException {
        InputStream input = Main.class.getResourceAsStream("/" + path);
        if (input == null) throw new FileNotFoundException(path);
        return input;
    }

    private static void close(FeedServer server) {
        try {
            server.close();
        } catch (IOException ignored) {
        }
    }

    private static final class FileSources {
        private final Path config;
        private String current;
        private boolean invalid;

        FileSources(Path config, String initial) {
            this.config = config;
            current = initial;
        }

        String read() {
            try {
                current = sources(readConfig(config));
                invalid = false;
            } catch (IOException | JSONException | IllegalArgumentException error) {
                if (!invalid) System.err.println("Config file could not be reloaded; keeping the last valid settings.");
                invalid = true;
            }
            return current;
        }
    }

    private Main() {}
}
