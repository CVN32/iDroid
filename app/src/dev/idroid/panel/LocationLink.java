// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * The phone's location, for iOS. The app listens while it is on the screen; the guest's daemon
 * (guest/location) connects as soon as it can (open_location in kernel/bsd.cpp) and hands each
 * fix it gets here to locationd, which gives it to iOS's apps behind iOS's own authorization.
 * Android's location is asked for only while that daemon is connected, and Android's
 * permission the first time it is (a no leaves iOS without a location). What the daemon says
 * back goes into files/location.log, with this side's own lines, for the logs' archive.
 */
final class LocationLink implements Closeable {
    static final int REQUEST = 72;
    private static final String TAG = "iDroidLocation";
    /** One fix: the layout of struct Record in guest/location/idroid-locationd.m. */
    static final int RECORD = 80;
    private static final int MAGIC = 0x434c4449;  // "IDLC"
    private static final int HAS_ALTITUDE = 1;
    private static final long INTERVAL_MS = 1000;
    private static final long LOG_LIMIT = 64 * 1024;

    private final Activity activity;
    private final File log;
    private final LocalSocket bound;
    private final LocalServerSocket listener;
    private final HandlerThread thread = new HandlerThread("location-fixes");
    private final Handler handler;
    private volatile boolean closed;
    private LocalSocket current;  // guarded by this
    private OutputStream out;     // current's, guarded by this
    private final Object writing = new Object();  // one record at a time (not this: close() must not wait)
    private LocationManager manager;  // on handler's thread
    private final List<LocationListener> listeners = new ArrayList<>();  // on handler's thread
    private Location last;            // on handler's thread
    private long sent;                // fixes sent on this connection, on handler's thread

    /** Null where the socket cannot be made: iOS goes without a location. */
    static LocationLink open(Activity a) {
        try {
            return new LocationLink(a);
        } catch (IOException e) {
            Log.w(TAG, "cannot serve the location", e);
            return null;
        }
    }

