package io.github.tvfeed;

import java.util.logging.Logger;

final class FeedLog {
    private static final Logger LOG = Logger.getLogger("TvFeed");

    static void info(String message) {
        LOG.info(message);
    }

    static void warn(String message) {
        LOG.warning(message);
    }

    static String label(String value) {
        return value.substring(0, Math.min(160, value.length())).replaceAll("[\\p{C}\\p{Zl}\\p{Zp}]", "?");
    }

    private FeedLog() {}
}
