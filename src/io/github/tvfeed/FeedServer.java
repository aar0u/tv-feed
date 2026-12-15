package io.github.tvfeed;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class FeedServer implements Closeable {
    static final String LOOPBACK = "127.0.0.1";
    static final int DEFAULT_PORT = 18788;
    private static final int REQUEST_TIMEOUT_MS = 2_000;
    private static final int MAX_HEADERS = 8_192;
    private static final String JSON = "application/json; charset=utf-8";
    private static final byte[] EMPTY_JSON = {'{', '}'};

    private final ServerSocket listener;
    interface Routes {
        boolean handle(Socket socket, BufferedInputStream input, String method, String target,
                       Map<String, String> headers, long deadline) throws IOException;
        default boolean background(String target) { return false; }
    }

    private final Subscription subscription;
    private final Routes routes;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor requests = new ThreadPoolExecutor(0, 4, 15, TimeUnit.SECONDS, new SynchronousQueue<>());

    FeedServer(InetSocketAddress address, Subscription subscription) throws IOException {
        this(address, subscription, null);
    }

    FeedServer(InetSocketAddress address, Subscription subscription, Routes routes) throws IOException {
        this.subscription = subscription;
        this.routes = routes;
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

    static InetAddress lanInterfaceAddress() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface device = interfaces.nextElement();
                if (!device.isUp() || device.isLoopback() || device.isPointToPoint()) continue;
                Enumeration<InetAddress> addresses = device.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (isLan(address)) return address;
                }
            }
        } catch (SocketException ignored) {
        }
        return null;
    }

    static boolean isLan(InetAddress address) {
        return address instanceof Inet4Address && address.isSiteLocalAddress();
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
            clients.add(accepted);
            boolean handedOff = false;
            try {
                if (listener.isClosed()) return;
                accepted.setSoTimeout(REQUEST_TIMEOUT_MS);
                handedOff = handle(accepted);
            } catch (IOException ignored) {
                // A disconnected client does not stop the listener.
            } finally {
                if (!handedOff) closeClient(accepted);
            }
        }
    }

    private boolean handle(Socket socket) throws IOException {
        BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REQUEST_TIMEOUT_MS);
        String[] request = null;
        Map<String, String> headers = routes == null ? null : new HashMap<>();
        for (int size = 0; size < MAX_HEADERS && System.nanoTime() - deadline < 0; size++) {
            int b = input.read();
            if (b < 0) return false;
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
                    String method = request[0], target = request[1];
                    if (routes != null && routes.background(target)) {
                        try {
                            requests.execute(() -> {
                                try {
                                    dispatch(socket, input, method, target, headers, deadline);
                                } catch (IOException ignored) {
                                } finally {
                                    closeClient(socket);
                                }
                            });
                            return true;
                        } catch (RejectedExecutionException full) {
                            respond(socket.getOutputStream(), "503 Service Unavailable", JSON, EMPTY_JSON);
                        }
                    } else {
                        dispatch(socket, input, method, target, headers, deadline);
                    }
                    return false;
                }
                break;
            } else if (headers != null) {
                int colon = text.indexOf(':');
                if (colon < 1 || headers.put(text.substring(0, colon).toLowerCase(Locale.ROOT),
                        text.substring(colon + 1).trim()) != null) break;
            }
            line.reset();
        }
        respond(socket.getOutputStream(), "400 Bad Request", JSON, EMPTY_JSON);
        return false;
    }

    private void dispatch(Socket socket, BufferedInputStream input, String method, String target,
                          Map<String, String> headers, long deadline) throws IOException {
        if (routes == null || !routes.handle(socket, input, method, target, headers, deadline)) {
            route(socket.getOutputStream(), method, target);
        }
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

    static String readBody(Socket socket, InputStream input, Map<String, String> headers,
                           long deadline, int limit) throws IOException {
        if (headers.containsKey("transfer-encoding")) throw new IOException();
        int length = Integer.parseInt(headers.getOrDefault("content-length", "0"));
        if (length < 1 || length > limit) throw new IOException();
        byte[] bytes = new byte[length];
        for (int offset = 0; offset < length;) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new IOException();
            socket.setSoTimeout((int) TimeUnit.NANOSECONDS.toMillis(remaining) + 1);
            int count = input.read(bytes, offset, length - offset);
            if (count < 0) throw new IOException();
            offset += count;
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    static void respond(OutputStream output, String status, String type, byte[] data) throws IOException {
        String header = "HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\n"
                + "Cache-Control: no-store\r\nConnection: close\r\nContent-Length: " + data.length + "\r\n\r\n";
        output.write(header.getBytes(StandardCharsets.US_ASCII));
        output.write(data);
        output.flush();
    }

    private void closeClient(Socket socket) {
        try { socket.close(); } catch (IOException ignored) {}
        clients.remove(socket);
    }

    @Override public void close() throws IOException {
        try {
            listener.close();
        } finally {
            requests.shutdownNow();
            for (Socket socket : clients) closeClient(socket);
        }
    }
}
