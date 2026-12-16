package io.github.tvfeed;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

final class DeviceDiscovery {
    static final int PORT = 9978;
    private static final int TIMEOUT_MS = 750;
    private static final int MAX_DEVICE = 4096;

    static Map<String, String> scan(InetAddress address) throws InterruptedException, ExecutionException {
        Map<String, String> devices = new LinkedHashMap<>();
        List<String> hosts = hosts(address);
        if (hosts.isEmpty()) return devices;
        List<Callable<String>> requests = new ArrayList<>(hosts.size());
        for (String host : hosts) requests.add(() -> probe(host));
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(32, requests.size()));
        try {
            List<Future<String>> results = pool.invokeAll(requests, 8, TimeUnit.SECONDS);
            for (int i = 0; i < results.size(); i++) {
                Future<String> result = results.get(i);
                if (result.isCancelled()) continue;
                String name = result.get();
                if (name != null) devices.put(hosts.get(i), name);
            }
            return devices;
        } finally {
            pool.shutdownNow();
        }
    }

    static List<String> hosts(InetAddress address) {
        List<String> hosts = new ArrayList<>();
        if (address == null) return hosts;
        if (address.isLoopbackAddress()) {
            hosts.add(FeedServer.LOOPBACK);
        } else if (LanAddress.isPrivateIpv4(address)) {
            String host = address.getHostAddress();
            String prefix = host.substring(0, host.lastIndexOf('.') + 1);
            for (int i = 1; i <= 254; i++) hosts.add(prefix + i);
        }
        return hosts;
    }

    private static String probe(String host) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL("http", host, PORT, "/device").openConnection(Proxy.NO_PROXY);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(TIMEOUT_MS);
            connection.setReadTimeout(TIMEOUT_MS);
            if (connection.getResponseCode() != 200) return null;
            try (InputStream input = connection.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
                byte[] buffer = new byte[1024];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (out.size() + count > MAX_DEVICE || System.nanoTime() - deadline >= 0) return null;
                    out.write(buffer, 0, count);
                }
                JSONObject device = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
                if (device.optString("uuid", "").trim().isEmpty()) return null;
                String name = device.optString("name", "").trim();
                return name.isEmpty() ? host : name;
            }
        } catch (IOException | JSONException ignored) {
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private DeviceDiscovery() {}
}
