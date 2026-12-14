package io.github.tvfeed;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

final class SiteRules {
    private static final String[] INCLUDE_SECONDARY = {"秒播", "动漫", "不卡"};
    private static final String[] EXCLUDE = {"💓", "🎠", "盘", "玩偶", "配置"};

    static JSONObject merge(JSONObject primary, JSONObject secondary, JSONArray local) throws JSONException {
        List<JSONObject> main = filter(primary, false);
        List<JSONObject> added = filter(secondary, true);
        int split = Math.min(main.size(), 2);
        JSONArray result = new JSONArray();
        for (JSONObject site : main.subList(0, split)) result.put(site);
        for (int i = 0; i < local.length(); i++) result.put(local.getJSONObject(i));
        for (JSONObject site : added) result.put(site);
        for (JSONObject site : main.subList(split, main.size())) result.put(site);
        return primary.put("sites", result);
    }

    private static List<JSONObject> filter(JSONObject config, boolean secondary) throws JSONException {
        List<JSONObject> priority = new ArrayList<>();
        List<JSONObject> normal = new ArrayList<>();
        JSONArray sites = config.getJSONArray("sites");
        for (int i = 0; i < sites.length(); i++) {
            JSONObject site = sites.getJSONObject(i);
            String name = site.getString("name");
            String key = site.getString("key");
            if (secondary && !contains(name, INCLUDE_SECONDARY)) continue;
            boolean pin = key.equals("WexkuihuatvGuard") || key.equals("Wexwencai");
            boolean keep = pin || key.equals("WexZhaoPansoGuard") || key.equals("Wexconfig");
            if (!keep && contains(name, EXCLUDE)) continue;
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

    private static boolean contains(String text, String[] terms) {
        for (String term : terms) if (text.contains(term)) return true;
        return false;
    }

    private SiteRules() {}
}
