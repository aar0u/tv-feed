package io.github.tvfeed;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class SiteRules {
    private static final String DEFAULT_INCLUDE = "秒播,动漫,不卡";
    private static final String DEFAULT_EXCLUDE = "💓,🎠,盘,玩偶,配置";

    static String[] filterSettings(String[] saved) {
        // In 0.5.0 the optional fifth setting selected the original rules instead of the saved keywords.
        if (saved.length < 4 || (saved.length > 4 && !saved[4].equals("false"))) {
            return new String[]{DEFAULT_INCLUDE, DEFAULT_EXCLUDE};
        }
        return new String[]{saved[2], saved[3]};
    }

    static JSONObject merge(JSONObject primary, JSONObject secondary, JSONArray local, String include, String exclude)
            throws JSONException {
        List<String> excluded = keywords(exclude);
        List<JSONObject> main = filter(primary, false, Collections.emptyList(), excluded);
        List<JSONObject> added = filter(secondary, true, keywords(include), excluded);
        int split = Math.min(main.size(), 2);
        JSONArray result = new JSONArray();
        for (JSONObject site : main.subList(0, split)) result.put(site);
        for (int i = 0; i < local.length(); i++) result.put(local.getJSONObject(i));
        for (JSONObject site : added) result.put(site);
        for (JSONObject site : main.subList(split, main.size())) result.put(site);
        return primary.put("sites", result);
    }

    private static List<JSONObject> filter(JSONObject config, boolean secondary, List<String> include,
                                           List<String> exclude) throws JSONException {
        List<JSONObject> priority = new ArrayList<>();
        List<JSONObject> normal = new ArrayList<>();
        JSONArray sites = config.getJSONArray("sites");
        for (int i = 0; i < sites.length(); i++) {
            JSONObject site = sites.getJSONObject(i);
            String name = site.getString("name");
            String key = site.getString("key");
            if (!include.isEmpty() && !contains(name, include)) continue;
            boolean pin = key.equals("WexkuihuatvGuard") || key.equals("Wexwencai");
            boolean keep = pin || key.equals("WexZhaoPansoGuard") || key.equals("Wexconfig");
            if (!keep && contains(name, exclude)) continue;
            if (secondary) {
                site.put("name", "[饭]" + name);
                if (config.has("spider")) site.put("jar", config.get("spider"));
                else site.remove("jar");
            }
            if (site.has("changeable")) site.put("originalChangeable", site.get("changeable"));
            else site.remove("originalChangeable");
            site.put("changeable", pin ? 1 : 0);
            (pin ? priority : normal).add(site);
        }
        priority.addAll(normal);
        return priority;
    }

    private static List<String> keywords(String input) {
        List<String> terms = new ArrayList<>();
        for (String keyword : input.split("[,，]")) {
            String term = keyword.trim();
            if (!term.isEmpty()) terms.add(term);
        }
        return terms;
    }

    private static boolean contains(String text, List<String> terms) {
        for (String term : terms) if (text.contains(term)) return true;
        return false;
    }

    private SiteRules() {}
}
