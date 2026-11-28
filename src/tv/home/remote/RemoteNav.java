package tv.home.remote;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.media.AudioManager;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Drives the Netflix phone app with a TV remote.
 *
 * The Netflix app already has keyboard focus (it is built for Chromebooks), it just never shows
 * where the focus is, and its own arrow handling gets stuck on some rows. So:
 *  - each arrow press picks the next card on screen and asks Netflix to focus it (ACTION_FOCUS).
 *    Netflix then scrolls by itself, exactly like a TV app: no swipes. A card's parts (picture,
 *    title logo, "..." button) count as one card, so one press moves one card / one row;
 *  - a white box is drawn around whatever Netflix has focused and follows it while it scrolls;
 *  - OK clicks the focused item; Left at the start of a row jumps to the tab bar
 *    (Home / Clips / Search / My Netflix) and Up from there comes back;
 *  - the on-screen keyboard: arrows move over the keys, OK types the key, Back closes it;
 *  - video player: OK = play/pause (media key), Left/Right go to Netflix itself (10 s seek),
 *    Up/Down show the controls and select the top/bottom buttons (Episodes, Audio & Subtitles...);
 *  - the duplicate press some IR remotes send (same key again within ~60 ms) is dropped.
 * Hold OK for a second to turn the helper off or on.
 *
 * adb test hook (sender needs the DUMP permission, i.e. adb shell):
 *   adb shell am broadcast -p tv.home.remote -a tv.home.remote.DEBUG --es key DOWN|UP|LEFT|RIGHT|OK|DUMP|TREE
 */
public class RemoteNav extends AccessibilityService {
    private static final String TAG = "TvRemote";
    private static final String NETFLIX = "com.netflix.mediaclient";
    private static final String DEBUG_ACTION = "tv.home.remote.DEBUG";
    private static final long BOUNCE_MS = 120;
    private static final long REPEAT_MS = 170;
    private static final long LONG_PRESS_MS = 900;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private WindowManager wm;
    private Box box;
    private WindowManager.LayoutParams boxParams;
    private boolean boxShown;
    private final Rect boxRect = new Rect();

    private boolean enabled = true;
    private boolean afterScroll;
    private boolean inPlayer;
    private boolean sideMode;     // player: one of the top/bottom buttons is selected
    private boolean sawPlayer;    // last scan found the video player's surface
    private int playerWindowId = -1;
    private String sideId = "";   // the top/bottom player button we selected (Netflix moves its own focus)
    private final Rect sideRect = new Rect();
    private long sideTime;
    private long lastKeyTime;

    private int lastKey;
    private long lastUpTime, lastHandled;
    private boolean swallowUp;
    private boolean okDown, okLongFired;
    private final Runnable okLong = new Runnable() {
        @Override public void run() {
            okLongFired = true;
            enabled = !enabled;
            if (!enabled) { stopTracking(); hideBox(); }
            toast(enabled ? "Remote helper on" : "Remote helper off (hold OK to turn on)");
        }
    };

    // ------------------------------------------------------------------ pointer mode
    // Shared with the Settings screen (same app). A free cursor you drive with the D-pad and
    // click with OK, for the places Netflix's own focus gets stuck (episode lists, the Resume
    // button). Taps go straight to the spot on screen, so focus does not matter.
    static final String PREFS = "navprefs";
    static final String KEY_SPEED = "speed";              // 1..5
    static final String KEY_POINTER_DEFAULT = "pointer_default";
    static final String KEY_EDGE = "edge_scroll";
    private android.content.SharedPreferences prefs;
    private boolean pointerMode;        // live: cursor navigation is on right now
    private boolean pointerDefault;     // the saved default for when Netflix opens
    private boolean edgeScroll = true;
    private int speedLevel = 3;         // 1..5
    private Cursor cursor;
    private WindowManager.LayoutParams curParams;
    private boolean cursorShown;
    private float cx, cy;               // cursor position in screen pixels
    private int heldDir;                // bitmask of held arrows: 1=L 2=R 4=U 8=D
    private boolean gliding;            // the hold-to-move loop is running
    private long lastHeldDown;          // last time a held arrow sent a down (for the missed-release safety)
    private float accel = 1f;           // ramps up while an arrow is held
    private boolean magnet = true;      // snap onto the bottom tab bar (option B)
    private static final boolean LOG_KEYS = false;  // set true to log remote key timing while tuning
    private static final long HOLD_DELAY = 240;     // a press held this long starts gliding; shorter = a single step
    private static final long COAST = 150;          // after an UP, wait this long for a new down before ending the hold
    private static final long MAGNET_HOLD = 300;    // how long the cursor rests on the tab bar before it lets go
    private static final long IDLE_MS = 2500;       // cursor fades away after this long with no movement
    private static final int BAR_BAND = 74;         // px from the bottom where the tab-bar magnet engages
    private static final int BAR_CENTER = 42;       // px from the bottom the cursor snaps to (the tab bar's middle)
    // one precise step for a single press, by speed level 1..5 (kept small so taps place the cursor exactly)
    private static final float[] TAP_PX = { 8f, 12f, 17f, 24f, 33f };
    static final String KEY_MAGNET = "magnet";
    private long edgeSince;             // when the cursor first got pinned at a pushed edge
    private static final long FRAME_MS = 24;        // ~41 fps
    private static final float ACCEL_STEP = 0.045f, ACCEL_MAX = 1.9f;
    private static final long EDGE_DELAY = 260, EDGE_COOLDOWN = 520;
    // px per frame at accel 1, by speed level 1..5
    static final float[] SPEED_PX = { 5f, 9f, 15f, 23f, 34f };

    private static final int BAR_NONE = 0, BAR_TOP = 1, BAR_BOTTOM = 2;

    /** One button/tile on screen, with its live node (recycled after each key press). */
    private static final class Item {
        final Rect r = new Rect();
        String label = "";
        String id = "";
        int bar = BAR_NONE;         // part of a floating bar drawn over the list
        boolean focused;
        boolean selected;           // the current tab
        boolean clickable;          // false: only used to see where the focus is
        boolean visible = true;     // false: scrolled out, only used to find a card's picture
        int group;                  // one card in a Netflix row (picture, title, "..." button); 0 = none
        AccessibilityNodeInfo node;
    }

    // ------------------------------------------------------------------ lifecycle

