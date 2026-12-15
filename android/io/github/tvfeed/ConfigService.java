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
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;

public final class ConfigService extends Service {
    static final int PORT = FeedServer.DEFAULT_PORT;
    static final String STATUS_CHANGED = "io.github.tvfeed.STATUS_CHANGED";
    private static final String TAG = "TvFeed";
    private static final String CHANNEL = "subscription";

    enum Status { STOPPED, RUNNING, BIND_FAILED }

    private static Status status = Status.STOPPED;
    private static String boundHost;
    private FeedServer server;

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        String host = host();
        InetSocketAddress address = new InetSocketAddress(host, PORT);
        FeedSettings settings = new FeedSettings(this);
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "Subscription server",
                NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("TV Feed")
                .setContentText(url(host))
                .setContentIntent(open)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOngoing(true);
        startForeground(1, notification.build());
        if (server == null) {
            Subscription subscription = new Subscription(settings::sources, new GitHubAssets(getAssets()::open),
                    new File(getFilesDir(), "subscription-v4.cache").toPath(), message -> Log.w(TAG, message));
            try {
                HistoryWeb history = new HistoryWeb(getAssets()::open, new File(getFilesDir(), "runtime.json").toPath(),
                        null, new File(getCacheDir(), "dumps").toPath());
                FeedServer listener = new FeedServer(address, subscription, history, true);
                server = listener;
                boundHost = host;
                new Thread(() -> serve(listener), TAG).start();
            } catch (IOException error) {
                listenerFailed(error);
                return START_NOT_STICKY;
            }
        }
        updateStatus(Status.RUNNING);
        return START_STICKY;
    }

    private void serve(FeedServer listener) {
        try {
            listener.serve();
        } catch (IOException error) {
            new Handler(Looper.getMainLooper()).post(() -> {
                if (server == listener) listenerFailed(error);
            });
        }
    }

    private void listenerFailed(IOException error) {
        Log.w(TAG, "Subscription listener failed", error);
        updateStatus(Status.BIND_FAILED);
        stopSelf();
    }

    static String host() {
        if (boundHost != null) return boundHost;
        InetAddress address = FeedServer.lanInterfaceAddress();
        return address == null ? FeedServer.LOOPBACK : address.getHostAddress();
    }

    static String url(String host) {
        return "http://" + host + ":" + PORT + "/";
    }

    static Status status() {
        return status;
    }

    private void updateStatus(Status now) {
        status = now;
        sendBroadcast(new Intent(STATUS_CHANGED).setPackage(getPackageName()));
    }

    @Override public void onDestroy() {
        FeedServer listener = server;
        server = null;
        boundHost = null;
        if (listener != null) try { listener.close(); } catch (IOException ignored) {}
        if (status != Status.BIND_FAILED) updateStatus(Status.STOPPED);
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
