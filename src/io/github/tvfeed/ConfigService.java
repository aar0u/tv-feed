package io.github.tvfeed;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.AtomicFile;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

public final class ConfigService extends Service {
    static final int PORT = 18788;
    static final String URL = "http://127.0.0.1:" + PORT + "/";
    static final String STATUS_CHANGED = "io.github.tvfeed.STATUS_CHANGED";

    enum Status { STOPPED, RUNNING, BIND_FAILED }

    private static Status status = Status.STOPPED;
    private static final String TAG = "TvFeed";
    private static final String CHANNEL = "subscription";
    private static final String JSON_TYPE = "application/json; charset=utf-8";
    private static final long FRESH = 5 * 60_000L;
    private static final long RETRY = 15_000L;
    private static final int MAX_CONFIG_BYTES = 4 * 1_048_576;
    // Android can start a replacement service before the old request thread has exited.
    private static final Object CACHE_LOCK = new Object();

    private final GitHubAssets assets = new GitHubAssets(path -> getAssets().open(path));
    private ServerSocket server;
    private volatile Socket client;
    private FeedSettings settings;
    private AtomicFile disk;
    private String activeSources = "";
    private byte[] cached;
    private long nextRefresh;

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "Subscription server",
                NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        startForeground(1, new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("TV Feed")
                .setContentText(URL)
                .setContentIntent(open)
                .setOngoing(true).build());
        if (server == null) {
            try {
                ServerSocket listener = new ServerSocket();
                server = listener;
                listener.setReuseAddress(true);
                listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 4);
                settings = new FeedSettings(this);
                disk = new AtomicFile(new File(getFilesDir(), "subscription-v4.cache"));
                new Thread(() -> serve(listener), TAG).start();
            } catch (IOException error) {
                Log.w(TAG, "Could not bind subscription port", error);
                updateStatus(Status.BIND_FAILED);
                stopSelf();
                return START_NOT_STICKY;
            }
        }
        updateStatus(Status.RUNNING);
        return START_STICKY;
    }

    static Status status() {
        return status;
    }

    private void updateStatus(Status now) {
        status = now;
        sendBroadcast(new Intent(STATUS_CHANGED).setPackage(getPackageName()));
    }

    private void serve(ServerSocket listener) {
        while (!listener.isClosed()) {
            try (Socket socket = listener.accept()) {
                client = socket;
                if (listener.isClosed()) return;
                socket.setSoTimeout(2_000);
                handle(socket, listener);
            } catch (IOException error) {
                if (!listener.isClosed()) Log.d(TAG, "Client disconnected or sent an invalid request");
            } finally {
                client = null;
            }
        }
    }

    private void handle(Socket socket, ServerSocket listener) throws IOException {
        BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        long deadline = SystemClock.elapsedRealtime() + 2_000;
        int size = 0;
        String[] request = null;
        while (size++ < 8192 && SystemClock.elapsedRealtime() < deadline) {
            int b = input.read();
            if (b < 0) return;
            if (b == '\n') {
                String text = new String(line.toByteArray(), StandardCharsets.US_ASCII).trim();
                if (request == null) request = text.split(" ", 3);
                else if (text.isEmpty()) break;
                line.reset();
            } else line.write(b);
        }
        OutputStream output = socket.getOutputStream();
        if (request == null || request.length != 3 || size > 8192 || SystemClock.elapsedRealtime() >= deadline) {
            respond(output, "400 Bad Request", "{}".getBytes(StandardCharsets.UTF_8));
        } else if (!request[0].equals("GET")) {
            respond(output, "405 Method Not Allowed", "{}".getBytes(StandardCharsets.UTF_8));
        } else {
            String path = request[1].split("\\?", 2)[0];
            GitHubAssets.Asset script = GitHubAssets.Asset.script(path);
            if (path.equals("/")) {
                refresh(listener);
                if (cached == null) {
                    respond(output, "503 Service Unavailable", "{}".getBytes(StandardCharsets.UTF_8));
                } else {
                    respond(output, "200 OK", cached);
                }
            } else if (script != null) {
                respond(output, "200 OK", "text/javascript; charset=utf-8", assets.read(script));
            } else {
                respond(output, "404 Not Found", "{}".getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    private void refresh(ServerSocket listener) {
        String sources = settings.sources();
        if (!sources.equals(activeSources)) {
            activeSources = sources;
            nextRefresh = 0;
            cached = sources.isEmpty() ? null : readCache(sources);
        }
        if (sources.isEmpty() || SystemClock.elapsedRealtime() < nextRefresh) return;
        long cooldown = RETRY;
        try {
            String[] settings = sources.split("\n", -1);
            JSONArray local = assets.read(GitHubAssets.Asset.SITES, GitHubAssets::sites);
            String[] filters = SiteRules.filterSettings(settings);
            JSONObject config = Configs.fetchMerged(settings[0], settings[1], local, filters[0], filters[1]);
            byte[] data = GitHubAssets.encodeSubscription(config.toString());
            if (listener.isClosed()) return;
            if (data.length > MAX_CONFIG_BYTES) throw new IOException("Merged config too large");
            cached = data;
            cooldown = FRESH;
            writeCache(listener, sources, data);
        } catch (Exception error) {
            Log.w(TAG, "Config refresh or cache write failed: " + error.getClass().getSimpleName());
        } finally {
            nextRefresh = SystemClock.elapsedRealtime() + cooldown;
        }
    }

    private byte[] readCache(String sources) {
        byte[] data;
        synchronized (CACHE_LOCK) {
            try (DataInputStream input = new DataInputStream(disk.openRead())) {
                if (!input.readUTF().equals(sources)) return null;
                int length = input.readInt();
                if (length < 1 || length > MAX_CONFIG_BYTES) throw new IOException("Invalid cache size");
                data = new byte[length];
                input.readFully(data);
            } catch (FileNotFoundException ignored) {
                return null;
            } catch (IOException error) {
                Log.w(TAG, "Could not read cached config", error);
                return null;
            }
        }
        return GitHubAssets.encodeSubscription(new String(data, StandardCharsets.UTF_8));
    }

    private void writeCache(ServerSocket listener, String sources, byte[] data) throws IOException {
        synchronized (CACHE_LOCK) {
            if (listener.isClosed()) return;
            FileOutputStream file = disk.startWrite();
            try {
                DataOutputStream output = new DataOutputStream(file);
                output.writeUTF(sources);
                output.writeInt(data.length);
                output.write(data);
                disk.finishWrite(file);
            } catch (IOException error) {
                disk.failWrite(file);
                throw error;
            }
        }
    }

    private static void respond(OutputStream output, String status, byte[] data) throws IOException {
        respond(output, status, JSON_TYPE, data);
    }

    private static void respond(OutputStream output, String status, String type, byte[] data) throws IOException {
        String header = "HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\n"
                + "Cache-Control: no-store\r\nConnection: close\r\nContent-Length: " + data.length + "\r\n\r\n";
        output.write(header.getBytes(StandardCharsets.US_ASCII));
        output.write(data);
        output.flush();
    }

    @Override public void onDestroy() {
        if (server != null) try { server.close(); } catch (IOException ignored) {}
        Socket socket = client;
        if (socket != null) try { socket.close(); } catch (IOException ignored) {}
        if (status != Status.BIND_FAILED) updateStatus(Status.STOPPED);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
