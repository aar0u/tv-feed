package io.github.tvfeed;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

public final class Main {
    public static void main(String[] args) {
        if (args.length > 1 || (args.length == 1 && args[0].equals("--help"))) {
            System.out.println("Usage: java -jar tv-feed.jar [config.json]");
            if (args.length > 1) System.exit(2);
            return;
        }
        try {
            run(Paths.get(args.length == 1 ? args[0] : "config.json").toAbsolutePath());
        } catch (Exception error) {
            System.err.println("TV Feed could not start or listen (" + error.getClass().getSimpleName()
                    + "). Check the config file, listen address and history settings.");
            System.exit(1);
        }
    }

    private static void run(Path config) throws IOException, JSONException {
        JSONObject json = readConfig(config);
        String listen = json.has("listen") ? json.getString("listen") : null;
        int port = json.has("port") ? Integer.parseInt(json.get("port").toString()) : FeedServer.DEFAULT_PORT;
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Invalid port");
        InetAddress bind = LanAddress.bindAddress(listen);
        FileSources settings = new FileSources(config, sources(json));
        Path cache = config.resolveSibling(config.getFileName() + ".cache");
        Subscription feed = new Subscription(settings::read, new GitHubAssets(Main::asset), cache, System.err::println);
        Path runtime = config.resolveSibling("runtime.json");
        if (AtomicFiles.sameFile(runtime, config)) runtime = config.resolveSibling("history-runtime.json");
        HistoryWeb history = new HistoryWeb(Main::asset, runtime, config);
        try (FeedServer server = new FeedServer(new InetSocketAddress(bind, port), feed, history)) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> close(server), "TvFeedShutdown"));
            String address = bind.getHostAddress();
            String host = address.indexOf(':') >= 0 ? "[" + address + "]" : address;
            System.out.println("TV Feed listening at http://" + host + ":" + server.port() + "/");
            if (bind.isAnyLocalAddress()) {
                System.out.println("Use this machine's LAN IP instead of the wildcard address in FongMi.");
            }
            if (!bind.isLoopbackAddress()) System.out.println("Expose the server only to a trusted LAN.");
            server.serve();
        }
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
