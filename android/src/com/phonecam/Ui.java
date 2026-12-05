package com.phonecam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.content.res.ColorStateList;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Look & feel: warm off-white on near-black, one amber accent. Plus the generic control widgets. */
final class Ui {
    static final int ACCENT = 0xFFFFB938;
    static final int FG = 0xFFF3EEE6;
    static final int MUTED = 0x99F3EEE6;
    static final int FAINT = 0x1FF3EEE6;
    static final int PANEL = 0xF0161412;
    static final int GLASS = 0x66000000;
    static final int GOOD = 0xFF7BD88F;

    static float density = 1;

    static int dp(float v) { return Math.round(v * density); }

    static GradientDrawable round(int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    static TextView text(Context c, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    // ---- values ----

    static String format(JSONObject c, double v) {
        switch (c.optString("format")) {
            case "ev": {
                double ev = v * c.optDouble("evStep", 1.0 / 3);
                return Math.abs(ev) < 0.05 ? "0" : String.format(Locale.US, "%+.1f", ev);
            }
            case "iso": return String.valueOf(Math.round(v));
            case "shutter": return shutter((long) v);
            case "focus": {
                double diopters = v * c.optDouble("minFocus", 10);
                if (diopters < 0.05) return "∞";
                double m = 1 / diopters;
                return m < 1 ? Math.round(m * 100) + " cm" : String.format(Locale.US, "%.1f m", m);
            }
            case "zoom": return String.format(Locale.US, "%.1f×", v);
            case "kelvin": return Math.round(v / 50) * 50 + " K";
            case "mbps": return Math.round(v) + " Mbps";
            default: return String.format(Locale.US, "%.2f", v);
        }
    }

    static String shutter(long ns) {
        if (ns >= 500_000_000L) return String.format(Locale.US, "%.1fs", ns / 1e9);
        return "1/" + Math.round(1e9 / ns);
    }

    /** Slider position 0..1 ↔ value, logarithmic where the control asks for it (ISO, shutter, zoom). */
    static double toPos(JSONObject c, double v) {
        double min = c.optDouble("min"), max = c.optDouble("max");
        if (max <= min) return 0;
        if (c.optBoolean("log") && min > 0) return Math.log(v / min) / Math.log(max / min);
        return (v - min) / (max - min);
    }

    static double fromPos(JSONObject c, double p) {
        double min = c.optDouble("min"), max = c.optDouble("max"), step = c.optDouble("step", 0);
        double v = c.optBoolean("log") && min > 0 ? min * Math.pow(max / min, p) : min + p * (max - min);
        if (step > 0) v = Math.round(v / step) * step;
        return Math.max(min, Math.min(max, v));
    }

    static boolean visible(JSONObject c, JSONObject settings) {
        JSONObject cond = c.optJSONObject("if");
        if (cond == null) return true;
        for (java.util.Iterator<String> it = cond.keys(); it.hasNext(); ) {
            String k = it.next();
            if (!String.valueOf(cond.opt(k)).equals(String.valueOf(settings.opt(k)))) return false;
        }
        return true;
    }

    static String optionLabel(JSONObject c, String v) {
        JSONArray o = c.optJSONArray("options");
        for (int i = 0; o != null && i < o.length(); i++)
            if (o.optJSONObject(i).optString("v").equals(v)) return o.optJSONObject(i).optString("l");
        return v;
    }

    static JSONObject find(JSONArray controls, String key) {
        for (int i = 0; controls != null && i < controls.length(); i++)
            if (key.equals(controls.optJSONObject(i).optString("key"))) return controls.optJSONObject(i);
        return null;
    }

    // ---- icons, drawn so they stay crisp and match each other ----

    static final class IconView extends View {
        static final int FLIP = 0, BOLT = 1, SLIDERS = 2, MOON = 3, CLOSE = 4;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int icon;
        private boolean active;
        private String label;

        IconView(Context c, int icon) {
            super(c);
            this.icon = icon;
            setBackground(round(GLASS, 999));
            setClickable(true);
        }

        void setActive(boolean a) { active = a; setBackground(round(a ? ACCENT : GLASS, 999)); invalidate(); }

        void setLabel(String l) { label = l; invalidate(); }

        @Override protected void onDraw(Canvas canvas) {
            int fg = active ? 0xFF1A1714 : FG;
            float s = Math.min(getWidth(), getHeight()) / 44f; // icons are drawn on a 24-unit grid centered in 44
            canvas.save();
            canvas.translate(getWidth() / 2f - 12 * s, getHeight() / 2f - 12 * s);
            p.setColor(fg);
            p.setStrokeWidth(1.8f * s);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setStyle(Paint.Style.STROKE);
            if (label != null) {
                p.setStyle(Paint.Style.FILL);
                p.setTextSize(11 * s);
                p.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
                p.setTextAlign(Paint.Align.CENTER);
                canvas.drawText(label, 12 * s, 16 * s, p);
            } else if (icon == FLIP) {
                android.graphics.RectF r = new android.graphics.RectF(5 * s, 5 * s, 19 * s, 19 * s);
                canvas.drawArc(r, 200, 140, false, p);
                canvas.drawArc(r, 20, 140, false, p);
                Path a = new Path(); // arrowheads at the ends of both arcs
                a.moveTo(16.5f * s, 4.2f * s); a.lineTo(18.6f * s, 7.5f * s); a.lineTo(15f * s, 8.4f * s);
                a.moveTo(7.5f * s, 19.8f * s); a.lineTo(5.4f * s, 16.5f * s); a.lineTo(9f * s, 15.6f * s);
                canvas.drawPath(a, p);
                p.setStyle(Paint.Style.FILL);
                canvas.drawCircle(12 * s, 12 * s, 2.2f * s, p);
            } else if (icon == BOLT) {
                Path b = new Path();
                b.moveTo(13.5f * s, 3 * s); b.lineTo(6 * s, 13.5f * s); b.lineTo(11.5f * s, 13.5f * s);
                b.lineTo(10.5f * s, 21 * s); b.lineTo(18 * s, 10.5f * s); b.lineTo(12.5f * s, 10.5f * s); b.close();
                if (active) p.setStyle(Paint.Style.FILL_AND_STROKE);
                canvas.drawPath(b, p);
            } else if (icon == SLIDERS) {
                float[] ys = {7, 12, 17}, ks = {15, 8, 13.5f};
                for (int i = 0; i < 3; i++) canvas.drawLine(4 * s, ys[i] * s, 20 * s, ys[i] * s, p);
                for (int i = 0; i < 3; i++) {
                    p.setStyle(Paint.Style.FILL);
                    p.setColor(active ? ACCENT : 0xFF2A2724);
                    canvas.drawCircle(ks[i] * s, ys[i] * s, 2.4f * s, p);
                    p.setStyle(Paint.Style.STROKE);
                    p.setColor(fg);
                    canvas.drawCircle(ks[i] * s, ys[i] * s, 2.4f * s, p);
                }
            } else if (icon == MOON) {
                Path m = new Path(), cut = new Path();
                m.addCircle(12 * s, 12 * s, 7.5f * s, Path.Direction.CW);
                cut.addCircle(16 * s, 8.5f * s, 6.5f * s, Path.Direction.CW);
                m.op(cut, Path.Op.DIFFERENCE);
                canvas.drawPath(m, p);
            } else if (icon == CLOSE) {
                canvas.drawLine(7 * s, 7 * s, 17 * s, 17 * s, p);
                canvas.drawLine(17 * s, 7 * s, 7 * s, 17 * s, p);
            }
            canvas.restore();
        }
    }

    // ---- generic control widgets, built from the engine's control descriptors ----

    interface OnSet { void set(String key, Object value); }

    static final class ControlPanel extends LinearLayout {
        private final OnSet onSet;
        private final Map<String, Runnable> updaters = new HashMap<>();
        private final Map<String, Boolean> dragging = new HashMap<>();
        private String signature = "";
        private boolean updating;

        ControlPanel(Context c, OnSet onSet) {
            super(c);
            this.onSet = onSet;
            setOrientation(VERTICAL);
        }

        /** Rebuilds only when the set of visible controls changes; otherwise just refreshes values. */
        void render(JSONArray controls, JSONObject settings, List<String> onlyKeys, boolean groupHeaders) {
            this.settings = settings;
            List<JSONObject> shown = new ArrayList<>();
            StringBuilder sig = new StringBuilder();
            for (int i = 0; controls != null && i < controls.length(); i++) {
                JSONObject c = controls.optJSONObject(i);
                if (onlyKeys != null && !onlyKeys.contains(c.optString("key"))) continue;
                if (!visible(c, settings)) continue;
                shown.add(c);
                sig.append(c.toString());
            }
            if (!sig.toString().equals(signature)) {
                signature = sig.toString();
                removeAllViews();
                updaters.clear();
                String group = null;
                for (JSONObject c : shown) {
                    if (groupHeaders && !c.optString("group").equals(group)) {
                        group = c.optString("group");
                        TextView h = text(getContext(), group.toUpperCase(Locale.US), 11, ACCENT, true);
                        h.setLetterSpacing(0.12f);
                        h.setPadding(0, dp(getChildCount() == 0 ? 4 : 22), 0, dp(4));
                        addView(h);
                    }
                    addView(build(c, settings));
                }
            }
            updating = true;
            for (Runnable r : updaters.values()) r.run();
            updating = false;
        }

        private JSONObject settings = new JSONObject();

        private View build(JSONObject c, JSONObject initial) {
            String key = c.optString("key");
            LinearLayout box = new LinearLayout(getContext());
            box.setOrientation(VERTICAL);
            box.setPadding(0, dp(8), 0, dp(4));
            switch (c.optString("type")) {
                case "choice": {
                    box.addView(text(getContext(), c.optString("label"), 13, MUTED, false));
                    HorizontalScrollView sv = new HorizontalScrollView(getContext());
                    sv.setHorizontalScrollBarEnabled(false);
                    LinearLayout row = new LinearLayout(getContext());
                    row.setPadding(0, dp(6), 0, 0);
                    sv.addView(row);
                    JSONArray opts = c.optJSONArray("options");
                    List<TextView> chips = new ArrayList<>();
                    for (int i = 0; opts != null && i < opts.length(); i++) {
                        final String v = opts.optJSONObject(i).optString("v");
                        TextView chip = text(getContext(), opts.optJSONObject(i).optString("l"), 13, FG, true);
                        chip.setPadding(dp(14), dp(7), dp(14), dp(7));
                        chip.setTag(v);
                        chip.setOnClickListener(x -> onSet.set(key, v));
                        LayoutParams lp = new LayoutParams(-2, -2);
                        lp.rightMargin = dp(6);
                        row.addView(chip, lp);
                        chips.add(chip);
                    }
                    box.addView(sv);
                    updaters.put(key, () -> {
                        String cur = String.valueOf(settings.opt(key));
                        for (TextView chip : chips) {
                            boolean on = chip.getTag().equals(cur);
                            chip.setBackground(round(on ? ACCENT : FAINT, 999));
                            chip.setTextColor(on ? 0xFF1A1714 : FG);
                        }
                    });
                    break;
                }
                case "slider": {
                    LinearLayout head = new LinearLayout(getContext());
                    TextView name = text(getContext(), c.optString("label"), 13, MUTED, false);
                    TextView val = text(getContext(), "", 13, FG, true);
                    head.addView(name, new LayoutParams(0, -2, 1));
                    head.addView(val);
                    box.addView(head);
                    SeekBar sb = new SeekBar(getContext());
                    sb.setMax(1000);
                    sb.setPadding(dp(4), dp(10), dp(4), dp(6));
                    sb.setProgressTintList(ColorStateList.valueOf(ACCENT));
                    sb.setThumbTintList(ColorStateList.valueOf(FG));
                    sb.setProgressBackgroundTintList(ColorStateList.valueOf(0x55F3EEE6));
                    sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                        @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                            if (!user || updating) return;
                            double v = fromPos(c, p / 1000.0);
                            val.setText(format(c, v));
                            onSet.set(key, v);
                        }
                        @Override public void onStartTrackingTouch(SeekBar s) { dragging.put(key, true); }
                        @Override public void onStopTrackingTouch(SeekBar s) { dragging.put(key, false); }
                    });
                    box.addView(sb);
                    updaters.put(key, () -> {
                        double v = settings.optDouble(key, c.optDouble("def"));
                        val.setText(format(c, v));
                        if (!Boolean.TRUE.equals(dragging.get(key))) sb.setProgress((int) Math.round(toPos(c, v) * 1000));
                    });
                    break;
                }
                case "toggle": {
                    LinearLayout row = new LinearLayout(getContext());
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    TextView name = text(getContext(), c.optString("label"), 14, FG, false);
                    name.setSingleLine(false);
                    row.addView(name, new LayoutParams(0, -2, 1));
                    Switch sw = new Switch(getContext());
                    sw.setThumbTintList(new ColorStateList(new int[][]{{android.R.attr.state_checked}, {}}, new int[]{ACCENT, 0xFFBDB7AE}));
                    sw.setTrackTintList(new ColorStateList(new int[][]{{android.R.attr.state_checked}, {}}, new int[]{0x88FFB938, 0x44F3EEE6}));
                    sw.setOnCheckedChangeListener((b, on) -> { if (!updating) onSet.set(key, on); });
                    row.addView(sw);
                    box.addView(row);
                    updaters.put(key, () -> sw.setChecked(settings.optBoolean(key)));
                    break;
                }
            }
            return box;
        }
    }
}
