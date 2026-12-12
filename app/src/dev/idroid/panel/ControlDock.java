// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * The iPhone's buttons and iDroid's tools, over the panel: a round button at the screen's side
 * that, tapped, turns its tools out around it in a half circle. The side button, the volume
 * keys and Home follow the finger (held for as long as it is down: two fingers hold two of
 * them, the side button and a volume key together, as on the phone); the others act when let
 * go (an IPA file to install, the ring/silent switch, a screenshot, the app switcher).
 *
 * The round button is dragged to either side and stays there. Held without moving it, it
 * opens the tools to be taken out: a tool dragged out of the circle stays on the screen as a
 * small button of its own, and one dropped back on the round button goes away again.
 *
 * Touches that find none of this go on to the panel under it (the view takes no touch it
 * does not use: MainActivity puts it over the panel in a FrameLayout).
 */
final class ControlDock extends View {
    private static final String PREFS = "control-dock";

    /** What the activity does for the tools that are not the phone's buttons. */
    interface Host {
        /** Lets the user pick IPA files and installs them (Installer). */
        void pickIpa();
    }

    /** A tool: a button of the phone's (HOLD: down with the finger) or an action (on release). */
    enum Tool {
        IPA(false, 0, R.string.dock_ipa),
        SIDE(true, PanelLink.USAGE_POWER, R.string.dock_side),
        VOLUME_UP(true, PanelLink.USAGE_VOLUME_UP, R.string.dock_volume_up),
        VOLUME_DOWN(true, PanelLink.USAGE_VOLUME_DOWN, R.string.dock_volume_down),
        RINGER(false, 0, R.string.dock_ringer_ring),
        SCREENSHOT(false, 0, R.string.dock_screenshot),
        HOME(true, PanelLink.USAGE_HOME, R.string.dock_home),
        SWITCHER(false, 0, R.string.dock_switcher);

        final boolean hold;
        final int usage;
        final int label;

        Tool(boolean hold, int usage, int label) {
            this.hold = hold;
            this.usage = usage;
            this.label = label;
        }
    }

    /** A tool taken out of the circle, where it is on the screen (fractions of the view). */
    private static final class Pin {
        final Tool tool;
        float xf, yf;

        Pin(Tool tool, float xf, float yf) {
            this.tool = tool;
            this.xf = xf;
            this.yf = yf;
        }
    }

    private static final int ON_NOTHING = 0, ON_DOCK = 1, ON_ITEM = 2, ON_PIN = 3, OUTSIDE = 4;

    /** A finger on the view: what it came down on and what it does. */
    private static final class Grab {
        int on;
        Tool tool;
        Pin pin;
        float downX, downY, x, y;
        boolean dragging, keyDown, cancelled;
    }

