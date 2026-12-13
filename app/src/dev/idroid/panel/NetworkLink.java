// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.os.Build;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * The phone's network connection, for the iOS running here. iOS's sockets go out through
 * this app's default network, so that network is what iOS has: Wi-Fi, cellular, Ethernet or
 * none. Each change goes over the battery link (BatteryLink, kernel/hostlink.h) to ikernel,
 * whose answers to Network.framework (kernel/netstate.h) follow it: an app in iOS sees no
 * connection in airplane mode, an expensive path on cellular, and is told when it changes.
 * The network's address, gateway and DNS servers go too: iOS lists the address on its
 * interface, and its network configuration has the connection as a service
 * (guest/network).
 */
final class NetworkLink {
    private static final int MAGIC = 0x544e4449;  // 'IDNT'
    private static final int NONE = 0, WIFI = 1, CELLULAR = 2, ETHERNET = 3, OTHER = 4;
    private static boolean started;
    private static byte[] last;

    private NetworkLink() {
    }

    static synchronized void start(Context c) {
        if (started) return;
        Context app = c.getApplicationContext();
        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        if (cm == null) return;
        started = true;
        Network now = cm.getActiveNetwork();
        publish(app, now == null ? null : cm.getNetworkCapabilities(now), now == null ? null : cm.getLinkProperties(now));
        cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                publish(app, cm.getNetworkCapabilities(network), cm.getLinkProperties(network));
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                publish(app, caps, cm.getLinkProperties(network));
            }

            @Override
            public void onLinkPropertiesChanged(Network network, LinkProperties link) {
                publish(app, cm.getNetworkCapabilities(network), link);
            }

            @Override
            public void onLost(Network network) {
                // The next default network, if there is one, comes with onAvailable.
                Network next = cm.getActiveNetwork();
                if (next != null && next.equals(network)) next = null;
                publish(app, next == null ? null : cm.getNetworkCapabilities(next),
                        next == null ? null : cm.getLinkProperties(next));
            }
        });
    }

    /** One record, as kernel/hostlink.h says; one that changes nothing is not sent. */
    private static synchronized void publish(Context app, NetworkCapabilities caps, LinkProperties link) {
        boolean connected = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        int transport = NONE;
        boolean metered = false, validated = false;
        if (connected) {
            // A VPN's capabilities carry the transports of the networks under it.
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) transport = WIFI;
            else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) transport = CELLULAR;
            else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) transport = ETHERNET;
            else transport = OTHER;
            boolean free = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
            if (Build.VERSION.SDK_INT >= 30)
                free |= caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED);
            metered = !free;
            validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        }
        // The network's IPv4 configuration: iOS lists the address on its interface and tells
        // its network configuration of the gateway and the DNS servers.
        byte[] address = null, router = null;
        int prefix = 0;
        java.util.List<byte[]> dns = new java.util.ArrayList<>();
        if (connected && link != null) {
            for (LinkAddress a : link.getLinkAddresses()) {
                if (a.getAddress() instanceof Inet4Address) {
                    address = a.getAddress().getAddress();
                    prefix = a.getPrefixLength();
                    break;
                }
            }
            for (RouteInfo r : link.getRoutes()) {
                if (r.isDefaultRoute() && r.getGateway() instanceof Inet4Address) {
                    router = r.getGateway().getAddress();
                    break;
                }
            }
            for (InetAddress d : link.getDnsServers())
                if (d instanceof Inet4Address && dns.size() < 2) dns.add(d.getAddress());
        }
        ByteBuffer b = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(MAGIC);
        b.putInt(connected ? 1 : 0);
        b.putInt(transport);
        b.putInt(metered ? 1 : 0);
        b.putInt(validated ? 1 : 0);
        // The addresses go in as they are on the wire (network byte order).
        b.put(address != null ? address : new byte[4]);
        b.putInt(address != null ? prefix : 0);
        b.put(router != null ? router : new byte[4]);
        b.put(dns.size() > 0 ? dns.get(0) : new byte[4]);
        b.put(dns.size() > 1 ? dns.get(1) : new byte[4]);
        byte[] record = b.array();
        if (Arrays.equals(record, last)) return;
        last = record;
        BatteryLink.record(app, MAGIC, record);
    }
}
