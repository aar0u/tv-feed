package io.github.tvfeed;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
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

    interface Routes {
        boolean handle(Socket socket, BufferedInputStream input, String method, String target,
                       Map<String, String> headers, long deadline) throws IOException;
        default boolean background(String target) { return false; }
    }

    private final Subscription subscription;
    private final Routes routes;
    private final Selector acceptor;
    private final List<ServerSocketChannel> listeners = new ArrayList<>(2);
    private final int port;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor requests = new ThreadPoolExecutor(0, 4, 15, TimeUnit.SECONDS, new SynchronousQueue<>());

    FeedServer(InetSocketAddress address, Subscription subscription, Routes routes) throws IOException {
        this.subscription = subscription;
        this.routes = Objects.requireNonNull(routes);
        acceptor = Selector.open();
        try {
            port = bind(address);
            InetAddress host = address.getAddress();
            if (!host.isAnyLocalAddress() && !LanAddress.LOOPBACK_ADDRESS.equals(host)) {
                bind(new InetSocketAddress(LanAddress.LOOPBACK_ADDRESS, port));
            }
        } catch (IOException | RuntimeException error) {
            try {
                close();
            } catch (IOException closing) {
                error.addSuppressed(closing);
            }
            throw error;
        }
    }

    private int bind(InetSocketAddress address) throws IOException {
        ServerSocketChannel listener = ServerSocketChannel.open();
        listeners.add(listener);
        listener.socket().setReuseAddress(true);
        listener.bind(address, 4);
        listener.configureBlocking(false);
        listener.register(acceptor, SelectionKey.OP_ACCEPT);
        return listener.socket().getLocalPort();
    }

    static String url(InetAddress address, int port) {
        String host = address.getHostAddress();
        return "http://" + (host.indexOf(':') >= 0 ? "[" + host + "]" : host) + ":" + port + "/";
    }

    boolean hasLoopbackAlias() {
        return listeners.size() > 1;
    }

    int port() {
        return port;
    }

    void serve() throws IOException {
        try {
            while (acceptor.isOpen()) {
                acceptor.select();
                Iterator<SelectionKey> ready = acceptor.selectedKeys().iterator();
                while (ready.hasNext() && acceptor.isOpen()) {
                    SelectionKey key = ready.next();
                    ready.remove();
                    SocketChannel accepted = ((ServerSocketChannel) key.channel()).accept();
                    if (accepted != null) serveClient(accepted.socket());
                }
            }
        } catch (IOException | ClosedSelectorException error) {
            if (acceptor.isOpen()) throw error;
        }
    }

    private void serveClient(Socket client) {
        clients.add(client);
        boolean handedOff = false;
        try {
            if (!acceptor.isOpen()) return;
            client.setSoTimeout(REQUEST_TIMEOUT_MS);
            handedOff = handle(client);
        } catch (IOException ignored) {
            // A disconnected client does not stop the listener.
        } finally {
            if (!handedOff) closeClient(client);
        }
    }

    private boolean handle(Socket socket) throws IOException {
        BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REQUEST_TIMEOUT_MS);
        String[] request = null;
        Map<String, String> headers = new HashMap<>();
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
                    if (routes.background(target)) {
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
                            FeedLog.warn("HTTP " + requestLabel(method, target) + " status=503 reason=workers-busy");
                            respond(socket.getOutputStream(), "503 Service Unavailable", JSON, EMPTY_JSON);
                        }
                    } else {
                        dispatch(socket, input, method, target, headers, deadline);
                    }
                    return false;
                }
                break;
            } else {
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
        String request = requestLabel(method, target) + " peer=" + socket.getInetAddress().getHostAddress();
        long start = System.nanoTime();
        FeedLog.info("HTTP " + request + " received");
        try {
            String status = routes.handle(socket, input, method, target, headers, deadline)
                    ? "" : " status=" + route(socket.getOutputStream(), method, target);
            FeedLog.info("HTTP " + request + " finished" + status + " elapsed=" + FeedLog.elapsed(start));
        } catch (IOException error) {
            FeedLog.warn("HTTP " + request + " failed reason=" + error.getClass().getSimpleName()
                    + " elapsed=" + FeedLog.elapsed(start));
            throw error;
        }
    }

    private static String requestLabel(String method, String target) {
        int query = target.indexOf('?');
        String path = query < 0 ? target : target.substring(0, query);
        if (path.startsWith("/dump/")) path = "/dump/<file>";
        else if (path.startsWith("/history/callback/")) path = "/history/callback/<id>";
        return FeedLog.label(method) + " " + FeedLog.label(path);
    }

    private int route(OutputStream output, String method, String target) throws IOException {
        if (!method.equals("GET")) {
            respond(output, "405 Method Not Allowed", JSON, EMPTY_JSON);
            return 405;
        }
        int query = target.indexOf('?');
        String path = query < 0 ? target : target.substring(0, query);
        if (path.equals("/")) {
            byte[] data = subscription.config(() -> !acceptor.isOpen());
            if (data == null) {
                respond(output, "503 Service Unavailable", JSON, EMPTY_JSON);
                return 503;
            }
            respond(output, "200 OK", JSON, data);
            return 200;
        }
        GitHubAssets.Asset script = GitHubAssets.Asset.script(path);
        if (script == null) {
            respond(output, "404 Not Found", JSON, EMPTY_JSON);
            return 404;
        }
        respond(output, "200 OK", "text/javascript; charset=utf-8", subscription.script(script));
        return 200;
    }

    static String readBody(Socket socket, InputStream input, Map<String, String> headers,
                           long deadline, int limit) throws IOException {
        return new String(readBodyBytes(socket, input, headers, deadline, limit), StandardCharsets.UTF_8);
    }

    static byte[] readBodyBytes(Socket socket, InputStream input, Map<String, String> headers,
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
        return bytes;
    }

    static void respond(OutputStream output, String status, String type, byte[] data) throws IOException {
        writeHeaders(output, status, type, data.length);
        output.write(data);
        output.flush();
    }

    static void respond(OutputStream output, String status, String type, int length, InputStream data) throws IOException {
        writeHeaders(output, status, type, length);
        byte[] buffer = new byte[8192];
        for (int remaining = length; remaining > 0;) {
            int count = data.read(buffer, 0, Math.min(remaining, buffer.length));
            if (count < 0) throw new EOFException();
            output.write(buffer, 0, count);
            remaining -= count;
        }
        output.flush();
    }

    private static void writeHeaders(OutputStream output, String status, String type, int length) throws IOException {
        String header = "HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\n"
                + "Cache-Control: no-store\r\nConnection: close\r\nContent-Length: " + length + "\r\n\r\n";
        output.write(header.getBytes(StandardCharsets.US_ASCII));
    }

    private void closeClient(Socket socket) {
        try { socket.close(); } catch (IOException ignored) {}
        clients.remove(socket);
    }

    @Override public void close() throws IOException {
        try {
            acceptor.close();
        } finally {
            requests.shutdownNow();
            for (Socket socket : clients) closeClient(socket);
            IOException failure = null;
            for (ServerSocketChannel listener : listeners) {
                try {
                    listener.close();
                } catch (IOException error) {
                    if (failure == null) failure = error;
                    else failure.addSuppressed(error);
                }
            }
            if (failure != null) throw failure;
        }
    }
}
