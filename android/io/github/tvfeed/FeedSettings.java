package io.github.tvfeed;

import android.content.Context;
import android.content.SharedPreferences;

final class FeedSettings {
    private static final String SOURCES = "sources";
    private static final String START_ON_BOOT = "enabled";
    private final SharedPreferences prefs;

    FeedSettings(Context context) {
        prefs = context.getSharedPreferences("service", Context.MODE_PRIVATE);
    }

    String sources() {
        return prefs.getString(SOURCES, "");
    }

    void saveSources(String sources) {
        prefs.edit().putString(SOURCES, sources).apply();
    }

    boolean startOnBoot() {
        return prefs.getBoolean(START_ON_BOOT, false);
    }

    void setStartOnBoot(boolean enabled) {
        prefs.edit().putBoolean(START_ON_BOOT, enabled).apply();
    }
}
