package io.github.tvfeed;

import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.Enumeration;

final class LanAddress {
    static final InetAddress LOOPBACK_ADDRESS = new InetSocketAddress(FeedServer.LOOPBACK, 0).getAddress();

    static InetAddress resolve(String override) throws UnknownHostException {
        if (override == null) return defaultAddress();
        String host = override.trim();
        if (host.isEmpty()) throw new IllegalArgumentException("Empty listen address");
        return InetAddress.getByName(host);
    }

    static InetAddress defaultAddress() {
        try (DatagramSocket route = new DatagramSocket()) {
            // Connecting an unbound UDP socket selects a source address without sending traffic.
            route.connect(new InetSocketAddress("8.8.8.8", 80));
            InetAddress address = route.getLocalAddress();
            if (isPrivateIpv4(address) && usable(NetworkInterface.getByInetAddress(address))) return address;
        } catch (SocketException ignored) {
        }
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface device = interfaces.nextElement();
                if (!usable(device)) continue;
                Enumeration<InetAddress> addresses = device.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (isPrivateIpv4(address)) return address;
                }
            }
        } catch (SocketException ignored) {
        }
        return LOOPBACK_ADDRESS;
    }

    private static boolean usable(NetworkInterface device) throws SocketException {
        return device != null && device.isUp() && !device.isLoopback() && !device.isPointToPoint();
    }

    static boolean isPrivateIpv4(InetAddress address) {
        return address instanceof Inet4Address && address.isSiteLocalAddress();
    }

    private LanAddress() {}
}
