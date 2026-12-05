package com.phonecam;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraManager;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Size;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.List;

public final class MainActivity extends Activity implements CameraEngine.Listener, Streamer.Listener {
    /** Quick bar sections, Pro-mode style: chip → small card with just those controls. */
    private static final String[] SECTIONS = {"Focus", "Exposure", "White balance", "Zoom"};
    private static final List<List<String>> SECTION_KEYS = Arrays.asList(
            Arrays.asList("af", "focus"),
            Arrays.asList("ae", "ev", "iso", "shutter", "aeLock"),
            Arrays.asList("awb", "kelvin", "awbLock"),
            Arrays.asList("zoom"));

    private final Handler ui = new Handler(Looper.getMainLooper());
    private CameraEngine engine;
    private Streamer streamer;
    private JSONObject state = new JSONObject();
    private JSONObject live = new JSONObject();
    private SurfaceTexture texture;
    private boolean resumed;

    private FrameLayout root;
    private TextureView preview;
    private Reticle reticle;
    private TextView status, info, live1, banner;
    private View statusDot, dim;
    private Ui.IconView flipBtn, torchBtn, focusBtn, settingsBtn;
    private LinearLayout quickBar;
    private FrameLayout quickCard;
    private Ui.ControlPanel quickPanel, settingsPanel;
    private ScrollView settingsSheet;
    private LinearLayout left, right;     // side rails in landscape, top/bottom bars in portrait
    private int openSection = -1;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Ui.density = getResources().getDisplayMetrics().density;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        buildUi();
        JSONObject saved = new JSONObject();
        try { saved = new JSONObject(getSharedPreferences("phonecam", MODE_PRIVATE).getString("settings", "{}")); } catch (Exception ignored) { }
        engine = new CameraEngine((CameraManager) getSystemService(CAMERA_SERVICE), this, saved);
        streamer = new Streamer(this);
        streamer.start();
        ui.post(this::tick);
        // A 180° turn (landscape ↔ reverse landscape) doesn't change the configuration, so watch the display.
        ((DisplayManager) getSystemService(DISPLAY_SERVICE)).registerDisplayListener(new DisplayManager.DisplayListener() {
            @Override public void onDisplayChanged(int id) { onRotation(); }
            @Override public void onDisplayAdded(int id) { }
            @Override public void onDisplayRemoved(int id) { }
        }, ui);
        onRotation();
    }

    private void onRotation() {
        engine.setDisplayRotation(getDisplay().getRotation() * 90);
        fitPreview();
    }

    /**
     * The preview shows the stream turned clockwise by previewRotation (and mirrored for the front
     * camera). These map a normalized point between the two.
     */
    private float[] viewToStream(float x, float y) {
        if (state.optBoolean("mirror")) x = 1 - x;
        switch (state.optInt("previewRotation")) {
            case 90: return new float[]{y, 1 - x};
            case 180: return new float[]{1 - x, 1 - y};
            case 270: return new float[]{1 - y, x};
            default: return new float[]{x, y};
        }
    }

    private float[] streamToView(float x, float y) {
        float[] v;
        switch (state.optInt("previewRotation")) {
            case 90: v = new float[]{1 - y, x}; break;
            case 180: v = new float[]{1 - x, 1 - y}; break;
            case 270: v = new float[]{y, 1 - x}; break;
            default: v = new float[]{x, y};
        }
        if (state.optBoolean("mirror")) v[0] = 1 - v[0];
        return v;
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        hideSystemBars();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
        else if (texture != null) engine.start(texture);
    }

    @Override protected void onPause() {
        resumed = false;
        engine.stop();
        super.onPause();
    }

    @Override protected void onDestroy() {
        streamer.stop();
        super.onDestroy();
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            if (texture != null) engine.start(texture);
        } else {
            showBanner("PhoneCam needs the camera permission. Allow it in Settings → Apps → PhoneCam.");
        }
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    private void hideSystemBars() {
        WindowInsetsController c = getWindow().getInsetsController();
        if (c == null) return;
        c.hide(WindowInsets.Type.systemBars());
        c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
    }

    // ---- layout ----

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);

        preview = new TextureView(this);
        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                texture = st;
                if (resumed && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) engine.start(st);
                fitPreview();
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) { transformPreview(); }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) { texture = null; engine.stop(); return true; }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) { }
        });
        preview.setOnTouchListener((v, e) -> {
            if (e.getAction() != MotionEvent.ACTION_UP) return true;
            if (closeOverlays()) return true;
            float[] p = viewToStream(e.getX() / v.getWidth(), e.getY() / v.getHeight());
            focusAt(p[0], p[1]);
            return true;
        });
        root.addView(preview, new FrameLayout.LayoutParams(0, 0));

        reticle = new Reticle(this);
        root.addView(reticle, new FrameLayout.LayoutParams(0, 0));

        // Left rail: connection, measured exposure, stream format, dim.
        left = rail(Gravity.START);
        LinearLayout pill = new LinearLayout(this);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(Ui.round(Ui.GLASS, 999));
        pill.setPadding(Ui.dp(10), Ui.dp(6), Ui.dp(12), Ui.dp(6));
        statusDot = new View(this);
        pill.addView(statusDot, new LinearLayout.LayoutParams(Ui.dp(8), Ui.dp(8)));
        status = Ui.text(this, "USB", 12, Ui.FG, true);
        status.setPadding(Ui.dp(7), 0, 0, 0);
        pill.addView(status);
        left.addView(pill);
        info = Ui.text(this, "", 11, Ui.MUTED, false);
        info.setGravity(Gravity.CENTER);
        info.setSingleLine(false);
        info.setPadding(0, Ui.dp(14), 0, 0);
        left.addView(info);
        live1 = Ui.text(this, "", 11, Ui.MUTED, false);
        live1.setGravity(Gravity.CENTER);
        live1.setSingleLine(false);
        live1.setPadding(0, Ui.dp(10), 0, Ui.dp(18));
        left.addView(live1);
        Ui.IconView dimBtn = new Ui.IconView(this, Ui.IconView.MOON);
        dimBtn.setOnClickListener(v -> setDim(true));
        left.addView(dimBtn, new LinearLayout.LayoutParams(Ui.dp(48), Ui.dp(48)));
        root.addView(left, new FrameLayout.LayoutParams(0, -1, Gravity.START));

        // Right rail: the things you reach for most.
        right = rail(Gravity.END);
        flipBtn = railButton(right, Ui.IconView.FLIP, v -> flipCamera());
        torchBtn = railButton(right, Ui.IconView.BOLT, v -> set("torch", !state.optJSONObject("settings").optBoolean("torch")));
        focusBtn = railButton(right, Ui.IconView.FLIP, v -> toggleFocusMode());
        focusBtn.setLabel("AF");
        settingsBtn = railButton(right, Ui.IconView.SLIDERS, v -> toggleSettings());
        root.addView(right, new FrameLayout.LayoutParams(0, -1, Gravity.END));

        // Quick bar at the bottom of the preview + its card.
        quickCard = new FrameLayout(this);
        quickCard.setBackground(Ui.round(Ui.PANEL, 22));
        quickCard.setPadding(Ui.dp(18), Ui.dp(8), Ui.dp(18), Ui.dp(10));
        quickCard.setVisibility(View.GONE);
        quickPanel = new Ui.ControlPanel(this, this::set);
        quickCard.addView(quickPanel);
        root.addView(quickCard, new FrameLayout.LayoutParams(Ui.dp(420), -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
        quickBar = new LinearLayout(this);
        quickBar.setGravity(Gravity.CENTER);
        root.addView(quickBar, new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));

        // Settings sheet.
        settingsSheet = new ScrollView(this);
        settingsSheet.setBackground(Ui.round(Ui.PANEL, 24));
        settingsSheet.setVisibility(View.GONE);
        settingsSheet.setVerticalScrollBarEnabled(false);
        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(Ui.dp(22), Ui.dp(16), Ui.dp(22), Ui.dp(28));
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.text(this, "Camera settings", 18, Ui.FG, true), new LinearLayout.LayoutParams(0, -2, 1));
        Ui.IconView close = new Ui.IconView(this, Ui.IconView.CLOSE);
        close.setOnClickListener(v -> toggleSettings());
        head.addView(close, new LinearLayout.LayoutParams(Ui.dp(38), Ui.dp(38)));
        sheet.addView(head);
        TextView hint = Ui.text(this, "Changes apply instantly, here and on your Mac.", 12, Ui.MUTED, false);
        hint.setSingleLine(false);
        hint.setPadding(0, Ui.dp(2), 0, Ui.dp(6));
        sheet.addView(hint);
        settingsPanel = new Ui.ControlPanel(this, this::set);
        sheet.addView(settingsPanel);
        settingsSheet.addView(sheet);
        root.addView(settingsSheet, new FrameLayout.LayoutParams(Ui.dp(360), -1, Gravity.END));

        banner = Ui.text(this, "", 13, Ui.FG, false);
        banner.setSingleLine(false);
        banner.setGravity(Gravity.CENTER);
        banner.setBackground(Ui.round(0xE6402A1E, 14));
        banner.setPadding(Ui.dp(16), Ui.dp(10), Ui.dp(16), Ui.dp(10));
        banner.setVisibility(View.GONE);
        banner.setOnClickListener(v -> v.setVisibility(View.GONE));
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        blp.topMargin = Ui.dp(16);
        root.addView(banner, blp);

        dim = new View(this);
        dim.setBackgroundColor(0xFF000000);
        dim.setVisibility(View.GONE);
        dim.setOnClickListener(v -> setDim(false));
        root.addView(dim, new FrameLayout.LayoutParams(-1, -1));

        root.addOnLayoutChangeListener((v, l, t, r, btm, ol, ot, or, ob) -> { if (r - l != or - ol || btm - t != ob - ot) fitPreview(); });
        setContentView(root);
        setConnected(false);
    }

    private LinearLayout rail(int side) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER);
        return l;
    }

    private Ui.IconView railButton(LinearLayout rail, int icon, View.OnClickListener click) {
        Ui.IconView b = new Ui.IconView(this, icon);
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(Ui.dp(52), Ui.dp(52));
        lp.topMargin = lp.bottomMargin = Ui.dp(9);
        rail.addView(b, lp);
        return b;
    }

    /**
     * Fits the preview to the stream's aspect ratio, centered. Landscape: controls in side rails.
     * Portrait: the same rails become a top and a bottom bar.
     */
    private void fitPreview() {
        int W = root.getWidth(), H = root.getHeight();
        if (W == 0 || H == 0) return;
        boolean portrait = H > W;
        Size s = CameraEngine.parseSize(state.optString("preview", "1920x1080"));
        float aspect = portrait ? (float) s.getHeight() / s.getWidth() : (float) s.getWidth() / s.getHeight();
        int pw = W, ph = Math.round(W / aspect);
        if (ph > H) { ph = H; pw = Math.round(H * aspect); }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(pw, ph, Gravity.CENTER);
        preview.setLayoutParams(lp);
        reticle.setLayoutParams(new FrameLayout.LayoutParams(pw, ph, Gravity.CENTER));
        int side = Math.max(((portrait ? H - ph : W - pw)) / 2, Ui.dp(76));
        for (LinearLayout rail : new LinearLayout[]{left, right}) {
            boolean first = rail == left;
            rail.setOrientation(portrait ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
            rail.setLayoutParams(portrait
                    ? new FrameLayout.LayoutParams(-1, side, first ? Gravity.TOP : Gravity.BOTTOM)
                    : new FrameLayout.LayoutParams(side, -1, first ? Gravity.START : Gravity.END));
            for (int i = 0; i < rail.getChildCount(); i++) {
                View c = rail.getChildAt(i);
                LinearLayout.LayoutParams clp = (LinearLayout.LayoutParams) c.getLayoutParams();
                int gap = c instanceof Ui.IconView ? Ui.dp(9) : Ui.dp(6);
                clp.setMargins(portrait ? gap : 0, portrait ? 0 : gap, portrait ? gap : 0, portrait ? 0 : gap);
                if (!(c instanceof Ui.IconView)) clp.width = clp.height = LinearLayout.LayoutParams.WRAP_CONTENT;
                c.setLayoutParams(clp);
                if (c instanceof TextView) c.setPadding(0, 0, 0, 0);
            }
        }
        int bottomGap = (H - ph) / 2;
        FrameLayout.LayoutParams qb = (FrameLayout.LayoutParams) quickBar.getLayoutParams();
        qb.bottomMargin = bottomGap + Ui.dp(14);
        quickBar.setLayoutParams(qb);
        FrameLayout.LayoutParams qc = (FrameLayout.LayoutParams) quickCard.getLayoutParams();
        qc.bottomMargin = qb.bottomMargin + Ui.dp(54);
        qc.width = Math.min(Ui.dp(440), pw - Ui.dp(32));
        quickCard.setLayoutParams(qc);
        FrameLayout.LayoutParams ss = portrait
                ? new FrameLayout.LayoutParams(-1, (int) (H * 0.62f), Gravity.BOTTOM)
                : new FrameLayout.LayoutParams(Math.min(Ui.dp(380), (int) (W * 0.48f)), -1, Gravity.END);
        ss.setMargins(Ui.dp(10), Ui.dp(10), portrait ? Ui.dp(10) : side, portrait ? side : Ui.dp(10));
        settingsSheet.setLayoutParams(ss);
        preview.post(this::transformPreview);
    }

    /** Camera buffers arrive rotated for portrait; turn them upright for this landscape screen. */
    private void transformPreview() {
        Size s = CameraEngine.parseSize(state.optString("preview", "1920x1080"));
        int vw = preview.getWidth(), vh = preview.getHeight();
        if (vw == 0 || vh == 0) return;
        int rotation = getDisplay().getRotation();
        Matrix m = new Matrix();
        RectF view = new RectF(0, 0, vw, vh), buf = new RectF(0, 0, s.getHeight(), s.getWidth());
        float cx = view.centerX(), cy = view.centerY();
        if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
            buf.offset(cx - buf.centerX(), cy - buf.centerY());
            m.setRectToRect(view, buf, Matrix.ScaleToFit.FILL);
            float scale = Math.max((float) vh / s.getHeight(), (float) vw / s.getWidth());
            m.postScale(scale, scale, cx, cy);
            m.postRotate(90 * (rotation - 2), cx, cy);
        } else if (rotation == Surface.ROTATION_180) {
            m.postRotate(180, cx, cy);
        }
        preview.setTransform(m);
    }

    // ---- actions ----

    private void set(String key, Object value) {
        JSONObject patch = new JSONObject();
        CameraEngine.put(patch, key, value);
        engine.apply(patch);
    }

    /** nx, ny are stream coordinates (what the Mac sends too). */
    private void focusAt(float nx, float ny) {
        engine.tapFocus(nx, ny);
        float[] v = streamToView(nx, ny);
        reticle.show(v[0], v[1]);
    }

    private void flipCamera() {
        JSONObject cam = Ui.find(state.optJSONArray("controls"), "camera");
        if (cam == null) return;
        JSONArray o = cam.optJSONArray("options");
        String cur = state.optJSONObject("settings").optString("camera");
        // Like the Samsung camera: flip goes to the first lens on the other side (its main lens), not to the
        // next lens in the list, which lands on the fixed-focus ultra-wide. Other lenses are in settings.
        boolean front = false;
        for (int i = 0; i < o.length(); i++)
            if (o.optJSONObject(i).optString("v").equals(cur)) front = o.optJSONObject(i).optString("l").startsWith("Front");
        for (int i = 0; i < o.length(); i++)
            if (o.optJSONObject(i).optString("l").startsWith("Front") != front) { set("camera", o.optJSONObject(i).optString("v")); return; }
    }

    private void toggleFocusMode() {
        JSONObject af = Ui.find(state.optJSONArray("controls"), "af");
        if (af == null) return;
        boolean manual = "0".equals(state.optJSONObject("settings").optString("af"));
        String next = manual ? (hasOption(af, "3") ? "3" : "1") : "0";
        if (hasOption(af, next)) set("af", next);
        if (!manual) openSection(0); // going manual: show the focus slider right away
    }

    private static boolean hasOption(JSONObject c, String v) {
        JSONArray o = c.optJSONArray("options");
        for (int i = 0; o != null && i < o.length(); i++) if (o.optJSONObject(i).optString("v").equals(v)) return true;
        return false;
    }

    private void toggleSettings() {
        boolean show = settingsSheet.getVisibility() != View.VISIBLE;
        openSection(-1);
        settingsSheet.setVisibility(show ? View.VISIBLE : View.GONE);
        settingsBtn.setActive(show);
        quickBar.setVisibility(show ? View.GONE : View.VISIBLE);
        if (show) settingsSheet.setAlpha(0f);
        if (show) settingsSheet.animate().alpha(1f).setDuration(160).start();
    }

    private void openSection(int i) {
        openSection = openSection == i ? -1 : i;
        quickCard.setVisibility(openSection >= 0 ? View.VISIBLE : View.GONE);
        if (openSection >= 0 && settingsSheet.getVisibility() == View.VISIBLE) toggleSettings();
        render();
    }

    private boolean closeOverlays() {
        boolean any = false;
        if (settingsSheet.getVisibility() == View.VISIBLE) { toggleSettings(); any = true; }
        if (openSection >= 0) { openSection(-1); any = true; }
        return any;
    }

    private void setDim(boolean on) {
        dim.setVisibility(on ? View.VISIBLE : View.GONE);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = on ? 0.01f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(lp);
        if (on) showBanner("Screen dimmed — still streaming. Tap anywhere to wake.");
    }

    private void showBanner(String msg) {
        banner.setText(msg);
        banner.setVisibility(View.VISIBLE);
        banner.bringToFront();
        ui.removeCallbacks(hideBanner);
        ui.postDelayed(hideBanner, 4000);
    }

    private final Runnable hideBanner = () -> banner.setVisibility(View.GONE);

    // ---- rendering state ----

    private void render() {
        JSONObject s = state.optJSONObject("settings");
        JSONArray controls = state.optJSONArray("controls");
        if (s == null || controls == null) return;
        settingsPanel.render(controls, s, null, true);
        if (openSection >= 0) quickPanel.render(controls, s, SECTION_KEYS.get(openSection), false);

        JSONObject cam = Ui.find(controls, "camera");
        flipBtn.setVisibility(cam != null && cam.optJSONArray("options").length() > 1 ? View.VISIBLE : View.GONE);
        torchBtn.setVisibility(Ui.find(controls, "torch") != null ? View.VISIBLE : View.GONE);
        torchBtn.setActive(s.optBoolean("torch"));
        JSONObject af = Ui.find(controls, "af");
        boolean manualFocus = "0".equals(s.optString("af"));
        focusBtn.setVisibility(af != null && hasOption(af, "0") && af.optJSONArray("options").length() > 1 ? View.VISIBLE : View.GONE);
        focusBtn.setLabel(manualFocus ? "MF" : "AF");
        focusBtn.setActive(manualFocus);

        // Quick bar chips with their current value.
        quickBar.removeAllViews();
        for (int i = 0; i < SECTIONS.length; i++) {
            String value = summary(i, s, controls);
            if (value == null) continue;
            final int idx = i;
            LinearLayout chip = new LinearLayout(this);
            chip.setOrientation(LinearLayout.VERTICAL);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(Ui.dp(14), Ui.dp(6), Ui.dp(14), Ui.dp(6));
            chip.setBackground(Ui.round(openSection == i ? Ui.ACCENT : Ui.GLASS, 16));
            int fg = openSection == i ? 0xFF1A1714 : Ui.FG;
            TextView t = Ui.text(this, SECTIONS[i].equals("White balance") ? "WB" : SECTIONS[i].toUpperCase(), 9, openSection == i ? fg : Ui.MUTED, true);
            t.setLetterSpacing(0.1f);
            chip.addView(t);
            chip.addView(Ui.text(this, value, 13, fg, true));
            chip.setOnClickListener(v -> openSection(idx));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.leftMargin = lp.rightMargin = Ui.dp(4);
            quickBar.addView(chip, lp);
        }

        Size size = CameraEngine.parseSize(s.optString("size"));
        info.setText((size.getHeight() >= 2160 ? "4K" : size.getHeight() + "p") + "\n" + s.optString("fps") + " fps");
    }

    /** Short value shown on each quick-bar chip, or null if the camera has none of those controls. */
    private String summary(int section, JSONObject s, JSONArray controls) {
        switch (section) {
            case 0: {
                JSONObject af = Ui.find(controls, "af"), f = Ui.find(controls, "focus");
                if (af == null) return null;
                if ("0".equals(s.optString("af")) && f != null) return Ui.format(f, s.optDouble("focus"));
                if (!hasOption(af, "1") && !hasOption(af, "3")) return "Fixed";
                return "1".equals(s.optString("af")) ? "Tap" : "Auto";
            }
            case 1: {
                if ("manual".equals(s.optString("ae"))) return "ISO " + s.optInt("iso");
                JSONObject ev = Ui.find(controls, "ev");
                return ev == null ? null : (s.optBoolean("aeLock") ? "🔒 " : "") + Ui.format(ev, s.optDouble("ev"));
            }
            case 2: {
                JSONObject awb = Ui.find(controls, "awb");
                if (awb == null) return null;
                if ("0".equals(s.optString("awb"))) return Ui.format(Ui.find(controls, "kelvin"), s.optDouble("kelvin"));
                return Ui.optionLabel(awb, s.optString("awb"));
            }
            default: {
                JSONObject z = Ui.find(controls, "zoom");
                return z == null ? null : Ui.format(z, s.optDouble("zoom"));
            }
        }
    }

    private void setConnected(boolean on) {
        statusDot.setBackground(Ui.round(on ? Ui.GOOD : 0x66F3EEE6, 999));
        status.setText(on ? "Mac" : "USB");
    }

    /** Twice a second: connection state and measured exposure. */
    private void tick() {
        setConnected(streamer.isConnected());
        StringBuilder b = new StringBuilder();
        if (live.has("iso")) b.append("ISO ").append(live.optInt("iso"));
        if (live.has("shutter")) b.append("\n").append(Ui.shutter(live.optLong("shutter")));
        live1.setText(b);
        ui.postDelayed(this::tick, 500);
    }

    // ---- engine & streamer callbacks (background threads) ----

    @Override public void onState(JSONObject st) {
        streamer.sendState(st);
        JSONObject settings = st.optJSONObject("settings");
        if (settings != null) getSharedPreferences("phonecam", MODE_PRIVATE).edit().putString("settings", settings.toString()).apply();
        ui.post(() -> {
            boolean resize = !st.optString("preview").equals(state.optString("preview"));
            state = st;
            if (resize) fitPreview();
            render();
        });
    }

    @Override public void onLive(JSONObject l) {
        if (streamer.latencyMs() >= 0) CameraEngine.put(l, "latency", streamer.latencyMs());
        streamer.sendLive(l);
        ui.post(() -> {
            live = l;
            reticle.setLocked(l.optBoolean("afLocked"));
        });
    }

    @Override public void onError(String message) { ui.post(() -> showBanner(message)); }

    @Override public void onClient(boolean connected) {
        engine.setSink(connected ? streamer : null);
        if (connected) streamer.sendState(state);
        ui.post(() -> {
            setConnected(connected);
            showBanner(connected ? "Connected to your Mac" : "Mac disconnected");
        });
    }

    @Override public void onMessage(JSONObject msg) {
        JSONObject patch = msg.optJSONObject("set");
        if (patch != null) engine.apply(patch);
        JSONArray tap = msg.optJSONArray("tap");
        if (tap != null) ui.post(() -> focusAt((float) tap.optDouble(0), (float) tap.optDouble(1)));
        if (msg.optBoolean("key")) engine.requestKeyFrame();
    }

    @Override public void needKeyFrame() { engine.requestKeyFrame(); }

    /** Focus square that appears where you tap; turns amber once focus locks. */
    static final class Reticle extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float x = -1, y;
        private boolean locked;

        Reticle(android.content.Context c) { super(c); }

        void show(float nx, float ny) {
            x = nx; y = ny; locked = false;
            animate().cancel();
            setAlpha(1f);
            invalidate();
            animate().alpha(0f).setStartDelay(1400).setDuration(500).start();
        }

        void setLocked(boolean l) { if (l != locked) { locked = l; invalidate(); } }

        @Override protected void onDraw(Canvas c) {
            if (x < 0) return;
            float cx = x * getWidth(), cy = y * getHeight(), r = Ui.dp(34);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Ui.dp(1.6f));
            p.setColor(locked ? Ui.ACCENT : Ui.FG);
            c.drawCircle(cx, cy, r, p);
            p.setStyle(Paint.Style.FILL);
            c.drawCircle(cx, cy, Ui.dp(2.5f), p);
        }
    }
}
