package io.github.tvfeed;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.AtomicFile;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONArray;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

public final class ConfigService extends Service {
    static final int PORT = 18788;
    static final String URL = "http://127.0.0.1:" + PORT + "/";
    static final String TEMPORARY = "io.github.tvfeed.TEMPORARY";
    private static final String TAG = "TvFeed";
    private static final String CHANNEL = "subscription";
    private static final long FRESH = 5 * 60_000L;
    private static final long RETRY = 15_000L;
    private static final int MAX_CONFIG_BYTES = 4 * 1_048_576;
    private static final long WAIT_FOR_PULL = 5 * 60_000L;
    private static final long WAIT_AFTER_PULL = 30_000L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable expire = this::stopSelf;
    private boolean temporary;
    private ServerSocket server;
    private volatile Socket client;
    private AtomicFile disk;
    private String activeSources = "";
    private byte[] cached;
    private long nextRefresh;

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        temporary = intent != null && TEMPORARY.equals(intent.getAction());
        main.removeCallbacks(expire);
        if (!temporary && !MainActivity.keepRunning(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "Subscription server",
                NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        startForeground(1, new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("TV Feed")
                .setContentText((temporary ? "Temporary: " : "Always on: ") + URL)
                .setContentIntent(open)
                .setOngoing(true).build());
        if (temporary) main.postDelayed(expire, WAIT_FOR_PULL);
        int restartMode = temporary ? START_NOT_STICKY : START_STICKY;
        if (server != null) return restartMode;
        try {
            ServerSocket listener = new ServerSocket();
            server = listener;
            listener.setReuseAddress(true);
            listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 4);
            disk = new AtomicFile(new File(getFilesDir(), "subscription-v3.cache"));
            new Thread(() -> serve(listener), TAG).start();
        } catch (IOException error) {
            Log.w(TAG, "Could not bind subscription port", error);
            Toast.makeText(this, "Could not open port " + PORT, Toast.LENGTH_LONG).show();
            stopSelf();
            return START_NOT_STICKY;
        }
        return restartMode;
    }

    private void pulled() {
        if (!temporary) return;
        main.removeCallbacks(expire);
        main.postDelayed(expire, WAIT_AFTER_PULL);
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
            switch (path) {
                case "/":
                    refresh(listener);
                    if (cached == null) {
                        respond(output, "503 Service Unavailable", "{}".getBytes(StandardCharsets.UTF_8));
                    } else {
                        respond(output, "200 OK", cached);
                        main.post(this::pulled);
                    }
                    break;
                case "/js/9anime.js":
                case "/js/hongguo.js":
                case "/js/hongguo_gzip.js":
                    serveScript(output, path.substring(1));
                    main.post(this::pulled);
                    break;
                default:
                    respond(output, "404 Not Found", "{}".getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    private void serveScript(OutputStream output, String asset) throws IOException {
        try (InputStream input = getAssets().open(asset)) {
            output.write(("HTTP/1.1 200 OK\r\nContent-Type: text/javascript; charset=utf-8\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            output.flush();
        }
    }

    private void refresh(ServerSocket listener) {
        String sources = MainActivity.sources(this);
        if (!sources.equals(activeSources)) {
            activeSources = sources;
            nextRefresh = 0;
            cached = sources.isEmpty() ? null : readCache(sources);
        }
        if (sources.isEmpty() || SystemClock.elapsedRealtime() < nextRefresh) return;
        long cooldown = RETRY;
        try (InputStream input = getAssets().open("sites.json")) {
            String[] settings = sources.split("\n", -1);
            JSONArray local = new JSONArray(Configs.readText(input));
            byte[] data = Configs.fetchMerged(settings[0], settings[1], local, MainActivity.usePreset(settings),
                    MainActivity.get(settings, 2), MainActivity.get(settings, 3))
                    .toString().getBytes(StandardCharsets.UTF_8);
            if (listener.isClosed()) return;
            if (data.length > MAX_CONFIG_BYTES) throw new IOException("Merged config too large");
            cached = data;
            cooldown = FRESH;
            writeCache(sources, data);
        } catch (Exception error) {
            Log.w(TAG, "Config refresh or cache write failed: " + error.getClass().getSimpleName());
        } finally {
            nextRefresh = SystemClock.elapsedRealtime() + cooldown;
        }
    }

    private byte[] readCache(String sources) {
        try (DataInputStream input = new DataInputStream(disk.openRead())) {
            if (!input.readUTF().equals(sources)) return null;
            int length = input.readInt();
            if (length < 1 || length > MAX_CONFIG_BYTES) throw new IOException("Invalid cache size");
            byte[] data = new byte[length];
            input.readFully(data);
            return data;
        } catch (FileNotFoundException ignored) {
            return null;
        } catch (IOException error) {
            Log.w(TAG, "Could not read cached config", error);
            return null;
        }
    }

    private void writeCache(String sources, byte[] data) throws IOException {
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

    private static void respond(OutputStream output, String status, byte[] data) throws IOException {
        String header = "HTTP/1.1 " + status + "\r\nContent-Type: application/json; charset=utf-8\r\n"
                + "Cache-Control: no-store\r\nConnection: close\r\nContent-Length: " + data.length + "\r\n\r\n";
        output.write(header.getBytes(StandardCharsets.US_ASCII));
        output.write(data);
        output.flush();
    }

    @Override public void onDestroy() {
        temporary = false;
        main.removeCallbacks(expire);
        if (server != null) try { server.close(); } catch (IOException ignored) {}
        Socket socket = client;
        if (socket != null) try { socket.close(); } catch (IOException ignored) {}
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
