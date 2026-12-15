package io.github.tvfeed;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URL;

final class UpstashHistory implements HistorySync.Store {
    private static final String CONFIG = "oktv:device_config";
    private static final String HISTORY = "oktv:device_history";
    private final URL endpoint;
    private final String token;

    static UpstashHistory fromJson(JSONObject json) throws IOException, JSONException {
        return new UpstashHistory(json.getString("upstashURL"), json.getString("upstashToken"));
    }

    private UpstashHistory(String url, String token) throws IOException {
        endpoint = new URL(url.trim());
        if (!endpoint.getProtocol().equals("https") || endpoint.getHost().isEmpty() || endpoint.getUserInfo() != null
                || endpoint.getQuery() != null || endpoint.getRef() != null || endpoint.getPort() == 0 || endpoint.getPort() > 65535
                || !(endpoint.getPath().isEmpty() || endpoint.getPath().equals("/")) || !token.matches("[!-~]+")) {
            throw new IOException("Invalid Upstash REST URL or token");
        }
        this.token = token;
    }

    JSONObject json() throws JSONException {
        return new JSONObject().put("upstashURL", endpoint.toString()).put("upstashToken", token);
    }

    @Override public HistorySync.Backup load(boolean withConfig) throws IOException, JSONException {
        if (!withConfig) return new HistorySync.Backup(null, targets(command("GET", HISTORY)));
        JSONArray result = (JSONArray) command("MGET", CONFIG, HISTORY);
        JSONObject config = result.isNull(0) ? null : new JSONObject(result.getString(0));
        return new HistorySync.Backup(config, targets(result.get(1)));
    }

    @Override public void save(HistorySync.Backup backup) throws IOException, JSONException {
        if (!"OK".equals(command("MSET", CONFIG, backup.config.toString(), HISTORY, backup.targets.toString()))) {
            throw new IOException();
        }
    }

    String get(String key) throws IOException, JSONException {
        Object result = command("GET", key);
        return result == JSONObject.NULL ? null : (String) result;
    }

    void set(String key, String value) throws IOException, JSONException {
        if (!"OK".equals(command("SET", key, value))) throw new IOException();
    }

    private Object command(String... args) throws IOException, JSONException {
        JSONArray request = new JSONArray();
        for (String arg : args) request.put(arg);
        String response = HistorySync.post(endpoint, "application/json", request.toString(), token);
        return new JSONObject(response).get("result");
    }

    private static JSONArray targets(Object value) throws JSONException {
        return value == JSONObject.NULL ? null : new JSONArray((String) value);
    }
}