    private LocationLink(Activity a) throws IOException {
        activity = a;
        log = new File(a.getFilesDir(), "location.log");
        File path = new File(a.getFilesDir(), "location.sock");
        path.delete();
        bound = new LocalSocket(LocalSocket.SOCKET_STREAM);
        try {
            bound.bind(new LocalSocketAddress(path.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            listener = new LocalServerSocket(bound.getFileDescriptor());
        } catch (IOException e) {
            bound.close();
            throw e;
        }
        thread.start();
        handler = new Handler(thread.getLooper());
        new Thread(this::serve, "location-link").start();
    }

    @Override
    public void close() {
        synchronized (this) {
            closed = true;
            shutdown(bound.getFileDescriptor());  // ends accept()
            if (current != null) shutdown(current.getFileDescriptor());
        }
        handler.post(() -> {
            stopUpdates();
            thread.quitSafely();
        });
    }

    private static void shutdown(FileDescriptor fd) {
        try { Os.shutdown(fd, OsConstants.SHUT_RDWR); } catch (ErrnoException ignored) { }
    }

    private void serve() {
        try {
            while (!closed) {
                LocalSocket accepted = listener.accept();
                try (LocalSocket peer = accepted) {
                    if (peer.getPeerCredentials().getUid() != android.os.Process.myUid()) continue;
                    synchronized (this) {
                        if (closed) break;
                        current = peer;
                        out = peer.getOutputStream();
                    }
                    activity.runOnUiThread(this::askOrStart);
                    // The daemon's lines, until it goes.
                    BufferedReader lines = new BufferedReader(
                            new InputStreamReader(peer.getInputStream(), StandardCharsets.UTF_8));
                    for (String line; (line = lines.readLine()) != null; ) note("iOS: " + line);
                } catch (IOException e) {
                    if (!closed) Log.w(TAG, "location connection", e);
                } finally {
                    synchronized (this) {
                        current = null;
                        out = null;
                    }
                    handler.post(this::stopUpdates);
                }
            }
        } catch (IOException e) {
            if (!closed) Log.w(TAG, "location link closed", e);
        } finally {
            try { listener.close(); } catch (IOException ignored) { }
            try { bound.close(); } catch (IOException ignored) { }
        }
    }

    private static boolean granted(Context c) {
        return c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    /** On the UI thread: Android's permission first, the first time the daemon is there. */
    private void askOrStart() {
        synchronized (this) {
            if (closed || current == null) return;
        }
        if (granted(activity)) handler.post(this::startUpdates);
        else activity.requestPermissions(new String[] {
                Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, REQUEST);
    }

    /** The answer to askOrStart's request (MainActivity.onRequestPermissionsResult). */
    void permissionResult() {
        if (granted(activity)) handler.post(this::startUpdates);
        else note("Android's location permission was not given: iOS has no location");
    }

    /** On handler's thread. Android's fused location where it has one, else GPS and network. */
    private void startUpdates() {
        synchronized (this) {
            if (closed || current == null) return;
        }
        if (!listeners.isEmpty() || !granted(activity)) return;
        manager = activity.getSystemService(LocationManager.class);
        if (manager == null) { note("no LocationManager"); return; }
        List<String> all = manager.getAllProviders();
        List<String> use = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31 && all.contains("fused")) use.add("fused");
        else {
            if (all.contains(LocationManager.GPS_PROVIDER)) use.add(LocationManager.GPS_PROVIDER);
            if (all.contains(LocationManager.NETWORK_PROVIDER)) use.add(LocationManager.NETWORK_PROVIDER);
        }
        if (use.isEmpty()) { note("Android offers no location provider"); return; }
        if (Build.VERSION.SDK_INT >= 28 && !manager.isLocationEnabled())
            note("Android's location is off: iOS gets a location once it is on");
        // With approximate location only, an older Android refuses GPS: each provider on its own.
        Location known = null;
        for (String p : all) {
            try {
                Location l = manager.getLastKnownLocation(p);
                if (l != null && (known == null || l.getTime() > known.getTime())) known = l;
            } catch (SecurityException | IllegalArgumentException ignored) { }
        }
        if (known != null) send(known);
        List<String> started = new ArrayList<>();
        for (String p : use) {
            LocationListener l = new Listener();
            try {
                manager.requestLocationUpdates(p, INTERVAL_MS, 0, l, thread.getLooper());
                listeners.add(l);
                started.add(p);
            } catch (SecurityException | IllegalArgumentException e) {
                note(p + " refused: " + e.getMessage());
            }
        }
        boolean fine = activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        note(started.isEmpty() ? "no location updates" : "updates from " + started + (fine ? "" : " (approximate location only)"));
    }

    /** On handler's thread. */
    private void stopUpdates() {
        if (manager != null) for (LocationListener l : listeners) manager.removeUpdates(l);
        listeners.clear();
        last = null;
        sent = 0;
    }

    private final class Listener implements LocationListener {
        @Override public void onLocationChanged(Location l) { send(l); }
        // Before API 29 these are abstract.
        @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
        @Override public void onProviderEnabled(String provider) { }
        @Override public void onProviderDisabled(String provider) { }
    }

    /** On handler's thread: a fix to iOS, unless an older or rougher one than the last sent. */
    private void send(Location l) {
        if (last != null && l != last) {
            boolean older = l.getTime() < last.getTime();
            // GPS and network both report: a network fix just after a better GPS one is not news.
            boolean rougher = l.getTime() - last.getTime() < 2 * INTERVAL_MS && l.hasAccuracy() && last.hasAccuracy()
                    && l.getAccuracy() > 2 * last.getAccuracy();
            if (older || rougher) return;
        }
        last = l;
        byte[] record = encode(l);
        OutputStream o;
        synchronized (this) { o = out; }
        if (o == null) return;
        synchronized (writing) {
            try {
                o.write(record);
                o.flush();
                if (sent++ == 0) note("first fix sent to iOS (" + l.getProvider() + ", accuracy "
                        + (l.hasAccuracy() ? Math.round(l.getAccuracy()) + " m" : "unknown") + ", "
                        + (System.currentTimeMillis() - l.getTime()) / 1000 + " s old)");
            } catch (IOException e) {
                synchronized (this) { if (current != null) shutdown(current.getFileDescriptor()); }
            }
        }
    }

    static byte[] encode(Location l) {
        ByteBuffer b = ByteBuffer.allocate(RECORD).order(ByteOrder.LITTLE_ENDIAN);
        boolean altitude = l.hasAltitude();
        double meanSea = l.getAltitude();  // above the WGS84 ellipsoid unless Android gives mean sea level
        double vertical = altitude && l.hasVerticalAccuracy() ? l.getVerticalAccuracyMeters() : -1;
        if (Build.VERSION.SDK_INT >= 34 && l.hasMslAltitude()) {
            altitude = true;
            meanSea = l.getMslAltitudeMeters();
            vertical = l.hasMslAltitudeAccuracy() ? l.getMslAltitudeAccuracyMeters() : vertical;
        }
        b.putInt(MAGIC);
        b.putInt(altitude ? HAS_ALTITUDE : 0);
        b.putDouble(l.getLatitude());
        b.putDouble(l.getLongitude());
        b.putDouble(altitude ? meanSea : 0);
        b.putDouble(l.hasAccuracy() ? l.getAccuracy() : 65);  // iOS has no fix without one: a GPS-like guess
        b.putDouble(vertical);
        b.putDouble(l.hasBearing() ? l.getBearing() : -1);
        b.putDouble(l.hasBearing() && l.hasBearingAccuracy() ? l.getBearingAccuracyDegrees() : -1);
        b.putDouble(l.hasSpeed() ? l.getSpeed() : -1);
        b.putLong(l.getTime());
        return b.array();
    }

    /** A line in files/location.log (kept short: started again past LOG_LIMIT). */
    private void note(String line) {
        Log.i(TAG, line);
        String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(new Date());
        synchronized (log) {
            try (FileOutputStream f = new FileOutputStream(log, log.length() < LOG_LIMIT)) {
                f.write((stamp + " " + line + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                Log.w(TAG, "location.log", e);
            }
        }
    }
}
