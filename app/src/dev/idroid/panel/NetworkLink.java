// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * The phone's network connection, for the iOS running here. iOS's sockets go out through
 * this app's default network, so that network is what iOS has: Wi-Fi, cellular, Ethernet or
 * none. Each change goes over the battery link (BatteryLink, kernel/hostlink.h) to ikernel,
 * whose answers to Network.framework (kernel/netstate.h) follow it: an app in iOS sees no
 * connection in airplane mode, an expensive path on cellular, and is told when it changes.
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
        publish(app, cm, cm.getActiveNetwork());
        cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                publish(app, cm, network);
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                publish(app, caps);
            }

            @Override
            public void onLost(Network network) {
                // The next default network, if there is one, comes with onAvailable.
                publish(app, cm, cm.getActiveNetwork());
            }
        });
    }

    private static void publish(Context app, ConnectivityManager cm, Network network) {
        publish(app, network == null ? null : cm.getNetworkCapabilities(network));
    }

    /** One record, as kernel/hostlink.h says; one that changes nothing is not sent. */
    private static synchronized void publish(Context app, NetworkCapabilities caps) {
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
        ByteBuffer b = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(MAGIC);
        b.putInt(connected ? 1 : 0);
        b.putInt(transport);
        b.putInt(metered ? 1 : 0);
        b.putInt(validated ? 1 : 0);
        byte[] record = b.array();  // the five reserved words stay 0
        if (Arrays.equals(record, last)) return;
        last = record;
        BatteryLink.record(app, MAGIC, record);
    }
}
