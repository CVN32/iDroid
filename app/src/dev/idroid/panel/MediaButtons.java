// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;

import java.util.HashSet;
import java.util.Set;

/**
 * Headphones' buttons, to iOS. AirPods and other Bluetooth headphones (and wired ones) are
 * connected to Android, which plays iOS's sound on them (AudioLink plays it on the media
 * stream, and Android routes that to the headphones). Their buttons (a tap or a squeeze for
 * play and pause, two for the next track, three for the one before) reach Android as media
 * keys, which Android gives to the media session of the app that played sound last. This is
 * that session while iOS is on screen, and each key goes over the panel link as the consumer
 * page's key (PanelLink.key), the key iOS's own headphone remotes and keyboards' media keys
 * press, so that iOS's media controls (the app that plays) answer it.
 *
 * And as on an iPhone, sound that plays on headphones pauses when they are taken away
 * (Android's AUDIO_BECOMING_NOISY: the output is about to go back to the speaker).
 *
 * The session says it plays while iOS plays sound, so that Android picks it for the keys and
 * tells the headphones (AVRCP) the right state. It has no notification, so Android shows no
 * media controls of its own for it.
 */
final class MediaButtons {
    // Consumer page usages (HID Usage Tables, Consumer Page 0x0C).
    static final int USAGE_PLAY_PAUSE = 0xCD, USAGE_NEXT = 0xB5, USAGE_PREVIOUS = 0xB6,
            USAGE_FAST_FORWARD = 0xB3, USAGE_REWIND = 0xB4, USAGE_STOP = 0xB7;

    /** What the panel link and the audio link are now: the activity makes new ones each start. */
    interface Links {
        PanelLink panel();
        AudioLink sound();
    }

    private final Context context;
    private final Links links;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Set<Integer> down = new HashSet<>();  // usages pressed and not yet let go
    private MediaSession session;
    private int shown = -1;  // the PlaybackState state the session has

    MediaButtons(Context c, Links links) {
        context = c.getApplicationContext();
        this.links = links;
    }

    void start() {
        if (session != null) return;
        session = new MediaSession(context, "iDroid");
        session.setCallback(callback, handler);
        shown = -1;
        update();
        session.setActive(true);
        IntentFilter noisy = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(becomingNoisy, noisy, Context.RECEIVER_NOT_EXPORTED);
        else context.registerReceiver(becomingNoisy, noisy);
        handler.postDelayed(poll, 500);
    }

    void stop() {
        if (session == null) return;
        handler.removeCallbacks(poll);
        context.unregisterReceiver(becomingNoisy);
        for (int usage : down) send(usage, false);
        down.clear();
        session.setActive(false);
        session.release();
        session = null;
    }

    private boolean playing(long millis) {
        AudioLink s = links.sound();
        return s != null && s.playedWithin(millis);
    }

    /** The session's state follows iOS's sound: playing while it plays. */
    private void update() {
        int state = playing(1500) ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED;
        if (state == shown || session == null) return;
        shown = state;
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        | PlaybackState.ACTION_FAST_FORWARD | PlaybackState.ACTION_REWIND | PlaybackState.ACTION_STOP)
                .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build());
    }

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            update();
            handler.postDelayed(this, 500);
        }
    };

    private void send(int usage, boolean pressed) {
        PanelLink l = links.panel();
        if (l != null) l.key(usage, pressed);
    }

    private void tap(int usage) {
        send(usage, true);
        send(usage, false);
    }

    /** The consumer usage of a media key; 0: not one of them. Play, pause and the headset's
     *  hook all toggle: iOS knows whether it plays, and headphones send play or pause from the
     *  state they were last told, which can be a moment old. */
    static int usageOf(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
                return USAGE_PLAY_PAUSE;
            case KeyEvent.KEYCODE_MEDIA_NEXT: return USAGE_NEXT;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS: return USAGE_PREVIOUS;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD: return USAGE_FAST_FORWARD;
            case KeyEvent.KEYCODE_MEDIA_REWIND: return USAGE_REWIND;
            case KeyEvent.KEYCODE_MEDIA_STOP: return USAGE_STOP;
            default: return 0;
        }
    }

    private final MediaSession.Callback callback = new MediaSession.Callback() {
        @Override
        @SuppressWarnings("deprecation")
        public boolean onMediaButtonEvent(Intent intent) {
            KeyEvent e = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
            if (e == null) return super.onMediaButtonEvent(intent);
            int usage = usageOf(e.getKeyCode());
            if (usage == 0) return super.onMediaButtonEvent(intent);
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
                if (down.add(usage)) send(usage, true);
            } else if (e.getAction() == KeyEvent.ACTION_UP) {
                if (!down.remove(usage)) send(usage, true);  // an up with no down before it: a press all the same
                send(usage, false);
            }
            return true;
        }

        // What other controllers ask for (a watch, the car, the assistant): play and pause
        // only when iOS is not already doing it.
        @Override public void onPlay() { if (!playing(1500)) tap(USAGE_PLAY_PAUSE); }
        @Override public void onPause() { if (playing(1500)) tap(USAGE_PLAY_PAUSE); }
        @Override public void onStop() { if (playing(1500)) tap(USAGE_PLAY_PAUSE); }
        @Override public void onSkipToNext() { tap(USAGE_NEXT); }
        @Override public void onSkipToPrevious() { tap(USAGE_PREVIOUS); }
        @Override public void onFastForward() { tap(USAGE_FAST_FORWARD); }
        @Override public void onRewind() { tap(USAGE_REWIND); }
    };

    /** The headphones went (taken out, switched off, out of range): pause what plays. */
    private final BroadcastReceiver becomingNoisy = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            if (playing(700)) tap(USAGE_PLAY_PAUSE);
        }
    };
}
