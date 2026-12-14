package io.github.tvfeed;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.IDN;
import java.net.MalformedURLException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

final class Configs {
    private static final int LIMIT = 1_048_576;
    private static final Pattern BASE64 = Pattern.compile("[A-Za-z0-9]{8}\\*\\*([^\\r\\n]+)");
    private static final Pattern KEY = Pattern.compile("\\$#(.*?)#\\$");

    static String normalizeUrl(String input) {
        String value = input.trim();
        if (value.isEmpty() || value.length() > 2048 || value.matches("(?s).*[\\x00-\\x20\\x7f].*")) {
            throw new IllegalArgumentException("Enter a valid HTTP or HTTPS URL");
        }
        try {
            URL url = new URL(value);
            String protocol = url.getProtocol();
            String host = url.getHost();
            if ((!protocol.equals("http") && !protocol.equals("https")) || host.isEmpty()
                    || url.getUserInfo() != null || url.getRef() != null
                    || url.getPort() == 0 || url.getPort() > 65535) {
                throw new IllegalArgumentException("Enter a valid HTTP or HTTPS URL");
            }
            if (!host.startsWith("[")) host = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES);
            return new URL(protocol, host, url.getPort(), url.getFile()).toURI().toASCIIString();
        } catch (MalformedURLException | URISyntaxException error) {
            throw new IllegalArgumentException("Enter a valid HTTP or HTTPS URL");
        }
    }

    static JSONObject fetchMerged(String primary, String secondary, JSONArray local, boolean usePreset,
                                  String include, String exclude) throws Exception {
        JSONObject first = fetch(primary);
        JSONObject second = fetch(secondary);
        return usePreset ? SiteRules.merge(first, second, local) : merge(first, second, local, include, exclude);
    }

    private static JSONObject fetch(String url) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(4_000);
        connection.setReadTimeout(4_000);
        connection.setRequestProperty("User-Agent", "okhttp/5.0.0-alpha.14");
        try (InputStream input = connection.getInputStream()) {
            JSONObject config = decode(readText(input));
            resolveRelativeUrls(config, connection.getURL());
            return config;
        } finally {
            connection.disconnect();
        }
    }

    static String readText(InputStream input) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (data.size() + count > LIMIT) throw new IOException("Subscription too large");
            data.write(buffer, 0, count);
        }
        return new String(data.toByteArray(), StandardCharsets.UTF_8);
    }

    static JSONObject decode(String input) throws Exception {
        String text = input.replaceFirst("^\uFEFF", "").trim();
        if (!text.startsWith("{")) {
            Matcher base64 = BASE64.matcher(text);
            if (base64.find()) {
                text = new String(Base64.getDecoder().decode(base64.group(1).trim()), StandardCharsets.UTF_8).trim();
            }
            if (text.startsWith("2423")) {
                String envelope = new String(unhex(text), StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                Matcher key = KEY.matcher(envelope);
                int start = text.indexOf("2324");
                if (!key.find() || start < 0 || start + 4 > text.length() - 26) {
                    throw new IOException("Invalid subscription envelope");
                }
                Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
                cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(pad(key.group(1)), "AES"),
                        new IvParameterSpec(pad(envelope.substring(envelope.length() - 13))));
                text = new String(cipher.doFinal(unhex(text.substring(start + 4, text.length() - 26))),
                        StandardCharsets.UTF_8);
            }
        }
        return new JSONObject(text.replaceAll("(?m)^[ \\t]*//[^\\r\\n]*", ""));
    }

    private static byte[] pad(String value) {
        return (value + "0000000000000000").substring(0, 16).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] unhex(String value) throws IOException {
        if ((value.length() & 1) != 0) throw new IOException("Invalid hex length");
        byte[] bytes = new byte[value.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            int hi = Character.digit(value.charAt(i * 2), 16);
            int lo = Character.digit(value.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) throw new IOException("Invalid hex character");
            bytes[i] = (byte) (hi * 16 + lo);
        }
        return bytes;
    }

    static void resolveRelativeUrls(JSONObject config, URL base) throws Exception {
        resolveFields(config, base, "spider", "wallpaper", "logo");
        JSONArray sites = config.getJSONArray("sites");
        for (int i = 0; i < sites.length(); i++) {
            resolveFields(sites.getJSONObject(i), base, "api", "ext", "jar");
        }
    }

    private static void resolveFields(JSONObject object, URL base, String... fields) throws Exception {
        for (String field : fields) {
            Object raw = object.opt(field);
            if (!(raw instanceof String)) continue;
            String value = (String) raw;
            if (value.startsWith("./") || value.startsWith("../") || value.startsWith("/")) {
                object.put(field, new URL(base, value).toString());
            }
        }
    }

    static JSONObject merge(JSONObject primary, JSONObject secondary, JSONArray local, String include,
                            String exclude) throws JSONException {
        JSONArray merged = new JSONArray();
        Set<String> seen = new HashSet<>();
        List<String> excluded = keywords(exclude);
        append(merged, seen, primary.getJSONArray("sites"), "", Collections.emptyList(), excluded);
        append(merged, seen, local, "", Collections.emptyList(), Collections.emptyList());
        String secondaryJar = secondary.isNull("spider") ? "" : secondary.getString("spider");
        append(merged, seen, secondary.getJSONArray("sites"), secondaryJar, keywords(include), excluded);
        if (merged.length() == 0) throw new JSONException("No sites after filtering");
        return primary.put("sites", merged);
    }

    private static void append(JSONArray result, Set<String> seen, JSONArray sites, String fallbackJar,
                               List<String> include, List<String> exclude) throws JSONException {
        for (int i = 0; i < sites.length(); i++) {
            JSONObject site = sites.getJSONObject(i);
            String name = site.getString("name");
            if ((!include.isEmpty() && !contains(name, include)) || contains(name, exclude)) continue;
            if (!seen.add(site.getString("key"))) continue;
            if (!fallbackJar.isEmpty() && (site.isNull("jar") || site.getString("jar").isEmpty())) {
                site.put("jar", fallbackJar);
            }
            result.put(site);
        }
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

    private Configs() {}
}
