package tv.home.remote;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Settings for the Netflix remote helper. Opens from the home screen. Everything is driven by the
 * D-pad: Up/Down moves between rows, Left/Right (or OK) changes the highlighted row's value.
 * Saved into the same SharedPreferences the accessibility service reads live.
 */
public class Settings extends Activity {

    private SharedPreferences p;
    private Row speed, edge, snap;
    private Preview preview;
    private final Handler h = new Handler(Looper.getMainLooper());

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        p = getSharedPreferences(RemoteNav.PREFS, MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0E0E12);
        int pad = dp(32);
        root.setPadding(pad, pad, pad, pad);

        root.addView(text("TV Remote for Netflix", 30, 0xFFFFFFFF, true, dp(2)));
        root.addView(text("Drive the Netflix app with the remote. Arrows move a pointer, OK clicks — handy for "
                + "episode lists and the Resume button. Tap an arrow for a small step; hold it to glide and, at an "
                + "edge, scroll. The ▶▶ / ◀◀ (fast-forward / rewind) buttons change the speed. When you "
                + "open search, the on-screen keyboard works the normal way — arrows hop key to key, OK types.",
                15, 0xFFB9B9C6, false, dp(22)));

        speed = new Row("Pointer speed", new String[]{ "1 – slowest", "2", "3", "4", "5 – fastest" });
        edge = new Row("Edge scrolling", new String[]{ "Off", "On" });
        snap = new Row("Snap to tab bar", new String[]{ "Off", "On" });
        root.addView(speed);
        root.addView(edge);
        root.addView(snap);

        root.addView(text("Live preview — this is how fast the pointer will glide:", 14, 0xFF9A9AA8, false, dp(10)));
        preview = new Preview(this);
        LinearLayout.LayoutParams pv = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56));
        pv.topMargin = dp(4);
        preview.setLayoutParams(pv);
        root.addView(preview);

        root.addView(text("Tip: “Snap to tab bar” makes the pointer rest on the bottom tabs (Home / Search / My Netflix) "
                + "so they are easy to land on; keep holding down to scroll past it.",
                13, 0xFF7A7A88, false, dp(18)));

        // load saved values
        speed.index = clamp(p.getInt(RemoteNav.KEY_SPEED, 3) - 1, 0, 4);
        edge.index = p.getBoolean(RemoteNav.KEY_EDGE, true) ? 1 : 0;
        snap.index = p.getBoolean(RemoteNav.KEY_MAGNET, true) ? 1 : 0;
        speed.refresh(); edge.refresh(); snap.refresh();
        preview.invalidate();

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);
        speed.post(new Runnable() { @Override public void run() { speed.requestFocus(); } });
    }

    @Override protected void onPause() { super.onPause(); preview.running = false; }
    @Override protected void onResume() { super.onResume(); preview.start(); }

    private void save() {
        p.edit()
                .putInt(RemoteNav.KEY_SPEED, speed.index + 1)
                .putBoolean(RemoteNav.KEY_EDGE, edge.index == 1)
                .putBoolean(RemoteNav.KEY_MAGNET, snap.index == 1)
                .apply();
        preview.invalidate();
    }

    // ---- a focusable row: label on the left, value on the right, Left/Right changes it ----
    private final class Row extends TextView {
        final String label; final String[] values; int index;
        Row(String label, String[] values) {
            super(Settings.this);
            this.label = label; this.values = values;
            setFocusable(true); setFocusableInTouchMode(true);
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
            int q = dp(16);
            setPadding(dp(20), q, dp(20), q);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(10);
            setLayoutParams(lp);
            refresh();
        }
        void refresh() {
            setText(label + "     ‹  " + values[index] + "  ›");
            boolean f = isFocused();
            setTextColor(f ? 0xFF101014 : 0xFFEDEDF2);
            setBackgroundColor(f ? 0xFFE50914 : 0xFF1C1C24);   // Netflix red when highlighted
        }
        @Override protected void onFocusChanged(boolean g, int d, android.graphics.Rect r) {
            super.onFocusChanged(g, d, r); refresh();
        }
        @Override public boolean onKeyDown(int k, KeyEvent e) {
            if (k == KeyEvent.KEYCODE_DPAD_LEFT) { index = (index - 1 + values.length) % values.length; refresh(); save(); return true; }
            if (k == KeyEvent.KEYCODE_DPAD_RIGHT || k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER) {
                index = (index + 1) % values.length; refresh(); save(); return true;
            }
            return super.onKeyDown(k, e);
        }
    }

    // ---- a dot that glides left-right at the chosen speed, so the speed is felt not guessed ----
    private final class Preview extends View {
        final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        float x; int dir = 1; boolean running;
        Preview(android.content.Context c) {
            super(c);
            track.setColor(0xFF24242E); dot.setColor(0xFFE50914);
        }
        void start() { if (!running) { running = true; postInvalidateOnAnimation(); } }
        @Override protected void onDraw(Canvas c) {
            float h = getHeight(), w = getWidth(), r = h * 0.28f;
            c.drawRoundRect(0, h/2 - dp(3), w, h/2 + dp(3), dp(3), dp(3), track);
            float v = RemoteNav.SPEED_PX[clamp(speed.index, 0, 4)] * 0.62f;   // ~ same feel as on the TV
            x += dir * v;
            if (x < r) { x = r; dir = 1; }
            if (x > w - r) { x = w - r; dir = -1; }
            c.drawCircle(x, h/2, r, dot);
            if (running) postInvalidateOnAnimation();
        }
    }

    // ---- helpers ----
    private TextView text(String s, int sp, int color, boolean bold, int marginBottom) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        if (bold) t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = marginBottom;
        t.setLayoutParams(lp);
        return t;
    }
    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
    private static int clamp(int v, int lo, int hi) { return v < lo ? lo : (v > hi ? hi : v); }
}
