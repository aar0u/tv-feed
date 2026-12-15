package io.github.tvfeed;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;

final class LanAddress {
    static InetAddress bindAddress(String override) throws IOException {
        if (override != null) {
            String host = override.trim();
            if (host.isEmpty()) throw new IllegalArgumentException("Empty listen address");
            return InetAddress.getByName(host);
        }
        try (DatagramSocket route = new DatagramSocket()) {
            // A UDP connect asks the kernel to pick a source address without sending a packet.
            route.connect(new InetSocketAddress("8.8.8.8", 80));
            InetAddress address = route.getLocalAddress();
            if (FeedServer.isLan(address)) return address;
        } catch (SocketException ignored) {
        }
        InetAddress address = FeedServer.lanInterfaceAddress();
        return address != null ? address : InetAddress.getByName(FeedServer.LOOPBACK);
    }

    private LanAddress() {}
}
