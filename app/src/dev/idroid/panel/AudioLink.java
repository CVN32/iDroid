// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The client end of ikernel's audio link (kernel/hostlink.h): what the phone's speaker
 * plays, played on this device. The link is up once the phone's audio server is, and sends
 * samples only while something plays there. Reconnects for as long as it runs.
 */
final class AudioLink {
    private static final int FORMAT = 0x55414449;  // 'IDAU'

    private volatile boolean running = true;
    private boolean started;
    private int port = PanelLink.PORT + 1;
    private volatile Socket socket;
    private Thread thread;
    /** When samples that were not silence last came (SystemClock.uptimeMillis), 0: none yet.
     *  The link sends samples only while iOS's audio server runs the speaker, and it goes on
     *  running it, silent, for a while after the last sound: silence does not count. */
    private volatile long heardAt;

    /** iOS has played sound within the last `millis` (MediaButtons: what plays now). */
    boolean playedWithin(long millis) {
        long at = heardAt;
        return at != 0 && android.os.SystemClock.uptimeMillis() - at < millis;
    }

    /** Whether 16-bit little-endian samples hold more than the least bits' noise. */
    private static boolean audible(byte[] b, int length) {
        for (int i = 0; i + 1 < length; i += 2) {
            int v = (short) ((b[i] & 0xff) | (b[i + 1] << 8));
            if (v > 32 || v < -32) return true;
        }
        return false;
    }

    synchronized void start(int port) {
        if (!running || started || port <= 0) return;
        this.port = port;
        started = true;
        thread = new Thread(this::run, "audio-link");
        thread.start();
    }

    void stop() {
        Socket s;
        Thread t;
        synchronized (this) {
            running = false;
            s = socket;
            t = thread;
        }
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
        if (t != null) t.interrupt();
    }

    private void run() {
        byte[] header = new byte[16];
        while (running) {
            AudioTrack track = null;
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 1000);  // the port after the panel's
                s.setTcpNoDelay(true);
                synchronized (this) {
                    if (!running) break;
                    socket = s;
                }
                DataInputStream in = new DataInputStream(s.getInputStream());
                in.readFully(header);
                ByteBuffer h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
                int magic = h.getInt(), rate = h.getInt(), channels = h.getInt(), bits = h.getInt();
                if (magic != FORMAT || bits != 16 || channels < 1 || channels > 2 || rate < 8000 || rate > 192000)
                    throw new IOException("unexpected format");
                int frame = channels * 2;
                int mask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
                int tenth = rate / 10 * frame;  // bytes in 100 ms
                track = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setSampleRate(rate).setChannelMask(mask)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                        .setBufferSizeInBytes(Math.max(2 * tenth,
                                AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build();
                track.play();
                byte[] samples = new byte[tenth / 10];  // 10 ms
                final int target = rate * 8 / 100;      // frames the track should have ahead: 80 ms
                byte[] cushion = new byte[target * frame];  // that much silence
                float level = 0;                        // frames it has, averaged over half a second
                int written = 0;                        // frames given to it (wraps, as its position does)
                int playing = rate;                     // the rate it plays at
                while (running) {
                    in.readFully(samples);
                    if (audible(samples, samples.length)) heardAt = android.os.SystemClock.uptimeMillis();
                    int ahead = written - track.getPlaybackHeadPosition();
                    if (ahead <= 0) {
                        // Sound starts, or the track ran dry: samples arrive a cycle of the
                        // phone's mixer at a time and not evenly, so the track gets a head
                        // start, or it would run dry at every late cycle from here on.
                        written += Math.max(0, track.write(cushion, 0, cushion.length)) / frame;
                        level = target;
                    } else if (ahead * frame + in.available() > 3 * tenth) {
                        // Far behind (the track was held up): what is over 100 ms is lost,
                        // rather than the sound staying late.
                        int skip = Math.min(in.available(), ahead * frame + in.available() - tenth);
                        skip -= skip % frame;
                        while (skip > 0) skip -= in.skipBytes(Math.min(skip, samples.length));
                    }
                    // The phone's clock and this device's are not one (the emulator's differ
                    // by a thousandth): the track plays up to half a percent slower or
                    // faster, as it has less or more ahead than it should.
                    level += (ahead - level) / 50;
                    float off = Math.max(-1, Math.min(1, (level - target) / target));
                    int now = rate + Math.round(off * 10) * rate / 2000;
                    if (now != playing) {
                        track.setPlaybackRate(now);
                        playing = now;
                    }
                    int w = track.write(samples, 0, samples.length);
                    if (w < 0) throw new IOException("AudioTrack: " + w);
                    written += w / frame;
                }
            } catch (IOException | RuntimeException e) {
                // Not running yet, gone, or no way to play this: try again.
            } finally {
                synchronized (this) {
                    socket = null;
                }
                if (track != null) track.release();
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }
}