    private final Supplier<PanelLink> link;
    private final Host host;
    private final SharedPreferences kept;
    private final Tool[] tools = Tool.values();
    private final List<Pin> pins = new ArrayList<>();
    private final SparseArray<Grab> grabs = new SparseArray<>();
    private final android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());

    private final float density, slop;
    private final float dockR, itemR, ringR, pinR, edge;

    private boolean right = true;  // the side the round button is on
    private float yf = 0.62f;      // and how far down, of the room it has
    private float dockX = Float.NaN, dockY;  // its center while dragged or settling
    private float open;            // 0: closed, 1: the circle out
    private boolean opened, editing;
    private ValueAnimator openAnim, settleAnim;
    private long touchedAt = SystemClock.uptimeMillis();

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dash = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF oval = new RectF();

    ControlDock(Context context, Supplier<PanelLink> link, Host host) {
        super(context);
        this.link = link;
        this.host = host;
        density = getResources().getDisplayMetrics().density;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        dockR = 27 * density;
        itemR = 23 * density;
        ringR = 120 * density;
        pinR = 21 * density;
        edge = 8 * density;
        kept = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        right = kept.getBoolean("right", true);
        yf = kept.getFloat("y", 0.62f);
        readPins(kept.getString("pins", ""));
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(11 * getResources().getDisplayMetrics().scaledDensity);
        text.setColor(0xFFFFFFFF);
        text.setShadowLayer(3 * density, 0, density, 0xC0000000);
        text.setFakeBoldText(true);
        dash.setStyle(Paint.Style.STROKE);
        dash.setStrokeWidth(1.5f * density);
        dash.setColor(0xCCFFFFFF);
        dash.setPathEffect(new DashPathEffect(new float[] {5 * density, 4 * density}, 0));
        setContentDescription(context.getString(R.string.dock_open));
        setVisibility(shown(context) ? VISIBLE : GONE);
        handler.postDelayed(idle, 3500);
    }

    // ---- the setting (SettingsActivity) ----

    static boolean shown(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("shown", true);
    }

    static void setShown(Context c, boolean on) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("shown", on).apply();
    }

    /** The setting, again (the activity comes back from the settings). */
    void refreshShown() {
        boolean on = shown(getContext());
        if (on == (getVisibility() == VISIBLE)) return;
        if (!on) {
            releaseAll();
            close();
        }
        setVisibility(on ? VISIBLE : GONE);
    }

    /** The activity goes away: no button of iOS's stays held. */
    void releaseAll() {
        for (int i = 0; i < grabs.size(); i++) {
            Grab g = grabs.valueAt(i);
            if (g.keyDown) key(g.tool, false);
            g.keyDown = false;
            g.cancelled = true;
        }
        grabs.clear();
        handler.removeCallbacks(longPress);
        invalidate();
    }

    // ---- where things are ----

    private float dockCenterX() {
        if (!Float.isNaN(dockX)) return dockX;
        return right ? getWidth() - edge - dockR : edge + dockR;
    }

    /** The room the round button has, top to bottom: the circle fits above and below it. */
    private float topY() {
        return Math.min(getHeight() / 2f, ringR + itemR + 20 * density);
    }

    private float bottomY() {
        return Math.max(getHeight() / 2f, getHeight() - ringR - itemR - 28 * density);
    }

    private float dockCenterY() {
        if (!Float.isNaN(dockX)) return dockY;
        return topY() + (bottomY() - topY()) * yf;
    }

    /** Tool i's angle in the circle, out at the end of its turn (top to bottom, facing the screen). */
    private double angle(int i) {
        double t = tools.length == 1 ? 0.5 : i / (double) (tools.length - 1);
        double a = -90 + 180 * t;            // on the left side: from up, through right, to down
        if (right) a = 270 - 180 * t;        // on the right: from up, through left, to down
        return Math.toRadians(a);
    }

    /** Where tool i is now, as the circle turns out: `out` takes x and y. */
    private void itemCenter(int i, float[] out) {
        float p = itemProgress(i);
        double turn = Math.toRadians(110) * (1 - p) * (right ? -1 : 1);
        double a = angle(i) - turn;
        float r = ringR * p;
        out[0] = dockCenterX() + (float) (Math.cos(a) * r);
        out[1] = dockCenterY() + (float) (Math.sin(a) * r);
    }

    /** Each tool a little after the one before it. */
    private float itemProgress(int i) {
        float lag = 0.35f * i / Math.max(1, tools.length - 1);
        float p = (open * (1 + 0.35f) - lag);
        return Math.max(0, Math.min(1, p));
    }

    private float pinX(Pin p) {
        return clamp(p.xf * getWidth(), pinR, getWidth() - pinR);
    }

    private float pinY(Pin p) {
        return clamp(p.yf * getHeight(), pinR, getHeight() - pinR);
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : v > hi ? hi : v;
    }

    private static float dist(float x0, float y0, float x1, float y1) {
        return (float) Math.hypot(x0 - x1, y0 - y1);
    }

    private final float[] at = new float[2];

    /** What a finger at x, y comes down on: ON_DOCK, ON_ITEM (index in `which[0]`), ON_PIN, ON_NOTHING. */
    private int hit(float x, float y, int[] which) {
        if (dist(x, y, dockCenterX(), dockCenterY()) <= dockR + 8 * density) return ON_DOCK;
        if (opened && open > 0.85f) {
            for (int i = 0; i < tools.length; i++) {
                itemCenter(i, at);
                if (dist(x, y, at[0], at[1]) <= itemR + 6 * density) {
                    which[0] = i;
                    return ON_ITEM;
                }
            }
        }
        for (int i = pins.size() - 1; i >= 0; i--) {
            Pin p = pins.get(i);
            if (dist(x, y, pinX(p), pinY(p)) <= pinR + 6 * density) {
                which[0] = i;
                return ON_PIN;
            }
        }
        return ON_NOTHING;
    }

    // ---- touches ----

    private final int[] which = new int[1];
    private Grab dockGrab;  // the finger on the round button, for its long press

    private final Runnable longPress = () -> {
        Grab g = dockGrab;
        if (g == null || g.dragging || g.cancelled) return;
        g.cancelled = true;  // its release is not a tap
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        setEditing(!editing);
    };

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int i = e.getActionIndex();
                float x = e.getX(i), y = e.getY(i);
                int on = hit(x, y, which);
                if (on == ON_NOTHING) {
                    // Nothing of the dock: the panel's, unless the circle is out (a touch away closes it).
                    if (action == MotionEvent.ACTION_DOWN && !opened) return false;
                    on = OUTSIDE;
                }
                wake();
                Grab g = new Grab();
                g.on = on;
                g.downX = g.x = x;
                g.downY = g.y = y;
                if (on == ON_ITEM) g.tool = tools[which[0]];
                if (on == ON_PIN) {
                    g.pin = pins.get(which[0]);
                    g.tool = g.pin.tool;
                }
                grabs.put(e.getPointerId(i), g);
                if (on == ON_DOCK) {
                    dockGrab = g;
                    handler.removeCallbacks(longPress);
                    handler.postDelayed(longPress, ViewConfiguration.getLongPressTimeout());
                } else if (on == OUTSIDE) {
                    if (!editing) close();
                } else if (!editing) {
                    press(g);
                }
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_MOVE:
                touchedAt = SystemClock.uptimeMillis();
                for (int i = 0; i < e.getPointerCount(); i++) {
                    Grab g = grabs.get(e.getPointerId(i));
                    if (g == null || g.cancelled) continue;
                    g.x = e.getX(i);
                    g.y = e.getY(i);
                    if (!g.dragging && dist(g.x, g.y, g.downX, g.downY) > slop) {
                        // The round button moves, and in the editing a tool comes out or a kept one moves.
                        if (g.on == ON_DOCK && !opened) {
                            g.dragging = true;
                            handler.removeCallbacks(longPress);
                            if (settleAnim != null) settleAnim.cancel();
                            dockX = dockCenterX();
                            dockY = dockCenterY();
                        } else if (editing && (g.on == ON_ITEM || g.on == ON_PIN)) {
                            g.dragging = true;
                        } else if (g.on == ON_DOCK) {
                            handler.removeCallbacks(longPress);
                        }
                    }
                    if (g.dragging && g.on == ON_DOCK) {
                        dockX = clamp(g.x, dockR, getWidth() - dockR);
                        dockY = clamp(g.y, topY(), bottomY());
                    }
                }
                invalidate();
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP: {
                int id = e.getPointerId(e.getActionIndex());
                Grab g = grabs.get(id);
                grabs.remove(id);
                if (g != null) release(g, false);
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                for (int i = 0; i < grabs.size(); i++) release(grabs.valueAt(i), true);
                grabs.clear();
                invalidate();
                return true;
            default:
                return true;
        }
    }

    /** Touched: the round button shows fully again. */
    private void wake() {
        touchedAt = SystemClock.uptimeMillis();
        animate().cancel();
        setAlpha(1f);
    }

    private void press(Grab g) {
        if (g.tool == null) return;
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        if (g.tool.hold) {
            key(g.tool, true);
            g.keyDown = true;
        }
    }

    private void release(Grab g, boolean cancel) {
        if (g == dockGrab) {
            dockGrab = null;
            handler.removeCallbacks(longPress);
        }
        if (g.keyDown) {
            key(g.tool, false);
            g.keyDown = false;
        }
        if (g.on == ON_DOCK) {
            if (g.dragging) settle();
            else if (!g.cancelled && !cancel) {
                if (editing) setEditing(false);
                else if (opened) close();
                else openUp();
            }
            return;
        }
        if (cancel || g.cancelled) return;
        if (editing) {
            if (!g.dragging) return;
            if (g.on == ON_ITEM && dist(g.x, g.y, dockCenterX(), dockCenterY()) > ringR + itemR) {
                takeOut(g.tool, g.x, g.y);
            } else if (g.on == ON_PIN) {
                if (dist(g.x, g.y, dockCenterX(), dockCenterY()) <= dockR + pinR) pins.remove(g.pin);
                else {
                    g.pin.xf = g.x / getWidth();
                    g.pin.yf = g.y / getHeight();
                }
                savePins();
            }
            return;
        }
        if (g.tool != null && !g.tool.hold) act(g.tool);
    }

    /** The round button, let go: to the nearer side. */
    private void settle() {
        final float fromX = dockX, fromY = dockY;
        right = fromX > getWidth() / 2f;
        float room = bottomY() - topY();
        yf = room <= 0 ? 0.5f : clamp((fromY - topY()) / room, 0, 1);
        kept.edit().putBoolean("right", right).putFloat("y", yf).apply();
        final float toX = right ? getWidth() - edge - dockR : edge + dockR;
        settleAnim = ValueAnimator.ofFloat(0, 1).setDuration(220);
        settleAnim.setInterpolator(new DecelerateInterpolator());
        settleAnim.addUpdateListener(a -> {
            float t = (float) a.getAnimatedValue();
            dockX = fromX + (toX - fromX) * t;
            dockY = fromY;
            if (t >= 1) dockX = Float.NaN;
            updateExclusion();
            invalidate();
        });
        settleAnim.start();
    }

    // ---- what the tools do ----

    private void key(Tool t, boolean down) {
        PanelLink l = link.get();
        if (l != null && t.usage != 0) l.key(t.usage, down);
    }

    private void act(Tool t) {
        PanelLink l = link.get();
        switch (t) {
            case IPA:
                close();
                host.pickIpa();
                break;
            case RINGER:
                // The ring/silent switch, turned (until the phone's own ringer mode changes: MainActivity).
                if (l != null) l.ringer(!l.ringing());
                break;
            case SCREENSHOT:
                // The side button and volume up together, as on a phone without a Home button.
                if (l == null) break;
                l.key(PanelLink.USAGE_POWER, true);
                handler.postDelayed(() -> press(PanelLink.USAGE_VOLUME_UP, true), 40);
                handler.postDelayed(() -> press(PanelLink.USAGE_VOLUME_UP, false), 200);
                handler.postDelayed(() -> press(PanelLink.USAGE_POWER, false), 220);
                break;
            case SWITCHER:
                // Home twice, quickly: SpringBoard's app switcher.
                close();
                if (l == null) break;
                l.key(PanelLink.USAGE_HOME, true);
                handler.postDelayed(() -> press(PanelLink.USAGE_HOME, false), 60);
                handler.postDelayed(() -> press(PanelLink.USAGE_HOME, true), 160);
                handler.postDelayed(() -> press(PanelLink.USAGE_HOME, false), 220);
                break;
            default:
                break;
        }
        invalidate();
    }

    private void press(int usage, boolean down) {
        PanelLink l = link.get();
        if (l != null) l.key(usage, down);
    }

    // ---- the circle ----

    private void openUp() {
        opened = true;
        animateOpen(1);
        handler.removeCallbacks(autoClose);
        handler.postDelayed(autoClose, 8000);
    }

    private void close() {
        if (!opened && open == 0) return;
        opened = false;
        editing = false;
        animateOpen(0);
    }

    private void setEditing(boolean on) {
        editing = on;
        if (on) {
            if (!opened) openUp();
            handler.removeCallbacks(autoClose);
            Toast.makeText(getContext(), R.string.dock_edit_hint, Toast.LENGTH_LONG).show();
        } else {
            close();
        }
        invalidate();
    }

    private final Runnable autoClose = new Runnable() {
        @Override
        public void run() {
            if (!opened || editing) return;
            if (grabs.size() > 0 || SystemClock.uptimeMillis() - touchedAt < 7000) {
                handler.postDelayed(this, 2000);
                return;
            }
            close();
        }
    };

    /** Left alone and closed, the round button fades back. */
    private final Runnable idle = new Runnable() {
        @Override
        public void run() {
            if (!opened && grabs.size() == 0 && getAlpha() > 0.5f && SystemClock.uptimeMillis() - touchedAt > 3000)
                animate().alpha(0.5f).setDuration(400).start();
            handler.postDelayed(this, 1500);
        }
    };

    private void animateOpen(float to) {
        if (openAnim != null) openAnim.cancel();
        openAnim = ValueAnimator.ofFloat(open, to).setDuration(to > open ? 380 : 220);
        openAnim.setInterpolator(to > open ? new OvershootInterpolator(1.1f) : new DecelerateInterpolator());
        openAnim.addUpdateListener(a -> {
            open = (float) a.getAnimatedValue();
            invalidate();
        });
        openAnim.start();
    }

    private void takeOut(Tool t, float x, float y) {
        for (int i = pins.size() - 1; i >= 0; i--) if (pins.get(i).tool == t) pins.remove(i);
        pins.add(new Pin(t, x / getWidth(), y / getHeight()));
        savePins();
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
    }

    private void readPins(String s) {
        for (String one : s.split(";")) {
            String[] f = one.split(":");
            if (f.length != 3) continue;
            try {
                pins.add(new Pin(Tool.valueOf(f[0]), Float.parseFloat(f[1]), Float.parseFloat(f[2])));
            } catch (IllegalArgumentException ignored) {
                // A tool of another version.
            }
        }
    }

    private void savePins() {
        StringBuilder s = new StringBuilder();
        for (Pin p : pins) s.append(p.tool.name()).append(':').append(p.xf).append(':').append(p.yf).append(';');
        kept.edit().putString("pins", s.toString()).apply();
        updateExclusion();
    }

    // ---- Android's edge gestures ----

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        updateExclusion();
    }

    /** No back gesture starts on the round button or a kept tool (Android's cap applies). */
    private void updateExclusion() {
        if (Build.VERSION.SDK_INT < 29 || getWidth() == 0) return;
        List<Rect> rects = new ArrayList<>();
        float x = dockCenterX(), y = dockCenterY(), r = dockR + 4 * density;
        rects.add(new Rect((int) (x - r), (int) (y - r), (int) (x + r), (int) (y + r)));
        for (Pin p : pins) {
            float px = pinX(p), py = pinY(p), pr = pinR + 4 * density;
            rects.add(new Rect((int) (px - pr), (int) (py - pr), (int) (px + pr), (int) (py + pr)));
        }
        setSystemGestureExclusionRects(rects);
    }

    @Override
    protected void onDetachedFromWindow() {
        handler.removeCallbacksAndMessages(null);
        releaseAll();
        super.onDetachedFromWindow();
    }

    // ---- drawing ----

    @Override
    protected void onDraw(Canvas c) {
        if (getWidth() == 0) return;
        float cx = dockCenterX(), cy = dockCenterY();
        if (open > 0) {
            // A shade behind the circle, so its tools read over any picture.
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(((int) (Math.min(1, open) * 0x55) << 24));
            c.drawCircle(cx, cy, (ringR + itemR + 30 * density) * Math.min(1, open), fill);
            for (int i = 0; i < tools.length; i++) {
                if (itemProgress(i) <= 0) continue;
                itemCenter(i, at);
                drawTool(c, tools[i], at[0], at[1], itemR * (0.4f + 0.6f * itemProgress(i)),
                        held(tools[i]), true, itemProgress(i));
            }
        }
        for (Pin p : pins) {
            Grab g = grabOf(p);
            float x = g != null && g.dragging ? g.x : pinX(p), y = g != null && g.dragging ? g.y : pinY(p);
            drawTool(c, p.tool, x, y, pinR, held(p.tool), false, 1);
            if (editing) c.drawCircle(x, y, pinR + 4 * density, dash);
        }
        // A tool being taken out, under the finger.
        for (int i = 0; i < grabs.size(); i++) {
            Grab g = grabs.valueAt(i);
            if (g.on == ON_ITEM && g.dragging) drawTool(c, g.tool, g.x, g.y, pinR, false, false, 1);
        }
        drawDock(c, cx, cy);
    }

    private Grab grabOf(Pin p) {
        for (int i = 0; i < grabs.size(); i++) if (grabs.valueAt(i).pin == p) return grabs.valueAt(i);
        return null;
    }

    private boolean held(Tool t) {
        for (int i = 0; i < grabs.size(); i++) {
            Grab g = grabs.valueAt(i);
            if (g.tool == t && !g.cancelled && !g.dragging && !editing) return true;
        }
        return false;
    }

    private void drawDock(Canvas c, float cx, float cy) {
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(0xD91C1C1E);
        c.drawCircle(cx, cy, dockR, fill);
        float t = Math.min(1, Math.max(0, open));
        // The rings of the closed button turn into a cross as the circle comes out.
        stroke.setColor(0xFFFFFFFF);
        if (t < 1) {
            int a = (int) (255 * (1 - t));
            fill.setColor((a * 0x40 / 255) << 24 | 0xFFFFFF);
            c.drawCircle(cx, cy, dockR * 0.74f, fill);
            fill.setColor((a * 0x70 / 255) << 24 | 0xFFFFFF);
            c.drawCircle(cx, cy, dockR * 0.54f, fill);
            fill.setColor(a << 24 | 0xFFFFFF);
            c.drawCircle(cx, cy, dockR * 0.36f, fill);
        }
        if (t > 0) {
            c.save();
            c.rotate(135 * t, cx, cy);
            stroke.setStrokeWidth(2.4f * density);
            stroke.setAlpha((int) (255 * t));
            float s = dockR * 0.38f;
            c.drawLine(cx - s, cy, cx + s, cy, stroke);
            c.drawLine(cx, cy - s, cx, cy + s, stroke);
            c.restore();
            stroke.setAlpha(255);
        }
        if (editing) c.drawCircle(cx, cy, dockR + 4 * density, dash);
    }

    private void drawTool(Canvas c, Tool tool, float x, float y, float r, boolean down, boolean label, float alpha) {
        int a = (int) (255 * Math.max(0, Math.min(1, alpha)));
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(down ? 0xFFFFFFFF : 0xE62C2C2E);
        fill.setAlpha(down ? a : a * 0xE6 / 255);
        c.drawCircle(x, y, r, fill);
        int ink = down ? 0xFF1C1C1E : 0xFFFFFFFF;
        stroke.setColor(ink);
        stroke.setAlpha(a);
        stroke.setStrokeWidth(Math.max(1.5f * density, r * 0.09f));
        fill.setColor(ink);
        fill.setAlpha(a);
        float s = r * 0.48f;
        c.save();
        c.translate(x, y);
        drawIcon(c, tool, s);
        c.restore();
        if (label && alpha > 0.6f) {
            text.setAlpha(a);
            c.drawText(getContext().getString(labelOf(tool)), x, y + r + text.getTextSize() + 2 * density, text);
        }
    }

    private int labelOf(Tool t) {
        if (t == Tool.RINGER) {
            PanelLink l = link.get();
            return l != null && !l.ringing() ? R.string.dock_ringer_silent : R.string.dock_ringer_ring;
        }
        return t.label;
    }

    /** The tool's mark, drawn around 0, 0 in a box of 2s. */
    private void drawIcon(Canvas c, Tool t, float s) {
        path.reset();
        switch (t) {
            case SIDE:  // the power mark
                oval.set(-s * 0.8f, -s * 0.7f, s * 0.8f, s * 0.9f);
                c.drawArc(oval, -55, 290, false, stroke);
                c.drawLine(0, -s * 0.95f, 0, -s * 0.05f, stroke);
                break;
            case VOLUME_UP:
            case VOLUME_DOWN:
                speaker(c, s);
                c.drawLine(s * 0.35f, 0, s * 0.95f, 0, stroke);
                if (t == Tool.VOLUME_UP) c.drawLine(s * 0.65f, -s * 0.3f, s * 0.65f, s * 0.3f, stroke);
                break;
            case HOME:
                path.moveTo(-s * 0.85f, -s * 0.05f);
                path.lineTo(0, -s * 0.85f);
                path.lineTo(s * 0.85f, -s * 0.05f);
                path.moveTo(-s * 0.6f, -s * 0.25f);
                path.lineTo(-s * 0.6f, s * 0.8f);
                path.lineTo(s * 0.6f, s * 0.8f);
                path.lineTo(s * 0.6f, -s * 0.25f);
                c.drawPath(path, stroke);
                break;
            case SCREENSHOT: {
                float o = s * 0.85f, k = s * 0.4f;
                for (int sx = -1; sx <= 1; sx += 2)
                    for (int sy = -1; sy <= 1; sy += 2) {
                        path.moveTo(sx * o, sy * (o - k));
                        path.lineTo(sx * o, sy * o);
                        path.lineTo(sx * (o - k), sy * o);
                    }
                c.drawPath(path, stroke);
                c.drawCircle(0, 0, s * 0.22f, fill);
                break;
            }
            case SWITCHER:
                oval.set(-s * 0.85f, -s * 0.55f, s * 0.25f, s * 0.75f);
                c.drawRoundRect(oval, s * 0.18f, s * 0.18f, stroke);
                path.moveTo(-s * 0.45f, -s * 0.8f);
                path.lineTo(s * 0.85f, -s * 0.8f);
                path.lineTo(s * 0.85f, s * 0.45f);
                c.drawPath(path, stroke);
                break;
            case RINGER: {
                // A bell; struck through at silent.
                path.moveTo(-s * 0.75f, s * 0.45f);
                path.quadTo(-s * 0.55f, s * 0.25f, -s * 0.55f, -s * 0.1f);
                path.cubicTo(-s * 0.55f, -s * 0.95f, s * 0.55f, -s * 0.95f, s * 0.55f, -s * 0.1f);
                path.quadTo(s * 0.55f, s * 0.25f, s * 0.75f, s * 0.45f);
                path.close();
                c.drawPath(path, stroke);
                c.drawCircle(0, s * 0.72f, s * 0.15f, fill);
                PanelLink l = link.get();
                if (l != null && !l.ringing()) c.drawLine(-s * 0.85f, -s * 0.85f, s * 0.85f, s * 0.85f, stroke);
                break;
            }
            case IPA:
                // An arrow down into a tray.
                c.drawLine(0, -s * 0.9f, 0, s * 0.25f, stroke);
                path.moveTo(-s * 0.4f, -s * 0.15f);
                path.lineTo(0, s * 0.25f);
                path.lineTo(s * 0.4f, -s * 0.15f);
                path.moveTo(-s * 0.85f, s * 0.2f);
                path.lineTo(-s * 0.85f, s * 0.8f);
                path.lineTo(s * 0.85f, s * 0.8f);
                path.lineTo(s * 0.85f, s * 0.2f);
                c.drawPath(path, stroke);
                break;
            default:
                break;
        }
    }

    private void speaker(Canvas c, float s) {
        path.moveTo(-s * 0.95f, -s * 0.3f);
        path.lineTo(-s * 0.6f, -s * 0.3f);
        path.lineTo(-s * 0.1f, -s * 0.75f);
        path.lineTo(-s * 0.1f, s * 0.75f);
        path.lineTo(-s * 0.6f, s * 0.3f);
        path.lineTo(-s * 0.95f, s * 0.3f);
        path.close();
        c.drawPath(path, fill);
        path.reset();
    }
}
