package io.github.tvfeed;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

final class FeedServer implements Closeable {
    static final String LOOPBACK = "127.0.0.1";
    static final int DEFAULT_PORT = 18788;
    private static final int REQUEST_TIMEOUT_MS = 2_000;
    private static final int MAX_HEADERS = 8_192;
    private static final String JSON = "application/json; charset=utf-8";
    private static final byte[] EMPTY_JSON = {'{', '}'};

    private final ServerSocket listener;
    private final Subscription subscription;
    private volatile Socket client;

    FeedServer(InetSocketAddress address, Subscription subscription) throws IOException {
        this.subscription = subscription;
        ServerSocket socket = new ServerSocket();
        try {
            socket.setReuseAddress(true);
            socket.bind(address, 4);
        } catch (IOException error) {
            socket.close();
            throw error;
        }
        listener = socket;
    }

    int port() {
        return listener.getLocalPort();
    }

    void serve() throws IOException {
        while (!listener.isClosed()) {
            Socket accepted;
            try {
                accepted = listener.accept();
            } catch (IOException error) {
                if (listener.isClosed()) return;
                throw error;
            }
            try (Socket socket = accepted) {
                client = socket;
                if (listener.isClosed()) return;
                socket.setSoTimeout(REQUEST_TIMEOUT_MS);
                handle(socket);
            } catch (IOException ignored) {
                // A disconnected client does not stop the listener.
            } finally {
                client = null;
            }
        }
    }

    private void handle(Socket socket) throws IOException {
        BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REQUEST_TIMEOUT_MS);
        String[] request = null;
        for (int size = 0; size < MAX_HEADERS && System.nanoTime() - deadline < 0; size++) {
            int b = input.read();
            if (b < 0) return;
            if (b != '\n') {
                line.write(b);
                continue;
            }
            String text = new String(line.toByteArray(), StandardCharsets.US_ASCII).trim();
            if (request == null) request = text.split(" ", 3);
            else if (text.isEmpty()) {
                if (System.nanoTime() - deadline < 0 && request.length == 3
                        && request[1].startsWith("/")
                        && (request[2].equals("HTTP/1.0") || request[2].equals("HTTP/1.1"))) {
                    route(socket.getOutputStream(), request[0], request[1]);
                    return;
                }
                break;
            }
            line.reset();
        }
        respond(socket.getOutputStream(), "400 Bad Request", JSON, EMPTY_JSON);
    }

    private void route(OutputStream output, String method, String target) throws IOException {
        if (!method.equals("GET")) {
            respond(output, "405 Method Not Allowed", JSON, EMPTY_JSON);
            return;
        }
        int query = target.indexOf('?');
        String path = query < 0 ? target : target.substring(0, query);
        if (path.equals("/")) {
            byte[] data = subscription.config(listener::isClosed);
            if (data == null) respond(output, "503 Service Unavailable", JSON, EMPTY_JSON);
            else respond(output, "200 OK", JSON, data);
        } else {
            GitHubAssets.Asset script = GitHubAssets.Asset.script(path);
            if (script == null) respond(output, "404 Not Found", JSON, EMPTY_JSON);
            else respond(output, "200 OK", "text/javascript; charset=utf-8", subscription.script(script));
        }
    }

    private static void respond(OutputStream output, String status, String type, byte[] data) throws IOException {
        String header = "HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\n"
                + "Cache-Control: no-store\r\nConnection: close\r\nContent-Length: " + data.length + "\r\n\r\n";
        output.write(header.getBytes(StandardCharsets.US_ASCII));
        output.write(data);
        output.flush();
    }

    @Override public void close() throws IOException {
        try {
            listener.close();
        } finally {
            Socket socket = client;
            if (socket != null) socket.close();
        }
    }
}
