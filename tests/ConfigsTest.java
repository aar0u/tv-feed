package io.github.tvfeed;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

public final class ConfigsTest {
    public static void main(String[] args) throws Exception {
        check(Configs.normalizeUrl(" https://例子.example/a?c=1 ")
                .equals("https://xn--fsqu00a.example/a?c=1"), "internationalized hostname");
        for (String invalid : new String[]{"file:///local.json", "https://user@host.example/", "http://x\ny/"}) {
            try {
                Configs.normalizeUrl(invalid);
                throw new AssertionError("Invalid URL accepted");
            } catch (IllegalArgumentException expected) {
            }
        }

        String[] defaults = Configs.defaults(("{\"primary\":\" http://one.example/ \","
                + "\"secondary\":\"https://例子.example/\"}").getBytes(StandardCharsets.UTF_8));
        check(defaults[0].equals("http://one.example/") && defaults[1].equals("https://例子.example/"),
                "defaults use editable URLs");
        try {
            Configs.defaults("{\"primary\":\"http://one.example/\",\"secondary\":\"file:///feed\"}"
                    .getBytes(StandardCharsets.UTF_8));
            throw new AssertionError("Invalid default URL accepted");
        } catch (IllegalArgumentException expected) {
        }

        String first = "// upstream comment\n{\"ads\":[\"example.org\"],\"sites\":["
                + "{\"key\":\"shared\",\"name\":\"Primary\",\"api\":\"./one.js\"},"
                + "{\"key\":\"ignored\",\"name\":\"Drop this\"}]}";
        String second = "{\"spider\":\"../main.jar;md5;abc\",\"sites\":["
                + "{\"key\":\"shared\",\"name\":\"Series duplicate\"},"
                + "{\"key\":\"series\",\"name\":\"Series\"},"
                + "{\"key\":\"custom\",\"name\":\"Series custom\",\"jar\":\"/custom.jar\"},"
                + "{\"key\":\"film\",\"name\":\"Film\"}]}";
        JSONObject primary = Configs.decode(first);
        JSONObject secondary = Configs.decode("abcdef12**" + Base64.getEncoder()
                .encodeToString(second.getBytes(StandardCharsets.UTF_8)));
        Configs.resolveRelativeUrls(primary, new URL("https://one.example/config/feed.json"));
        Configs.resolveRelativeUrls(secondary, new URL("https://two.example/path/feed.json"));
        JSONArray noLocal = new JSONArray();
        check(secondary.getJSONArray("sites").getJSONObject(2).getString("jar")
                .equals("https://two.example/custom.jar"), "relative site JAR");
        JSONObject merged = SiteRules.merge(primary, secondary, noLocal, "Series， Show", "Drop");
        JSONArray sites = merged.getJSONArray("sites");
        check(sites.length() == 4, "editable filters preserve the original duplicate behavior");
        check(sites.getJSONObject(0).getString("api").equals("https://one.example/config/one.js"), "primary relative URL");
        check(sites.getJSONObject(1).getString("jar").equals("https://two.example/main.jar;md5;abc"), "secondary default JAR");
        check(merged.has("ads") && !merged.has("spider"), "primary metadata; no JAR required");
        check(SiteRules.merge(Configs.decode(first), Configs.decode(second), noLocal, " ,， ", "")
                .getJSONArray("sites").length() == 6, "blank means no name filtering");
        check(SiteRules.merge(Configs.decode(first), Configs.decode(second), noLocal, "No match", "")
                .getJSONArray("sites").length() == 2, "secondary filter can select nothing");
        String[] filters = SiteRules.filterSettings(new String[0]);
        check(SiteRules.filterSettings(new String[]{"p", "s", "", ""})[0].isEmpty(), "blank filter stays blank");
        check(SiteRules.filterSettings(new String[]{"p", "s", "x", "y", "true"})[0].equals(filters[0]),
                "previous preset uses defaults");
        check(SiteRules.filterSettings(new String[]{"p", "s", "x", "y", "false"})[0].equals("x"),
                "previous custom filters are preserved");
        JSONArray local = testSiteRules(filters);
        String androidJson = "{\"sites\":[{\"api\":\".\\/js\\/9anime.js\"}],\"regex\":\"keep.\\/literal\","
                + "\"escaped\":\"" + "\\\\" + "\\/test\"}";
        String wire = new String(GitHubAssets.encodeSubscription(androidJson), StandardCharsets.UTF_8);
        check(new JSONObject(wire).similar(new JSONObject(androidJson)), "wire encoding preserves JSON values");
        JSONObject resolved = new JSONObject(wire.replace("./", "http://127.0.0.1:18788/"));
        check(resolved.getJSONArray("sites").getJSONObject(0).getString("api")
                .equals("http://127.0.0.1:18788/js/9anime.js"), "FongMi can expand the raw relative path");
        check(resolved.getString("regex").equals("keep./literal"), "FongMi does not rewrite unrelated text");
        if (args.length == 2) {
            JSONArray live = Configs.fetchMerged(Configs.normalizeUrl(args[0]), Configs.normalizeUrl(args[1]),
                    local, filters[0], filters[1]).getJSONArray("sites");
            check(live.length() > 0, "live site count");
            System.out.println("Live merged sites: " + live.length());
        }
        System.out.println("Config checks passed");
    }

    private static JSONArray testSiteRules(String[] filters) throws JSONException {
        JSONObject primary = new JSONObject().put("spider", "primary.jar").put("sites", new JSONArray()
                .put(site("ordinary", "普通", 1)).put(site("drop", "💓盘", 1))
                .put(site("Wexconfig", "配置", 0)).put(site("Wexwencai", "玩偶", 0))
                .put(site("WexkuihuatvGuard", "💓盘", 0)).put(site("WexZhaoPansoGuard", "盘", 1)));
        JSONObject secondary = new JSONObject().put("spider", "secondary.jar").put("sites", new JSONArray()
                .put(site("ignored", "电影", 1)).put(site("ordinary", "秒播", 1).put("jar", "overridden.jar"))
                .put(site("excluded", "🎠动漫", 1)).put(site("Wexwencai", "盘动漫", 0)));
        JSONArray local = new JSONArray().put(site("9anime", "9anime", 0).put("api", "./js/9anime.js"))
                .put(site("hongguo", "紅果", 1).put("api", "./js/hongguo.js"));
        JSONArray result = SiteRules.merge(primary, secondary, local, filters[0], filters[1]).getJSONArray("sites");
        String[] expected = {"Wexwencai", "WexkuihuatvGuard", "9anime", "hongguo", "Wexwencai",
                "ordinary", "ordinary", "Wexconfig", "WexZhaoPansoGuard"};
        check(result.length() == expected.length, "legacy site count");
        for (int i = 0; i < expected.length; i++) {
            check(result.getJSONObject(i).getString("key").equals(expected[i]), "legacy order at " + i);
        }
        check(result.getJSONObject(0).getInt("changeable") == 1, "legacy pinned site");
        JSONObject added = result.getJSONObject(5);
        check(added.getString("name").equals("[饭]秒播"), "legacy source label");
        check(added.getString("jar").equals("secondary.jar"), "legacy JAR override");
        check(added.getInt("originalChangeable") == 1 && added.getInt("changeable") == 0, "legacy flags");
        check(!result.getJSONObject(3).has("originalChangeable"), "local site unchanged");
        return local;
    }

    private static JSONObject site(String key, String name, int changeable) throws JSONException {
        return new JSONObject().put("key", key).put("name", name).put("changeable", changeable);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