    @Override protected void onServiceConnected() {
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        box = new Box(this);
        boxParams = new WindowManager.LayoutParams(1, 1,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        boxParams.gravity = Gravity.TOP | Gravity.START;
        boxParams.windowAnimations = 0;
        try {
            // Test hook for adb only: the sender must hold DUMP, which normal apps can't get.
            registerReceiver(debug, new IntentFilter(DEBUG_ACTION), "android.permission.DUMP", handler);
        } catch (Throwable t) { Log.w(TAG, "debug hook: " + t); }

        // Pointer-mode cursor: a full-screen, untouchable overlay we draw the cursor into.
        cursor = new Cursor(this);
        DisplayMetrics dm = getResources().getDisplayMetrics();
        curParams = new WindowManager.LayoutParams(dm.widthPixels, dm.heightPixels,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        curParams.gravity = Gravity.TOP | Gravity.START;
        curParams.x = 0; curParams.y = 0; curParams.windowAnimations = 0;
        cx = dm.widthPixels / 2f; cy = dm.heightPixels / 2f;
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        prefs.registerOnSharedPreferenceChangeListener(prefListener);
        loadPrefs();
        pointerMode = true;        // pointer-only build; the old focus box is gone
        Log.i(TAG, "connected v4 pointer-only speed=" + speedLevel);
    }

    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener prefListener =
            new android.content.SharedPreferences.OnSharedPreferenceChangeListener() {
        @Override public void onSharedPreferenceChanged(android.content.SharedPreferences sp, String key) {
            loadPrefs();
        }
    };

    private void loadPrefs() {
        if (prefs == null) return;
        speedLevel = Math.max(1, Math.min(5, prefs.getInt(KEY_SPEED, 3)));
        edgeScroll = prefs.getBoolean(KEY_EDGE, true);
        magnet = prefs.getBoolean(KEY_MAGNET, true);
        // Pointer is the only mode now; the old focus box has been removed, so nothing turns it off.
    }

    // ------------------------------------------------------------------ pointer: state

    /** Cursor nav is actually running: on, helper enabled, and Netflix is the app on screen. */
    private boolean pointerActive() {
        return pointerMode && enabled && netflixActive();
    }

    private void setPointer(boolean on) {
        pointerMode = on;
        if (on) { stopTracking(); hideBox(); handler.removeCallbacks(refocus); ensureCursor(); }
        else { stopHeldAll(); hideCursor(); handler.postDelayed(refocus, 150); }
    }

    private void togglePointer() {
        setPointer(!pointerMode);
        toast(pointerMode ? "Pointer: move with arrows, OK clicks" : "Pointer off (box navigation)");
    }

    private void changeSpeed(int delta) {
        speedLevel = Math.max(1, Math.min(5, speedLevel + delta));
        if (prefs != null) prefs.edit().putInt(KEY_SPEED, speedLevel).apply();
        toast("Pointer speed " + speedLevel + "/5");
    }

    private void ensureCursor() { if (pointerActive()) showCursor(); }
    private final Runnable ensureCursorR = new Runnable() { @Override public void run() { ensureCursor(); } };

    private void showCursor() {
        if (wm == null) return;
        if (!cursorShown) {
            cursor.setPos(cx, cy);
            try { wm.addView(cursor, curParams); cursorShown = true; } catch (Throwable t) { Log.w(TAG, "cursor add: " + t); }
        }
        handler.removeCallbacks(idleHide);
        handler.postDelayed(idleHide, IDLE_MS);   // fade away if it is not moved
    }

    private final Runnable idleHide = new Runnable() { @Override public void run() { hideCursor(); } };

    /** Called whenever the cursor moves: make sure it is visible and restart the idle timer. */
    private void moved() {
        if (!cursorShown) showCursor();
        else { handler.removeCallbacks(idleHide); handler.postDelayed(idleHide, IDLE_MS); }
    }

    private void hideCursor() {
        if (!cursorShown || wm == null) return;
        try { wm.removeView(cursor); } catch (Throwable ignored) { }
        cursorShown = false;
    }

    // ------------------------------------------------------------------ pointer: movement

    private static int dirBit(int k) {
        switch (k) {
            case KeyEvent.KEYCODE_DPAD_LEFT:  return 1;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 2;
            case KeyEvent.KEYCODE_DPAD_UP:    return 4;
            case KeyEvent.KEYCODE_DPAD_DOWN:  return 8;
            default: return 0;
        }
    }

    // A single press is a small precise step (TAP_PX). Holding the key past HOLD_DELAY turns into a
    // smooth glide that accelerates and scrolls at the edges. Built to survive remotes that, while a key
    // is held, send a burst of down/up pairs instead of one long press: an UP only ends the move after a
    // short COAST with no new down, so those bursts read as one continuous hold.
    private int pressDir;             // the direction of the current press sequence
    private long pressStart;          // when this press sequence began (for HOLD_DELAY)
    private long magnetSince;         // when the glide first entered the bottom bar band

    private void pointerArrow(KeyEvent ev, int k) {
        int bit = dirBit(k);
        if (bit == 0) return;
        long now = SystemClock.uptimeMillis();
        if (ev.getAction() == KeyEvent.ACTION_DOWN) {
            if (LOG_KEYS) Log.d(TAG, "arrow DOWN " + KeyEvent.keyCodeToString(k) + " rc=" + ev.getRepeatCount() + " t=" + now);
            handler.removeCallbacks(releaseR);          // a fresh down cancels a pending release (burst remotes)
            boolean fresh = heldDir == 0;
            heldDir = bit;
            lastHeldDown = now;
            ensureCursor();
            if (fresh) {
                pressDir = bit; pressStart = now; magnetSince = 0; accel = 1f; gliding = false;
                nudge(bit);                             // immediate precise step
                handler.removeCallbacks(tick);
                handler.post(tick);                     // engine decides tap-vs-glide by elapsed time
            } else if (bit != pressDir) {
                pressDir = bit; pressStart = now; magnetSince = 0; accel = 1f; gliding = false;
                nudge(bit);                             // direction changed: treat as a new press
            }
        } else if (ev.getAction() == KeyEvent.ACTION_UP) {
            if (LOG_KEYS) Log.d(TAG, "arrow UP   " + KeyEvent.keyCodeToString(k) + " t=" + now);
            handler.removeCallbacks(releaseR);
            handler.postDelayed(releaseR, COAST);       // end only if no new down arrives within COAST
        }
    }

    private final Runnable releaseR = new Runnable() {
        @Override public void run() { heldDir = 0; gliding = false; edgeSince = 0; magnetSince = 0; handler.removeCallbacks(tick); }
    };

    private void stopHeldAll() { heldDir = 0; gliding = false; edgeSince = 0; magnetSince = 0;
        handler.removeCallbacks(releaseR); handler.removeCallbacks(tick); }

    /** One precise step for a single press. */
    private void nudge(int bit) {
        float s = TAP_PX[speedLevel - 1];
        float dx = 0, dy = 0;
        if ((bit & 1) != 0) dx -= s;
        if ((bit & 2) != 0) dx += s;
        if ((bit & 4) != 0) dy -= s;
        if ((bit & 8) != 0) dy += s;
        cx = clamp(cx + dx, 0, screenW());
        cy = clamp(cy + dy, 0, screenH());
        if (magnet && dy > 0) { int h = screenH(); if (cy > h - BAR_BAND) cy = h - BAR_CENTER; }  // land on tab bar
        cursor.setPos(cx, cy);
        moved();
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!pointerActive() || heldDir == 0) { gliding = false; return; }
            long now = SystemClock.uptimeMillis();
            // Safety: if a release was missed and nothing refreshed the hold, stop instead of running away.
            if (now - lastHeldDown > 1500) { heldDir = 0; gliding = false; edgeSince = 0; magnetSince = 0; return; }
            if (now - pressStart < HOLD_DELAY) { handler.postDelayed(this, FRAME_MS); return; }   // still a tap, wait
            if (!gliding) { gliding = true; accel = 1f; }
            float v = SPEED_PX[speedLevel - 1] * accel;
            float dx = 0, dy = 0;
            if ((heldDir & 1) != 0) dx -= v;
            if ((heldDir & 2) != 0) dx += v;
            if ((heldDir & 4) != 0) dy -= v;
            if ((heldDir & 8) != 0) dy += v;
            int w = screenW(), h = screenH();
            float nx = cx + dx, ny = cy + dy;
            boolean pin = false;
            if (nx < 0) { nx = 0; if (dx < 0) pin = true; }
            if (nx > w) { nx = w; if (dx > 0) pin = true; }
            if (ny < 0) { ny = 0; if (dy < 0) pin = true; }
            if (ny > h) { ny = h; if (dy > 0) pin = true; }
            cx = nx; cy = ny;
            // Bottom tab-bar magnet (option B): rest on the bar for a moment so it is easy to land on.
            // Keep holding down past MAGNET_HOLD and it lets go, so you can still scroll the page.
            if (magnet && dy > 0 && cy > h - BAR_BAND) {
                if (magnetSince == 0) magnetSince = now;
                if (now - magnetSince < MAGNET_HOLD) { cy = h - BAR_CENTER; pin = false; }
            } else magnetSince = 0;
            cursor.setPos(cx, cy);
            moved();
            accel = Math.min(ACCEL_MAX, accel + ACCEL_STEP);
            if (edgeScroll && pin) {
                if (edgeSince == 0) edgeSince = now;
                else if (now - edgeSince > EDGE_DELAY) { edgeSwipe(dx, dy); edgeSince = now + EDGE_COOLDOWN - EDGE_DELAY; }
            } else edgeSince = 0;
            handler.postDelayed(this, FRAME_MS);
        }
    };

