package io.github.tvfeed;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Enumeration;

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
            if (isLan(address)) return address;
        } catch (SocketException ignored) {
        }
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
        return InetAddress.getByName(FeedServer.LOOPBACK);
    }

    private static boolean isLan(InetAddress address) {
        return address instanceof Inet4Address && address.isSiteLocalAddress();
    }

    private LanAddress() {}
}