    /** Cursor jammed at an edge while still pushing out: swipe the content so more scrolls in. */
    private void edgeSwipe(float dx, float dy) {
        int w = screenW(), h = screenH();
        float x1, y1, x2, y2;
        if (Math.abs(dy) >= Math.abs(dx)) {
            // vertical: push down -> content scrolls up (drag up), and vice-versa
            x1 = x2 = clamp(cx, 40, w - 40);
            if (dy > 0) { y1 = h * 0.72f; y2 = h * 0.30f; } else { y1 = h * 0.30f; y2 = h * 0.72f; }
        } else {
            // horizontal: push right -> row scrolls left (drag left), and vice-versa
            y1 = y2 = clamp(cy, 40, h - 40);
            if (dx > 0) { x1 = w * 0.72f; x2 = w * 0.28f; } else { x1 = w * 0.28f; x2 = w * 0.72f; }
        }
        Path p = new Path(); p.moveTo(x1, y1); p.lineTo(x2, y2);
        try {
            dispatchGesture(new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(p, 0, 180)).build(), null, null);
        } catch (Throwable t) { Log.w(TAG, "edge swipe: " + t); }
    }

    private void tapAtCursor() {
        // In the player, while you are just watching (cursor faded out), OK taps the centre to bring up
        // the controls / pause, so you do not have to go hunting with the pointer.
        if (inPlayer && !cursorShown) { tap(screenW() / 2, screenH() / 2); return; }
        showCursor();
        cursor.flash();
        tap((int) cx, (int) cy);
    }

    private static float clamp(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }
    private int screenW() { return getResources().getDisplayMetrics().widthPixels; }
    private int screenH() { return getResources().getDisplayMetrics().heightPixels; }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e == null) return;
        CharSequence pkg = e.getPackageName();
        boolean netflix = pkg != null && NETFLIX.contentEquals(pkg);
        switch (e.getEventType()) {
            case AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED:
                if (netflix) {
                    CharSequence cls = e.getClassName();
                    String c = cls == null ? "" : cls.toString();
                    if (c.contains("PlayerActivity")) { inPlayer = true; playerWindowId = e.getWindowId(); }
                    else if (c.startsWith("com.netflix") || c.startsWith("o.")) inPlayer = false;
                    sideMode = false;
                    if (!kbSel.isEmpty() && keyboardVisible()) break;   // typing: keep the box on the key
                    stopTracking();
                    hideBox();
                    stopHeldAll();
                    handler.postDelayed(ensureCursorR, 450);   // keep the cursor on every Netflix screen (browse, title, player, keyboard)
                    // A new screen or a sheet: show where Netflix put the focus, if anywhere.
                    handler.removeCallbacks(refocus);
                    handler.postDelayed(refocus, 500);
                } else if (pkg != null && !pkg.toString().startsWith("com.android.systemui") && !netflixActive()) {
                    stopTracking();
                    hideBox();
                    stopHeldAll();
                    hideCursor();
                }
                break;
            case AccessibilityEvent.TYPE_VIEW_FOCUSED:
                if (netflix && enabled && kbSel.isEmpty()) {   // while typing, the box stays on the key
                    AccessibilityNodeInfo src = e.getSource();
                    if (src != null) {
                        Rect r = new Rect();
                        src.getBoundsInScreen(r);
                        if (src.isFocused() && small(r)) track(src); else src.recycle();
                    }
                }
                break;
            case AccessibilityEvent.TYPE_VIEW_SCROLLED:
                if (netflix && tracked != null && kbSel.isEmpty()) restartPolling();
                break;
        }
    }

    private final Runnable refocus = new Runnable() {
        @Override public void run() {
            if (!enabled || pointerMode || !kbSel.isEmpty() || !netflixActive()) return;
            List<Item> items = scan();
            Item f = focusedOf(items);
            if (f != null && f.visible) track(AccessibilityNodeInfo.obtain(f.node));
            recycle(items);
        }
    };

    @Override public void onInterrupt() { stopTracking(); hideBox(); stopHeldAll(); hideCursor(); }

    @Override public void onDestroy() {
        stopTracking();
        hideBox();
        stopHeldAll();
        hideCursor();
        handler.removeCallbacksAndMessages(null);
        try { if (prefs != null) prefs.unregisterOnSharedPreferenceChangeListener(prefListener); } catch (Throwable ignored) { }
        try { unregisterReceiver(debug); } catch (Throwable ignored) { }
        super.onDestroy();
    }

    // ------------------------------------------------------------------ keys

    @Override protected boolean onKeyEvent(KeyEvent ev) {
        int k = ev.getKeyCode();
        boolean arrow = k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_DPAD_DOWN
                || k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT;
        boolean ok = k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER
                || k == KeyEvent.KEYCODE_NUMPAD_ENTER;
        if (!arrow && !ok) {
            boolean up = ev.getAction() == KeyEvent.ACTION_UP;
            if (ev.getAction() == KeyEvent.ACTION_DOWN)
                Log.d(TAG, "KEY " + k + " " + KeyEvent.keyCodeToString(k));   // diagnostic: which button is which
            // Mode (pointer vs box) is changed only in the settings screen now, so no stray remote
            // button can flip it by accident.
            // In pointer mode, FF/REW (or Ch+/Ch-) nudge the cursor speed live.
            if (pointerMode && netflixActive() && enabled) {
                if (k == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD || k == KeyEvent.KEYCODE_CHANNEL_UP
                        || k == KeyEvent.KEYCODE_PAGE_UP) { if (up) changeSpeed(+1); return true; }
                if (k == KeyEvent.KEYCODE_MEDIA_REWIND || k == KeyEvent.KEYCODE_CHANNEL_DOWN
                        || k == KeyEvent.KEYCODE_PAGE_DOWN) { if (up) changeSpeed(-1); return true; }
            }
            if (k == KeyEvent.KEYCODE_BACK && ev.getAction() == KeyEvent.ACTION_UP && !kbSel.isEmpty()) {
                kbSel.setEmpty();                 // Back closes the keyboard
                hideBox();
                return false;
            }
            if (k == KeyEvent.KEYCODE_BACK && ev.getAction() == KeyEvent.ACTION_UP) {
                // Back changes the screen: drop the box, then find Netflix's focus again.
                stopTracking();
                hideBox();
                handler.removeCallbacks(refocus);
                handler.postDelayed(refocus, 600);
            }
            return false;
        }
        if (!netflixActive()) { hideBox(); return false; }
        boolean kb = keyboardVisible();
        if (!kb && !kbSel.isEmpty()) { kbSel.setEmpty(); hideBox(); ensureCursor(); }
        if (kb && !enabled) return false;

        // Pointer is the whole model: it drives browse, title pages, the player and the on-screen
        // keyboard. Arrows move the cursor, OK clicks the spot under it (including a key, to type).
        if (pointerMode && enabled) {
            // In the player, while just watching (cursor faded out), the arrows run the playback:
            // Left/Right pass through so Netflix does its own 10-second skip, Up/Down bring the cursor
            // back so you can point at the on-screen controls, OK brings up the controls / pauses.
            if (inPlayer && !cursorShown) {
                if (k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT) return false;
                if (arrow) { if (ev.getAction() == KeyEvent.ACTION_DOWN) showCursor(); return true; }
                if (ok) return handleOk(ev);
                return true;
            }
            if (ok) return handleOk(ev);
            if (arrow) { pointerArrow(ev, k); return true; }
            return true;
        }

        // Drop the remote's duplicate press.
        if (ev.getAction() == KeyEvent.ACTION_DOWN && ev.getRepeatCount() == 0) {
            if (k == lastKey && ev.getEventTime() - lastUpTime < BOUNCE_MS) { swallowUp = true; return true; }
            lastKey = k;
        } else if (ev.getAction() == KeyEvent.ACTION_UP) {
            boolean dup = swallowUp && k == lastKey;
            swallowUp = false;
            lastUpTime = ev.getEventTime();
            if (dup) return true;
        }

        if (kb) {
            // On-screen keyboard: arrows move over the keys, OK types the key.
            if (ev.getAction() == KeyEvent.ACTION_DOWN) {
                long now = SystemClock.uptimeMillis();
                if (ev.getRepeatCount() > 0 && (ok || now - lastHandled < REPEAT_MS)) return true;
                lastHandled = now;
                if (!keyboardKey(ok ? KeyEvent.KEYCODE_DPAD_CENTER : k)) return false;
            }
            return true;
        }
        if (ok) return handleOk(ev);
        if (!enabled) return false;
        if (inPlayer && !sideMode && (k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT)
                && onPlayerSurface()) {
            // Netflix's player seeks 10 s on Left/Right by itself: let the key through, no delay.
            lastKeyTime = SystemClock.uptimeMillis();
            return false;
        }
        if (ev.getAction() == KeyEvent.ACTION_DOWN) {
            long now = SystemClock.uptimeMillis();
            if (ev.getRepeatCount() > 0 && now - lastHandled < REPEAT_MS) return true;   // holding the key
            lastHandled = now;
            arrowKey(k);
        }
        return true;
    }

    private boolean handleOk(KeyEvent ev) {
        if (ev.getAction() == KeyEvent.ACTION_DOWN) {
            if (ev.getRepeatCount() == 0) {
                okDown = true;
                okLongFired = false;
                handler.postDelayed(okLong, LONG_PRESS_MS);
            }
            return enabled;
        }
        if (ev.getAction() == KeyEvent.ACTION_UP) {
            handler.removeCallbacks(okLong);
            boolean consume = enabled || okLongFired;
            if (okDown && !okLongFired && enabled) {
                lastKeyTime = SystemClock.uptimeMillis();
                if (pointerMode) tapAtCursor();
                else if (!inPlayer || !playerKey(KeyEvent.KEYCODE_DPAD_CENTER)) press();
            }
            okDown = false;
            return consume;
        }
        return enabled;
    }

    private void arrowKey(int k) {
        long t0 = SystemClock.uptimeMillis();
        lastKeyTime = t0;
        if (!inPlayer || !playerKey(k)) move(k);
        Log.d(TAG, KeyEvent.keyCodeToString(k) + " handled in " + (SystemClock.uptimeMillis() - t0) + " ms");
    }

    // ------------------------------------------------------------------ navigation

    private void move(int key) {
        List<Item> items = scan();
        try {
            if (!anyClickable(items)) return;
            Item cur = focusedOf(items);
            if (cur == null) {
                // Nothing focused yet (first press, or after a touch): start on the first tile.
                Item first = primary(items, firstVisible(items));
                if (first != null) focus(first, "first");
                return;
            }
            Item target = inner(items, primary(items, pick(items, cur, key)), cur, key);
            final boolean vertical = key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN;
            if (vertical && cur.bar == BAR_NONE && (target == null || target.bar != BAR_NONE) && !afterScroll
                    && scrollPage(cur, key)) {
                // The page goes on below/above: scroll it, then pick again from what came in.
                final int k = key;
                handler.postDelayed(new Runnable() {
                    @Override public void run() { afterScroll = true; try { move(k); } finally { afterScroll = false; } }
                }, 450);
                return;
            }
            if (target == null) {
                Log.d(TAG, "no target " + KeyEvent.keyCodeToString(key) + " from " + cur.r.toShortString());
                track(AccessibilityNodeInfo.obtain(cur.node));
                return;
            }
            focus(target, KeyEvent.keyCodeToString(key).substring(13) + " from " + cur.r.toShortString() + " g" + cur.group + " " + shortLabel(cur));
        } finally {
            recycle(items);
        }
    }

    /**
     * Next item in the key's direction. Tiles in the list win over the floating bars, so the bars
     * are only reached when the list has nothing more in that direction on screen.
     */
    private Item pick(List<Item> items, Item cur, int key) {
        boolean vertical = key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN;
        if (cur.bar == BAR_NONE) {
            Item t = best(items, cur, key, BAR_NONE);
            if (t != null) return t;
            if (key == KeyEvent.KEYCODE_DPAD_UP) return best(items, cur, key, BAR_TOP);
            if (key == KeyEvent.KEYCODE_DPAD_DOWN) return best(items, cur, key, BAR_BOTTOM);
            // Left/Right: the next card may be just off screen; Netflix scrolls the row to it.
            t = offScreen(items, cur, key);
            if (t != null) return t;
            if (key == KeyEvent.KEYCODE_DPAD_LEFT && cur.group != 0) {
                // Start of a row: jump to the tab bar (Home / Clips / Search / My Netflix),
                // like the side menu of a TV app. Up comes back to this card.
                Item tab = currentTab(items);
                if (tab != null) { tabOrigin = cur.label.isEmpty() ? cur.id : cur.label; tabOriginRect.set(cur.r); }
                return tab;
            }
            return null;
        }
        if (cur.bar == BAR_TOP) {
            if (key == KeyEvent.KEYCODE_DPAD_DOWN) {
                Item t = best(items, cur, key, BAR_TOP);           // icons row -> chips row
                if (t != null && t.r.top < cur.r.bottom + 40) return t;
                return primary(items, firstBelow(items, cur));
            }
            return best(items, cur, key, BAR_TOP);
        }
        // Bottom tab bar.
        if (key == KeyEvent.KEYCODE_DPAD_UP) {
            Item back = cameFrom(items);
            if (back != null) return back;
            Item t = best(items, cur, key, BAR_NONE);
            return t != null ? t : best(items, cur, key, BAR_TOP);
        }
        return vertical ? null : best(items, cur, key, BAR_BOTTOM);
    }

    private String tabOrigin = "";
    private final Rect tabOriginRect = new Rect();

    private static Item currentTab(List<Item> items) {
        Item first = null;
        for (Item t : items) {
            if (t.bar != BAR_BOTTOM || !t.clickable) continue;
            if (t.selected) return t;
            if (first == null || t.r.left < first.r.left) first = t;
        }
        return first;
    }

    /** The card Left jumped to the tab bar from, if it is still on screen. */
    private Item cameFrom(List<Item> items) {
        if (tabOriginRect.isEmpty()) return null;
        String want = tabOrigin;
        Rect at = new Rect(tabOriginRect);
        tabOrigin = "";
        tabOriginRect.setEmpty();
        for (Item t : items) {
            if (t.bar != BAR_NONE || !t.clickable || !t.visible) continue;
            boolean same = want.isEmpty() ? Math.abs(t.r.left - at.left) < 24
                    : want.equals(t.label.isEmpty() ? t.id : t.label);
            if (same && Math.abs(t.r.top - at.top) < 40) return t;
        }
        return null;
    }

    /** Next card in the same row that Netflix has built but not scrolled into view yet. */
    private static Item offScreen(List<Item> items, Item cur, int key) {
        if (cur.group == 0) return null;
        Item best = null;
        double bestScore = Double.MAX_VALUE;
        for (Item t : items) {
            if (t.visible || !t.clickable || t.group == 0 || t.group == cur.group || t.bar != BAR_NONE) continue;
            double s = score(cur.r, t.r, key);
            if (s < bestScore) { bestScore = s; best = t; }
        }
        return best;
    }

    private Item best(List<Item> items, Item cur, int key, int bar) {
        boolean vertical = key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN;
        Item t = best(items, cur, key, bar, vertical);
        return t != null || !vertical ? t : best(items, cur, key, bar, false);
    }

    private Item best(List<Item> items, Item cur, int key, int bar, boolean skipParts) {
        Item best = null;
        double bestScore = Double.MAX_VALUE;
        Rect screen = screenRect();
        for (Item t : items) {
            if (t == cur || t.bar != bar || !t.clickable || !t.visible) continue;
            if (cur.group != 0 && t.group == cur.group) continue;                         // same card
            if (bar == BAR_NONE && visibleFraction(t, items, screen) < 0.15f) continue;   // hidden under a bar
            if (skipParts && t.group == 0 && partOfCard(t, items)) continue;
            double s = score(cur.r, t.r, key);
            if (s == Double.MAX_VALUE) continue;
            // A card is entered at its picture: that has to lie in the key's direction too
            // (the text under the next card is "below" this picture, but that card is beside it).
            Item p = primary(items, t);
            if (p != t && score(cur.r, p.r, key) == Double.MAX_VALUE) continue;
            if (s < bestScore) { bestScore = s; best = t; }
        }
        return best;
    }

    /**
     * A big button with buttons on it (the Home billboard with Play / My List): go to the button
     * on it that's closest, like a TV app does.
     */
    private static Item inner(List<Item> items, Item t, Item cur, int key) {
        if (t == null || t.group != 0 || t.bar != BAR_NONE) return t;
        Item best = null;
        double bestD = Double.MAX_VALUE;
        for (Item c : items) {
            if (c == t || !c.clickable || !c.visible || !t.r.contains(c.r) || c.r.equals(t.r)) continue;
            double d = score(cur.r, c.r, key);
            if (d == Double.MAX_VALUE) d = 1e6 + Math.hypot(c.r.centerX() - cur.r.centerX(), c.r.centerY() - cur.r.centerY());
            if (d < bestD) { bestD = d; best = c; }
        }
        return best != null ? best : t;
    }

    /** The card's main part: its top-most button (the picture), even if it is still off screen. */
    private static Item primary(List<Item> items, Item t) {
        if (t == null || t.group == 0) return t;
        Item best = t;
        for (Item c : items) {
            if (c.group != t.group || !c.clickable) continue;
            if (c.r.top < best.r.top - 4 || (Math.abs(c.r.top - best.r.top) <= 4
                    && (long) c.r.width() * c.r.height() > (long) best.r.width() * best.r.height())) best = c;
        }
        return best;
    }

    /**
     * Small buttons printed under a bigger tile (an episode card's title logo and "..." button).
     * Up/Down skip them so one press moves a whole row, like on a real TV app.
     */
    private static boolean partOfCard(Item t, List<Item> items) {
        long area = (long) t.r.width() * t.r.height();
        for (Item c : items) {
            if (c == t || !c.clickable || !c.visible || c.bar != BAR_NONE) continue;
            if ((long) c.r.width() * c.r.height() < area * 2) continue;
            if (t.r.left >= c.r.left - 8 && t.r.right <= c.r.right + 8
                    && t.r.top >= c.r.bottom - 8 && t.r.top - c.r.bottom <= 90) return true;
        }
        return false;
    }

    /** Closest list tile under the top bar, preferring the one straight below. */
    private Item firstBelow(List<Item> items, Item cur) {
        Item best = null;
        double bestD = Double.MAX_VALUE;
        Rect screen = screenRect();
        for (Item t : items) {
            if (t.bar != BAR_NONE || !t.clickable || !t.visible || t.r.top < cur.r.bottom - 8) continue;
            if (t.group == 0 && partOfCard(t, items)) continue;
            if (visibleFraction(t, items, screen) < 0.5f) continue;
            double d = (t.r.top - cur.r.bottom) * 2 + Math.abs(t.r.centerX() - cur.r.centerX());
            if (d < bestD) { bestD = d; best = t; }
        }
        return best;
    }

    /** Part of a tile not covered by the floating bars or the screen edge, 0..1. */
    private static float visibleFraction(Item t, List<Item> items, Rect screen) {
        // The top bar is a full-width strip; the tab bar at the bottom is a small floating pill.
        int top = screen.top;
        Rect pill = null;
        for (Item b : items) {
            if (b.bar == BAR_TOP) top = Math.max(top, b.r.bottom);
            if (b.bar == BAR_BOTTOM) { if (pill == null) pill = new Rect(b.r); else pill.union(b.r); }
        }
        long area = (long) t.r.width() * t.r.height();
        if (area <= 0) return 0f;
        Rect v = new Rect(t.r);
        if (!v.intersect(screen.left, top, screen.right, screen.bottom)) return 0f;
        long shown = (long) v.width() * v.height();
        Rect hidden = new Rect(v);
        if (pill != null && hidden.intersect(pill)) shown -= (long) hidden.width() * hidden.height();
        return Math.max(0, shown) / (float) area;
    }

    /** Scrolls the list that holds the item one page, when nothing more is on screen that way. */
    private boolean scrollPage(Item cur, int key) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return false;
        AccessibilityNodeInfo list = null;
        ArrayList<AccessibilityNodeInfo> stack = new ArrayList<>();
        stack.add(root);
        Rect r = new Rect();
        int cx = cur.r.centerX(), cy = Math.max(0, cur.r.centerY());
        while (!stack.isEmpty()) {
            AccessibilityNodeInfo n = stack.remove(stack.size() - 1);
            n.getBoundsInScreen(r);
            boolean keep = false;
            if (n.isVisibleToUser() && r.contains(cx, Math.min(cy, r.bottom - 1))) {
                if (n.isScrollable() && r.height() > 200) {
                    if (list != null) list.recycle();
                    list = n;          // deepest scrollable under the item wins
                    keep = true;
                }
                for (int i = 0; i < n.getChildCount(); i++) {
                    AccessibilityNodeInfo c = n.getChild(i);
                    if (c != null) stack.add(c);
                }
            }
            if (!keep) n.recycle();
        }
        if (list == null) return false;
        list.getBoundsInScreen(r);
        // Only lists that scroll up/down (not a row of tiles).
        boolean ok = r.height() >= r.width() / 3
                && list.performAction(key == KeyEvent.KEYCODE_DPAD_DOWN
                        ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
        Log.d(TAG, "scroll page " + r.toShortString() + " " + ok);
        list.recycle();
        return ok;
    }

    private static double score(Rect from, Rect to, int key) {
        int fx = from.centerX(), fy = from.centerY(), tx = to.centerX(), ty = to.centerY();
        double along, across;
        switch (key) {
            case KeyEvent.KEYCODE_DPAD_UP:
                if (to.bottom > from.top + 8 || ty >= fy) return Double.MAX_VALUE;
                along = from.top - to.bottom;
                across = Math.max(0, Math.max(to.left - from.right, from.left - to.right)) + Math.abs(tx - fx) * 0.25;
                break;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (to.top < from.bottom - 8 || ty <= fy) return Double.MAX_VALUE;
                along = to.top - from.bottom;
                across = Math.max(0, Math.max(to.left - from.right, from.left - to.right)) + Math.abs(tx - fx) * 0.25;
                break;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (to.right > from.left + 8 || tx >= fx) return Double.MAX_VALUE;
                if (to.bottom <= from.top || to.top >= from.bottom) return Double.MAX_VALUE;    // same row only
                along = from.left - to.right; across = Math.abs(ty - fy); break;
            default:
                if (to.left < from.right - 8 || tx <= fx) return Double.MAX_VALUE;
                if (to.bottom <= from.top || to.top >= from.bottom) return Double.MAX_VALUE;
                along = to.left - from.right; across = Math.abs(ty - fy); break;
        }
        return Math.max(0, along) + across * 3;
    }

    private Item firstVisible(List<Item> items) {
        Item best = null;
        Rect screen = screenRect();
        for (Item t : items) {
            if (t.bar != BAR_NONE || !t.clickable || !t.visible || visibleFraction(t, items, screen) < 0.8f) continue;
            if (best == null || t.r.top < best.r.top - 8 || (Math.abs(t.r.top - best.r.top) <= 8 && t.r.left < best.r.left)) best = t;
        }
        return best;
    }

    private static Item focusedOf(List<Item> items) {
        Item f = null;
        for (Item t : items) {
            if (!t.focused || !t.clickable) continue;
            if (f != null && f.visible && !t.visible) continue;
            if (f == null || (long) t.r.width() * t.r.height() < (long) f.r.width() * f.r.height()) f = t;
        }
        return f;
    }

    /** Ask Netflix to focus the item; it scrolls it into view itself. Falls back to a scroll swipe. */
    private void focus(Item t, String why) {
        boolean ok = t.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        Log.d(TAG, "focus " + why + " -> " + t.r.toShortString() + " g" + t.group + " " + shortLabel(t) + (ok ? "" : " FAILED"));
        if (ok) {
            track(AccessibilityNodeInfo.obtain(t.node));
            return;
        }
        // Some screens don't take focus requests: show the box and press by tapping instead.
        trackRect(t.r);
    }

    private void press() {
        List<Item> items = scan();
        try {
            if (!anyClickable(items)) return;
            Item f = focusedOf(items);
            if (f == null) {
                if (fallbackRect != null) { tap(fallbackRect.centerX(), fallbackRect.centerY()); return; }
                Item first = primary(items, firstVisible(items));
                if (first != null) focus(first, "first");
                return;
            }
            boolean clicked = f.node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            Log.d(TAG, "click " + f.r.toShortString() + " " + shortLabel(f) + (clicked ? "" : " -> tap"));
            if (!clicked) tap(f.r.centerX(), f.r.centerY());
            handler.removeCallbacks(refocus);
            handler.postDelayed(refocus, 700);
        } finally {
            recycle(items);
        }
    }

    // ------------------------------------------------------------------ highlight that follows the focus

    private AccessibilityNodeInfo tracked;
    private boolean loose;
    private Rect fallbackRect;
    private int polls, stable;
    private final Rect pollRect = new Rect();

    private void track(AccessibilityNodeInfo n) {
        if (n != null) n.recycle();   // pointer-only: no focus box, nothing to track
    }

    private void trackRect(Rect r) {
        stopTracking();
        fallbackRect = new Rect(r);
        showBox(r);
    }

    private void restartPolling() {
        polls = 0;
        stable = 0;
        handler.removeCallbacks(watch);
        handler.removeCallbacks(poll);
        handler.postDelayed(poll, 40);
    }

    private void stopTracking() {
        handler.removeCallbacks(poll);
        handler.removeCallbacks(watch);
        if (tracked != null) { tracked.recycle(); tracked = null; }
        fallbackRect = null;
    }

    /** Re-reads the focused tile's position every 40 ms while Netflix scrolls it, until it stops. */
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (tracked == null) return;
            boolean alive;
            try { alive = tracked.refresh(); } catch (Throwable t) { alive = false; }
            if (!alive && loose) { hideBox(); sideMode = false; return; }
            if (!alive || (!loose && !tracked.isFocused())) {
                // The tile was rebuilt while scrolling: look the focus up again.
                tracked.recycle();
                tracked = null;
                List<Item> items = scan();
                Item f = focusedOf(items);
                if (f != null) { tracked = AccessibilityNodeInfo.obtain(f.node); }
                recycle(items);
                if (tracked == null) { hideBox(); return; }
            }
            Rect r = new Rect();
            tracked.getBoundsInScreen(r);
            boolean shown = tracked.isVisibleToUser() && r.width() > 8 && r.height() > 8;
            if (!shown) stable = 0;                       // still scrolling in (or faded out)
            else if (r.equals(boxRect)) stable++;
            else { stable = 0; showBox(r); }
            if (stable < 3 && ++polls < 40) { handler.postDelayed(this, 40); return; }
            if (!shown) { hideBox(); if (loose) sideMode = false; return; }
            handler.postDelayed(watch, 700);
        }
    };

    /** Slow check after the box has settled: hides it when the button fades out (player controls). */
    private final Runnable watch = new Runnable() {
        @Override public void run() {
            if (tracked == null || !boxShown) return;
            if (SystemClock.uptimeMillis() - lastKeyTime > 60000) return;
            boolean alive;
            try { alive = tracked.refresh(); } catch (Throwable t) { alive = false; }
            Rect r = new Rect();
            if (alive) tracked.getBoundsInScreen(r);
            if (!alive || !tracked.isVisibleToUser() || (!loose && !tracked.isFocused()) || r.width() <= 8) {
                hideBox();
                if (loose) { sideMode = false; Log.d(TAG, "player controls faded " + (SystemClock.uptimeMillis() - sideTime) + " ms after select"); }
                return;
            }
            if (!r.equals(boxRect)) { restartPolling(); return; }
            handler.postDelayed(this, 700);
        }
    };

    // ------------------------------------------------------------------ on-screen keyboard

    private final Rect kbSel = new Rect();

    private boolean keyboardKey(int key) {
        List<Item> keys = kbKeys();
        if (keys.isEmpty()) return false;
        stopTracking();
        Item cur = null;
        if (!kbSel.isEmpty()) {
            double bestD = Double.MAX_VALUE;
            for (Item t : keys) {
                double d = Math.hypot(t.r.centerX() - kbSel.centerX(), t.r.centerY() - kbSel.centerY());
                if (d < bestD) { bestD = d; cur = t; }
            }
        }
        if (cur == null) {
            // First press: start on "q" (or the first key there is).
            for (Item t : keys) if (t.label.equals("q")) cur = t;
            if (cur == null) cur = keys.get(0);
            selectKey(cur);
            return true;
        }
        if (key == KeyEvent.KEYCODE_DPAD_CENTER) {
            Log.d(TAG, "type " + cur.label);
            tap(cur.r.centerX(), Math.min(cur.r.centerY(), screenRect().bottom - 6));
            selectKey(cur);
            return true;
        }
        Item best = null;
        double bestScore = Double.MAX_VALUE;
        for (Item t : keys) {
            if (t == cur) continue;
            double sc = score(cur.r, t.r, key);
            if (sc < bestScore) { bestScore = sc; best = t; }
        }
        selectKey(best != null ? best : cur);
        return true;
    }

    private void selectKey(Item t) {
        kbSel.set(t.r);
        Rect r = new Rect(t.r);
        r.intersect(screenRect());
        r.inset(2, 2);
        showBox(r);
    }

    /** The keys of the on-screen keyboard (it describes each key for accessibility). */
    private List<Item> kbKeys() {
        List<Item> out = new ArrayList<>();
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue;
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null) continue;
                ArrayList<AccessibilityNodeInfo> stack = new ArrayList<>();
                stack.add(root);
                Rect r = new Rect();
                Rect screen = screenRect();
                while (!stack.isEmpty()) {
                    AccessibilityNodeInfo n = stack.remove(stack.size() - 1);
                    n.getBoundsInScreen(r);
                    if (n.isVisibleToUser() && Rect.intersects(r, screen)) {
                        CharSequence c = n.getContentDescription();
                        if (c == null || c.length() == 0) c = n.getText();
                        String label = c == null ? "" : c.toString();
                        if (!label.isEmpty() && !label.equals("No suggestion") && r.width() > 8 && r.height() > 8 && small(r)) {
                            Item it = new Item();
                            it.r.set(r);
                            it.label = label;
                            out.add(it);
                        }
                        for (int i = 0; i < n.getChildCount(); i++) {
                            AccessibilityNodeInfo ch = n.getChild(i);
                            if (ch != null) stack.add(ch);
                        }
                    }
                    n.recycle();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "keyboard: " + t);
        }
        return out;
    }

    // ------------------------------------------------------------------ video player

    // Netflix's player buttons carry test ids, which don't change with the language.
    private static final String[] PLAY_IDS = {"pauseButton", "playButton"};
    private static final String[] BACK_IDS = {"backwardSeekButton", "seekBack", "rewindButton"};
    private static final String[] AHEAD_IDS = {"forwardSeekButton", "seekForward"};
    private static final String[] CENTER_IDS = {"pauseButton", "playButton", "playPauseButton", "backwardSeekButton", "forwardSeekButton"};

    /**
     * Remote in the video player: OK = pause/play, Left/Right = 10 s back/ahead, Up/Down = the
     * buttons along the top and bottom (Episodes, Audio & Subtitles, Next Ep...). Once one of those
     * is selected, arrows move between them and OK presses them, until Up/Down leads back to the
     * middle. Returns false when this isn't the player screen (e.g. a sheet is open over it).
     */
    private boolean playerKey(final int key) {
        if (!onPlayerSurface()) { sideMode = false; return false; }  // a sheet/dialog is open over the player
        if (!sideMode && key == KeyEvent.KEYCODE_DPAD_CENTER) {
            // Same as the Play/Pause key: instant, no need to read the screen.
            mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
            Log.d(TAG, "player play/pause");
            return true;
        }
        List<Item> items = scan(true);
        try {
            if (!sawPlayer) { sideMode = false; return false; }
            boolean shown = false;
            for (Item t : items) if (t.clickable && t.visible) { shown = true; break; }
            if (!shown) sideMode = false;
            Item f = sideMode ? findSide(items) : null;
            Log.d(TAG, "player " + KeyEvent.keyCodeToString(key) + " controls=" + shown + " side=" + sideMode
                    + " on=" + (f == null ? "-" : shortLabel(f)));
            if (sideMode && f != null) {
                if (key == KeyEvent.KEYCODE_DPAD_CENTER) { click(f); sideMode = false; return true; }
                Item t = pick(items, f, key);
                if (t == null) { selectSide(f); return true; }
                if (hasId(t, CENTER_IDS)) { sideMode = false; hideBox(); return true; }   // back in the middle
                selectSide(t);
                return true;
            }
            sideMode = false;
            if (key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (!shown) { showControls(); return true; }
                Item from = find(items, PLAY_IDS);
                if (from == null) { from = new Item(); Rect sc = screenRect(); from.r.set(sc.centerX() - 40, sc.centerY() - 40, sc.centerX() + 40, sc.centerY() + 40); }
                Item t = pick(items, from, key);
                if (t != null && !hasId(t, CENTER_IDS)) selectSide(t);
                return true;
            }
            final String[] ids = key == KeyEvent.KEYCODE_DPAD_CENTER ? PLAY_IDS
                    : key == KeyEvent.KEYCODE_DPAD_LEFT ? BACK_IDS : AHEAD_IDS;
            Item b = find(items, ids);
            if (shown && b != null) { clickId(items, ids); return true; }
            showControls();
            handler.postDelayed(new Runnable() {
                @Override public void run() {
                    List<Item> again = scan(true);
                    clickId(again, ids);
                    recycle(again);
                }
            }, 350);
            return true;
        } finally {
            recycle(items);
        }
    }

    private void selectSide(Item t) {
        sideMode = true;
        sideId = t.id + "|" + t.label;
        sideRect.set(t.r);
        t.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        sideTime = SystemClock.uptimeMillis();
        Log.d(TAG, "player select " + shortLabel(t));
        track(AccessibilityNodeInfo.obtain(t.node));
        loose = true;          // Netflix moves its own focus around here: follow the button, not the focus
    }

    private Item findSide(List<Item> items) {
        Item best = null;
        for (Item t : items) {
            if (!t.clickable || !t.visible) continue;
            if ((t.id + "|" + t.label).equals(sideId)) return t;
            if (best == null && t.r.equals(sideRect)) best = t;
        }
        return best;
    }

    private boolean onPlayerSurface() {
        if (playerWindowId < 0) return true;
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                if (w.isActive()) return w.getId() == playerWindowId;
            }
        } catch (Throwable ignored) { }
        return true;
    }

    private void mediaKey(int code) {
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        long t = SystemClock.uptimeMillis();
        am.dispatchMediaKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0));
        am.dispatchMediaKeyEvent(new KeyEvent(t, t + 20, KeyEvent.ACTION_UP, code, 0));
    }

    private void showControls() {
        hideBox();
        Rect s = screenRect();
        tap(s.centerX(), s.height() / 5);
    }

    private static boolean hasId(Item t, String[] ids) {
        for (String w : ids) if (t.id.contains(w)) return true;
        return false;
    }

    private static Item find(List<Item> items, String[] ids) {
        for (Item t : items) if (t.clickable && hasId(t, ids)) return t;
        return null;
    }

    private void clickId(List<Item> items, String[] ids) {
        Item t = find(items, ids);
        if (t == null) { Log.d(TAG, "player: no button " + ids[0]); return; }
        t.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
        click(t);
        if (t.visible) track(AccessibilityNodeInfo.obtain(t.node));
    }

    private void click(Item t) {
        boolean ok = t.node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        Log.d(TAG, "click " + t.r.toShortString() + " " + shortLabel(t) + (ok ? "" : " -> tap"));
        if (!ok) tap(t.r.centerX(), t.r.centerY());
    }

    private static boolean anyClickable(List<Item> items) {
        for (Item t : items) if (t.clickable) return true;
        return false;
    }

    // ------------------------------------------------------------------ screen reading

    /** Reads the clickable/focusable things in Netflix's active window. Skips anything off screen. */
    private List<Item> scan() { return scan(false); }

    /** @param all also read hidden parts (the player's buttons while its controls are faded out) */
    private List<Item> scan(boolean all) {
        long t0 = SystemClock.uptimeMillis();
        List<Item> out = new ArrayList<>();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return out;
        if (root.getPackageName() == null || !NETFLIX.contentEquals(root.getPackageName())) { root.recycle(); return out; }
        Rect screen = screenRect();
        ArrayList<AccessibilityNodeInfo> stack = new ArrayList<>();
        ArrayList<Integer> groups = new ArrayList<>();
        stack.add(root);
        groups.add(0);
        int nextGroup = 1;
        sawPlayer = false;
        Rect r = new Rect();
        while (!stack.isEmpty()) {
            AccessibilityNodeInfo n = stack.remove(stack.size() - 1);
            int g = groups.remove(groups.size() - 1);
            n.getBoundsInScreen(r);
            boolean kept = false;
            boolean visible = n.isVisibleToUser() && Rect.intersects(r, screen);
            // Inside a card, parts scrolled off screen are still read: the card's picture may be one.
            if (visible || g != 0 || all) {
                if (n.isEnabled() && (n.isClickable() || n.isCheckable() || n.isFocusable())
                        && (small(r) || (g != 0 && notHuge(r)))) {
                    Item it = new Item();
                    it.r.set(r);
                    it.visible = visible;
                    it.group = g;
                    CharSequence t = n.getContentDescription();
                    if (t == null || t.length() == 0) t = n.getText();
                    it.label = t == null ? "" : t.toString().toLowerCase(Locale.ROOT);
                    String id = n.getViewIdResourceName();
                    it.id = id == null ? "" : id;
                    if (id != null && (id.contains("tab_bar_item") || id.contains("bottom_nav") || id.contains("navigation_bar_item"))) it.bar = BAR_BOTTOM;
                    else if ((id != null && (id.contains("content_bar_chip") || id.contains("toolbar")))
                            || (g == 0 && r.top < 56 && r.height() <= 64)) it.bar = BAR_TOP;
                    it.focused = n.isFocused();
                    it.selected = n.isSelected();
                    // The current tab isn't clickable, but it has to be reachable to move along the bar.
                    it.clickable = n.isClickable() || n.isCheckable() || (it.bar == BAR_BOTTOM && n.isFocusable());
                    // Focusable-only nodes are kept just when they hold the focus (to know where it is).
                    if (it.clickable || it.focused) { it.node = n; kept = true; out.add(it); }
                }
                String id = n.getViewIdResourceName();
                if (id != null && (id.contains("playerTappableContainer") || id.contains("playPauseButton"))) sawPlayer = true;
                boolean section = id != null && id.contains("Section");   // a Netflix row: each child is one card
                for (int i = 0; i < n.getChildCount(); i++) {
                    AccessibilityNodeInfo ch = n.getChild(i);
                    if (ch == null) continue;
                    stack.add(ch);
                    groups.add(section ? nextGroup++ : g);
                }
            }
            if (!kept) n.recycle();
        }
        Log.d(TAG, "scan " + out.size() + " items in " + (SystemClock.uptimeMillis() - t0) + " ms");
        return out;
    }

    private static void recycle(List<Item> items) {
        for (Item t : items) {
            if (t.node != null) { try { t.node.recycle(); } catch (Throwable ignored) { } t.node = null; }
        }
    }

    private boolean notHuge(Rect r) {
        Rect s = screenRect();
        return (long) r.width() * r.height() < (long) s.width() * s.height() * 0.85;
    }

    private boolean small(Rect r) {
        Rect s = screenRect();
        long area = (long) r.width() * r.height();
        return r.width() > 8 && r.height() > 8 && area < (long) s.width() * s.height() * 0.85;
    }

    private static String shortLabel(Item t) {
        String s = !t.label.isEmpty() ? t.label : t.id;
        int c = s.lastIndexOf(':');
        if (s.startsWith("Pinot") && c > 0) s = s.substring(c + 1);
        return s.length() > 40 ? s.substring(0, 40) : s;
    }

    private boolean netflixActive() {
        AccessibilityNodeInfo root = null;
        try {
            root = getRootInActiveWindow();
            return root != null && root.getPackageName() != null && NETFLIX.contentEquals(root.getPackageName());
        } catch (Throwable t) {
            return false;
        } finally {
            if (root != null) root.recycle();
        }
    }

    private boolean keyboardVisible() {
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                if (w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return true;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    private Rect screenRect() {
        DisplayMetrics m = getResources().getDisplayMetrics();
        return new Rect(0, 0, m.widthPixels, m.heightPixels);
    }

    // ------------------------------------------------------------------ gestures & highlight

    private boolean tap(int x, int y) {
        Path p = new Path();
        p.moveTo(x, y);
        return dispatchGesture(new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 60)).build(), null, null);
    }


    private void showBox(Rect r) {
        if (true) return;   // pointer-only build: the focus box is removed and never drawn
        if (Log.isLoggable(TAG, Log.VERBOSE)) {
            StackTraceElement[] st = new Throwable().getStackTrace();
            Log.v(TAG, "box " + r.toShortString() + " from " + (st.length > 1 ? st[1].getMethodName() + "<" + (st.length > 2 ? st[2].getMethodName() : "") : ""));
        }
        boxRect.set(r);
        int pad = 4;
        boxParams.x = r.left - pad;
        boxParams.y = r.top - pad;
        boxParams.width = Math.max(1, r.width() + pad * 2);
        boxParams.height = Math.max(1, r.height() + pad * 2);
        try {
            if (!boxShown) { wm.addView(box, boxParams); boxShown = true; }
            else wm.updateViewLayout(box, boxParams);
        } catch (Throwable t) {
            Log.w(TAG, "highlight failed: " + t);
        }
    }

    private void hideBox() {
        boxRect.setEmpty();
        if (!boxShown || wm == null) return;
        try { wm.removeView(box); } catch (Throwable ignored) { }
        boxShown = false;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    // ------------------------------------------------------------------ adb test hook

    /**
     * adb shell am broadcast -p tv.home.remote -a tv.home.remote.DEBUG --es key DOWN|UP|LEFT|RIGHT|OK|DUMP
     * Runs the same code as a remote key press (injected adb key events skip accessibility services).
     */
    private final BroadcastReceiver debug = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String k = String.valueOf(i.getStringExtra("key")).toUpperCase(Locale.ROOT);
            switch (k) {
                case "KUP": keyboardKey(KeyEvent.KEYCODE_DPAD_UP); break;
                case "KDOWN": keyboardKey(KeyEvent.KEYCODE_DPAD_DOWN); break;
                case "KLEFT": keyboardKey(KeyEvent.KEYCODE_DPAD_LEFT); break;
                case "KRIGHT": keyboardKey(KeyEvent.KEYCODE_DPAD_RIGHT); break;
                case "KOK": keyboardKey(KeyEvent.KEYCODE_DPAD_CENTER); break;
                case "UP": arrowKey(KeyEvent.KEYCODE_DPAD_UP); break;
                case "DOWN": arrowKey(KeyEvent.KEYCODE_DPAD_DOWN); break;
                case "LEFT": arrowKey(KeyEvent.KEYCODE_DPAD_LEFT); break;
                case "RIGHT": arrowKey(KeyEvent.KEYCODE_DPAD_RIGHT); break;
                case "OK": lastKeyTime = SystemClock.uptimeMillis(); if (!inPlayer || !playerKey(KeyEvent.KEYCODE_DPAD_CENTER)) press(); break;
                case "PON": setPointer(true); break;
                case "POFF": setPointer(false); break;
                case "PTOG": togglePointer(); break;
                case "PTAP": tapAtCursor(); break;
                case "PSD": edgeSwipe(0, 1); break;    // scroll content down (reveal below)
                case "PSU": edgeSwipe(0, -1); break;   // scroll content up (reveal above)
                case "PSR": edgeSwipe(1, 0); break;    // scroll a row to the right
                case "PSL": edgeSwipe(-1, 0); break;   // scroll a row to the left
                case "PAT": {
                    int x = i.getIntExtra("x", (int) cx), y = i.getIntExtra("y", (int) cy);
                    cx = x; cy = y; ensureCursor(); cursor.setPos(cx, cy);
                    Log.d(TAG, "cursor at " + (int) cx + "," + (int) cy);
                    break;
                }
                case "PINFO": Log.d(TAG, "pointer=" + pointerMode + " active=" + pointerActive()
                        + " cur=" + (int) cx + "," + (int) cy + " speed=" + speedLevel + " edge=" + edgeScroll); break;
                case "TREE": tree(); break;
                case "KTREE":
                    for (AccessibilityWindowInfo w : getWindows()) {
                        if (w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                            AccessibilityNodeInfo r = w.getRoot();
                            Log.d(TAG, "ime window " + w + " root=" + (r != null));
                            if (r != null) tree(r, 0);
                        }
                    }
                    break;
                case "WIN": Log.d(TAG, "player=" + inPlayer + " side=" + sideMode + " surface=" + onPlayerSurface() + " pw=" + playerWindowId); break;
                default: dump(); break;
            }
        }
    };

    private void dump() {
        List<Item> items = scan();
        Log.d(TAG, "dump: enabled=" + enabled + " box=" + boxRect.toShortString());
        for (Item t : items) {
            StringBuilder a = new StringBuilder();
            for (AccessibilityNodeInfo.AccessibilityAction x : t.node.getActionList()) a.append(x.getId() > 0xffff ? "x" : Integer.toHexString(x.getId())).append(',');
            Log.d(TAG, (t.focused ? "* " : "  ") + "bar" + t.bar + " g" + t.group + (t.visible ? " " : " hidden ") + t.r.toShortString() + " " + shortLabel(t)
                    + " foc=" + t.node.isFocusable() + " clk=" + t.node.isClickable() + " acts=" + a);
        }
        recycle(items);
    }

    private void tree() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null) tree(root, 0);
    }

    private void tree(AccessibilityNodeInfo n, int depth) {
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        String id = n.getViewIdResourceName();
        CharSequence t = n.getContentDescription();
        if (t == null) t = n.getText();
        Log.d(TAG, "T" + depth + " " + (n.isVisibleToUser() ? "v" : "-") + (n.isClickable() ? "c" : "-") + (n.isFocusable() ? "f" : "-")
                + (n.isFocused() ? "F" : "-") + " " + r.toShortString() + " " + (id == null ? "" : id) + " '" + (t == null ? "" : t) + "'");
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c != null) tree(c, depth + 1);
        }
        n.recycle();
    }

    /** White rounded outline with a dark halo, readable over both dark and bright artwork. */
    private static final class Box extends View {
        private final Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rf = new RectF();

        Box(Context c) {
            super(c);
            halo.setStyle(Paint.Style.STROKE);
            halo.setStrokeWidth(8);
            halo.setColor(0x66000000);
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeWidth(3.5f);
            line.setColor(0xFFFFFFFF);
        }

        @Override protected void onDraw(Canvas c) {
            rf.set(4, 4, getWidth() - 4, getHeight() - 4);
            c.drawRoundRect(rf, 10, 10, halo);
            c.drawRoundRect(rf, 10, 10, line);
        }
    }

    /** An arrow cursor with a black outline (readable on any artwork) and a click ring flash. */
    private static final class Cursor extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path arrow = new Path();
        private float px, py;
        private long flashAt;
        private static final long FLASH_MS = 280;

        Cursor(Context c) {
            super(c);
            setLayerType(LAYER_TYPE_HARDWARE, null);
            fill.setStyle(Paint.Style.FILL); fill.setColor(0xFFFFFFFF);
            edge.setStyle(Paint.Style.STROKE); edge.setStrokeWidth(3f); edge.setColor(0xF0000000);
            edge.setStrokeJoin(Paint.Join.ROUND);
            ring.setStyle(Paint.Style.STROKE); ring.setStrokeWidth(5f); ring.setColor(0xFFFFFFFF);
        }

        void setPos(float x, float y) { px = x; py = y; invalidate(); }
        void flash() { flashAt = SystemClock.uptimeMillis(); invalidate(); }

        @Override protected void onDraw(Canvas c) {
            long dt = SystemClock.uptimeMillis() - flashAt;
            if (flashAt != 0 && dt < FLASH_MS) {
                float f = dt / (float) FLASH_MS;
                ring.setColor((int) ((1f - f) * 255) << 24 | 0x00FFFFFF);
                c.drawCircle(px, py, 10 + f * 42, ring);
                postInvalidateOnAnimation();
            }
            // classic pointer arrow, tip at (px,py), pointing up-left
            arrow.reset();
            arrow.moveTo(px, py);
            arrow.lineTo(px, py + 30);
            arrow.lineTo(px + 8.5f, py + 22);
            arrow.lineTo(px + 14, py + 33);
            arrow.lineTo(px + 19, py + 30.5f);
            arrow.lineTo(px + 13.5f, py + 19.5f);
            arrow.lineTo(px + 23, py + 19.5f);
            arrow.close();
            c.drawPath(arrow, edge);
            c.drawPath(arrow, fill);
        }
    }
}
