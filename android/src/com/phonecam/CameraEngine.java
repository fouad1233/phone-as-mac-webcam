package com.phonecam;

import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.ColorSpaceTransform;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.RggbChannelVector;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.util.SizeF;
import android.view.Surface;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.TreeSet;

/**
 * Owns the camera. The phone is the single source of truth: both the phone UI and the Mac
 * send partial settings to {@link #apply}, and every change is published as one state object
 * ({settings, controls}) that both UIs render from. Controls are described by the phone
 * (type, range, options) so each UI shows exactly what this particular camera supports.
 * All camera work happens on one handler thread.
 */
final class CameraEngine {
    static final String TAG = "PhoneCam";

    interface Listener {
        void onState(JSONObject state);   // settings + controls + preview size
        void onLive(JSONObject live);     // measured iso / shutter / focus, ~2 Hz
        void onError(String message);
    }

    private final CameraManager mgr;
    private final Listener listener;
    private final Handler h;
    private final JSONObject settings = new JSONObject();
    private JSONArray controls = new JSONArray();

    private String camId;
    private CameraCharacteristics ch;
    private CameraDevice device;
    private CameraCaptureSession session;
    private SurfaceTexture tex;
    private Surface previewSurface;
    private Size previewSize = new Size(1920, 1080);
    private Encoder encoder;
    private Encoder.Sink sink;           // non-null while a Mac is connected
    private float[] focusPoint;          // normalized tap point, null = whole frame
    private ColorSpaceTransform lastCcm; // from auto white balance, reused for Kelvin mode
    private long lastLive;
    private int generation;              // invalidates callbacks from a camera we already closed
    private int displayDegrees;          // how far the phone's screen is turned (0/90/180/270)

    CameraEngine(CameraManager mgr, Listener listener, JSONObject saved) {
        this.mgr = mgr;
        this.listener = listener;
        for (Iterator<String> it = saved.keys(); it.hasNext(); ) { String k = it.next(); put(settings, k, saved.opt(k)); }
        unlock();
        HandlerThread t = new HandlerThread("camera");
        t.start();
        h = new Handler(t.getLooper());
    }

    // ---- public API (any thread) ----

    void start(SurfaceTexture texture) { h.post(() -> { tex = texture; open(); }); }

    void stop() { h.post(() -> { closeCamera(); tex = null; }); }

    void setSink(Encoder.Sink s) { h.post(() -> { sink = s; if (device != null) configure(); }); }

    /** The encoder always gets the sensor's native landscape frames; the Mac turns them upright. */
    void setDisplayRotation(int degrees) { h.post(() -> { if (displayDegrees != degrees) { displayDegrees = degrees; publish(); } }); }

    /** Clockwise turn that makes the sensor image upright for the way the phone is held. */
    private int autoRotation() {
        if (ch == null) return 0;
        int sensor = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
        boolean front = ch.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT;
        return front ? (sensor + displayDegrees) % 360 : (sensor - displayDegrees + 360) % 360;
    }

    void requestKeyFrame() { h.post(() -> { if (encoder != null) encoder.requestKeyFrame(); }); }

    void apply(JSONObject patch) { h.post(() -> applyNow(patch)); }

    void tapFocus(float nx, float ny) {
        h.post(() -> {
            focusPoint = new float[]{nx, ny};
            // Continuous AF ignores triggers once settled, and (on the A21s at least) its regions too, so a tap
            // would never focus there. Like the Samsung camera, a tap focuses on the spot and holds: switch to
            // single AF, shown on both UIs; choosing Continuous again resumes it.
            if (settings.optInt("af", -1) == CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO && ch != null
                    && contains(ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES), CameraMetadata.CONTROL_AF_MODE_AUTO)) {
                put(settings, "af", String.valueOf(CameraMetadata.CONTROL_AF_MODE_AUTO));
                publish();
            }
            if (session != null) repeat(true);
        });
    }

    // ---- settings ----

    private void applyNow(JSONObject patch) {
        boolean reopen = false, reconfigure = false;
        String oldAe = settings.optString("ae"), oldAwb = settings.optString("awb");
        for (Iterator<String> it = patch.keys(); it.hasNext(); ) {
            String k = it.next();
            Object v = patch.opt(k);
            if (v == null || v.equals(settings.opt(k))) continue;
            put(settings, k, v);
            if (k.equals("camera")) reopen = true;
            else if (k.equals("size") || k.equals("fps") || k.equals("codec")) reconfigure = true;
            else if (k.equals("bitrate") && encoder != null) encoder.setBitrate(settings.optInt("bitrate"));
        }
        // Switching to manual starts from what auto was doing, so the picture doesn't jump.
        if (!oldAe.equals("manual") && "manual".equals(settings.optString("ae")) && !patch.has("iso")) seedManualExposure();
        if (!oldAwb.equals("0") && "0".equals(settings.optString("awb")) && !patch.has("kelvin")) put(settings, "kelvin", 5000);
        if (ch == null) return; // camera not opened yet: open() picks these settings up
        // A fixed-focus lens forces focus to "0"; without this, switching back would leave AF off (manual).
        if (reopen) { focusPoint = null; unlock(); if (!patch.has("af")) settings.remove("af"); closeCamera(); open(); return; }
        refreshControls();
        if (reconfigure && device != null) configure();
        else if (session != null) repeat(false);
        publish();
    }

    /** AE/AWB locks hold what the camera saw when locked; on a fresh start or another lens they would freeze
     *  its start-up guess (e.g. an orange white balance), so they don't carry over. */
    private void unlock() { put(settings, "aeLock", false); put(settings, "awbLock", false); }

    private TotalCaptureResult lastResult;

    private void seedManualExposure() {
        if (lastResult == null) return;
        Integer iso = lastResult.get(CaptureResult.SENSOR_SENSITIVITY);
        Long exp = lastResult.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        if (iso != null) put(settings, "iso", iso);
        if (exp != null) put(settings, "shutter", exp);
    }

    private void publish() {
        JSONObject s = new JSONObject();
        put(s, "settings", settings);
        put(s, "controls", controls);
        put(s, "preview", previewSize.getWidth() + "x" + previewSize.getHeight());
        // What the phone screen shows (preview) vs. what goes to the Mac (+ the user's own turn).
        put(s, "previewRotation", autoRotation());
        put(s, "rotation", ((settings.optBoolean("autoRotate", true) ? autoRotation() : 0) + settings.optInt("turn", 0)) % 360);
        put(s, "mirror", ch != null && ch.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT);
        try {
            listener.onState(new JSONObject(s.toString())); // snapshot: listeners read it on other threads
        } catch (JSONException ignored) { }
    }

    // ---- camera lifecycle ----

    private void open() {
        if (tex == null) return;
        try {
            String[] ids = mgr.getCameraIdList();
            if (ids.length == 0) { listener.onError("No camera found"); return; }
            String want = settings.optString("camera", ids[0]);
            camId = Arrays.asList(ids).contains(want) ? want : ids[0];
            put(settings, "camera", camId);
            ch = mgr.getCameraCharacteristics(camId);
            refreshControls();
            final int gen = ++generation;
            mgr.openCamera(camId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    if (gen != generation) { d.close(); return; }
                    device = d;
                    configure();
                }
                @Override public void onDisconnected(CameraDevice d) {
                    d.close();
                    if (d == device) { device = null; session = null; }
                }
                @Override public void onError(CameraDevice d, int error) {
                    d.close();
                    if (d == device) { device = null; session = null; }
                    listener.onError(error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE
                            ? "Camera is busy in another app" : "Camera error " + error);
                }
            }, h);
        } catch (CameraAccessException | SecurityException e) {
            listener.onError("Can't open camera: " + e.getMessage());
        }
    }

    private void closeCamera() {
        generation++;
        if (session != null) { session.close(); session = null; }
        if (device != null) { device.close(); device = null; }
        releaseEncoder();
    }

    private void releaseEncoder() {
        if (encoder != null) { encoder.release(); encoder = null; }
    }

    /** (Re)creates the capture session: phone preview, plus the encoder while a Mac is connected. */
    private void configure() {
        if (device == null || tex == null) return;
        if (session != null) { session.close(); session = null; }
        releaseEncoder();
        Size size = parseSize(settings.optString("size"));
        previewSize = choosePreviewSize(size);
        tex.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
        if (previewSurface != null) previewSurface.release();
        previewSurface = new Surface(tex);
        List<Surface> outs = new ArrayList<>();
        outs.add(previewSurface);
        if (sink != null) {
            try {
                encoder = new Encoder(size.getWidth(), size.getHeight(), settings.optInt("fps", 30),
                        settings.optInt("bitrate", 16), "hevc".equals(settings.optString("codec")), sink);
                outs.add(encoder.surface);
            } catch (Exception e) {
                Log.e(TAG, "encoder", e);
                listener.onError("Video encoder failed at " + settings.optString("size") + ": " + e.getMessage());
            }
        }
        final int gen = generation;
        try {
            device.createCaptureSession(outs, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    if (gen != generation || device == null) { s.close(); return; }
                    session = s;
                    repeat(true); // in tap-to-focus mode, focus once on start (center, or the last tap)
                }
                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    listener.onError("This camera can't stream " + settings.optString("size") + " @ " + settings.optString("fps") + " fps");
                }
            }, h);
        } catch (CameraAccessException | IllegalArgumentException | IllegalStateException e) {
            listener.onError("Camera setup failed: " + e.getMessage());
        }
        publish();
    }

    /** Builds the capture request from settings and makes it the repeating request. */
    private void repeat(boolean tapped) {
        if (session == null || device == null) return;
        try {
            CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            b.addTarget(previewSurface);
            if (encoder != null) b.addTarget(encoder.surface);
            fill(b);
            boolean scan = tapped && settings.optInt("af", -1) == CameraMetadata.CONTROL_AF_MODE_AUTO;
            session.setRepeatingRequest(b.build(), resultCallback, h);
            if (scan) {
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);
                session.capture(b.build(), null, h);
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START);
                session.capture(b.build(), null, h);
            }
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w(TAG, "repeat", e);
        }
    }

    private void fill(CaptureRequest.Builder b) {
        JSONObject s = settings;
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange(s.optInt("fps", 30)));

        // Focus
        int af = s.optInt("af", CameraMetadata.CONTROL_AF_MODE_OFF);
        b.set(CaptureRequest.CONTROL_AF_MODE, af);
        if (af == CameraMetadata.CONTROL_AF_MODE_OFF && minFocus() > 0)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, (float) s.optDouble("focus", 0) * minFocus());

        // Exposure
        boolean manual = "manual".equals(s.optString("ae"));
        b.set(CaptureRequest.CONTROL_AE_MODE, manual ? CameraMetadata.CONTROL_AE_MODE_OFF : CameraMetadata.CONTROL_AE_MODE_ON);
        if (manual) {
            long frame = 1_000_000_000L / Math.max(1, s.optInt("fps", 30));
            b.set(CaptureRequest.SENSOR_SENSITIVITY, s.optInt("iso", 100));
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, Math.min(s.optLong("shutter", frame / 2), frame));
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, frame);
        } else {
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, s.optInt("ev", 0));
            b.set(CaptureRequest.CONTROL_AE_LOCK, s.optBoolean("aeLock", false));
        }
        if (s.has("antibanding")) b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, s.optInt("antibanding"));
        b.set(CaptureRequest.FLASH_MODE, s.optBoolean("torch") ? CameraMetadata.FLASH_MODE_TORCH : CameraMetadata.FLASH_MODE_OFF);

        // Tap point → AF/AE regions (coordinates are relative to the zoomed field of view)
        if (focusPoint != null) {
            MeteringRectangle[] r = {region(focusPoint[0], focusPoint[1])};
            if (maxRegions(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, r);
            if (maxRegions(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, r);
        }

        // White balance. "0" = manual Kelvin: keep the camera's own color matrix, set only the gains.
        int awb = s.optInt("awb", CameraMetadata.CONTROL_AWB_MODE_AUTO);
        b.set(CaptureRequest.CONTROL_AWB_MODE, awb);
        if (awb == CameraMetadata.CONTROL_AWB_MODE_OFF) {
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX);
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, kelvinGains(s.optInt("kelvin", 5000)));
            if (lastCcm != null) b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, lastCcm);
        } else {
            b.set(CaptureRequest.CONTROL_AWB_LOCK, s.optBoolean("awbLock", false));
        }
        if (s.has("effect")) b.set(CaptureRequest.CONTROL_EFFECT_MODE, s.optInt("effect"));

        // Image
        Range<Float> zr = ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        float zoom = (float) s.optDouble("zoom", 1);
        if (zr != null) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
        else b.set(CaptureRequest.SCALER_CROP_REGION, crop(zoom));
        if (s.has("ois")) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, s.optBoolean("ois") ? 1 : 0);
        if (s.has("eis")) b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, s.optBoolean("eis") ? 1 : 0);
        if (s.has("nr")) b.set(CaptureRequest.NOISE_REDUCTION_MODE, s.optInt("nr"));
        if (s.has("edge")) b.set(CaptureRequest.EDGE_MODE, s.optInt("edge"));
    }

    private final CameraCaptureSession.CaptureCallback resultCallback = new CameraCaptureSession.CaptureCallback() {
        @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult res) {
            lastResult = res;
            if (res.get(CaptureResult.CONTROL_AWB_MODE) != null && res.get(CaptureResult.CONTROL_AWB_MODE) != CameraMetadata.CONTROL_AWB_MODE_OFF) {
                ColorSpaceTransform ccm = res.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);
                if (ccm != null) lastCcm = ccm;
            }
            long now = SystemClock.uptimeMillis();
            if (now - lastLive < 500) return;
            lastLive = now;
            JSONObject l = new JSONObject();
            Integer iso = res.get(CaptureResult.SENSOR_SENSITIVITY);
            Long exp = res.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            Float fd = res.get(CaptureResult.LENS_FOCUS_DISTANCE);
            Integer afState = res.get(CaptureResult.CONTROL_AF_STATE);
            if (iso != null) put(l, "iso", iso);
            if (exp != null) put(l, "shutter", exp);
            if (fd != null && minFocus() > 0) put(l, "focus", Math.min(1.0, fd / minFocus()));
            if (afState != null) put(l, "afLocked", afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                    || afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED);
            listener.onLive(l);
        }
    };

    // ---- controls: what this camera can do, described for both UIs ----

    private void buildControls() {
        JSONArray c = new JSONArray();
        int[] caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        boolean manualSensor = contains(caps, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR);
        boolean manualPost = contains(caps, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING);

        // Camera
        try {
            JSONArray cams = new JSONArray();
            for (String id : mgr.getCameraIdList()) cams.put(opt(id, cameraLabel(id)));
            c.put(choice("camera", "Lens", "Camera", camIdDefault(), cams));
        } catch (CameraAccessException ignored) { }

        // Stream
        JSONArray sizes = new JSONArray();
        String bestSize = null;
        for (Size z : streamSizes()) {
            String v = z.getWidth() + "x" + z.getHeight();
            sizes.put(opt(v, sizeLabel(z)));
            if (bestSize == null || v.equals("1920x1080")) bestSize = v;
        }
        c.put(choice("size", "Resolution", "Stream", bestSize, sizes));
        JSONArray fps = new JSONArray();
        for (int f : fpsOptions(parseSize(settings.optString("size", bestSize)))) fps.put(opt(String.valueOf(f), f + " fps"));
        c.put(choice("fps", "Frame rate", "Stream", fps.length() > 0 && hasOpt(fps, "30") ? "30" : firstOpt(fps), fps));
        JSONArray codecs = new JSONArray();
        codecs.put(opt("h264", "H.264"));
        if (hasEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC)) codecs.put(opt("hevc", "HEVC"));
        c.put(choice("codec", "Codec", "Stream", "h264", codecs));
        c.put(slider("bitrate", "Bitrate", "Stream", 2, 80, 1, 16, "mbps", false));
        c.put(toggle("autoRotate", "Follow phone orientation", "Stream", true));
        c.put(choice("turn", "Rotate picture", "Stream", "0", new JSONArray()
                .put(opt("0", "0°")).put(opt("90", "90°")).put(opt("180", "180°")).put(opt("270", "270°"))));

        // Focus
        int[] afModes = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        JSONArray af = new JSONArray();
        if (contains(afModes, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) af.put(opt("3", "Continuous"));
        if (contains(afModes, CameraMetadata.CONTROL_AF_MODE_AUTO)) af.put(opt("1", "Tap to focus"));
        if (minFocus() > 0) af.put(opt("0", "Manual"));
        if (af.length() == 0) af.put(opt("0", "Fixed"));
        c.put(choice("af", "Focus", "Focus", firstOpt(af), af));
        if (minFocus() > 0) {
            JSONObject f = slider("focus", "Distance", "Focus", 0, 1, 0.001, 0.2, "focus", false);
            put(f, "minFocus", minFocus());
            c.put(when(f, "af", "0"));
        }

        // Exposure
        Range<Integer> isoR = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        Range<Long> expR = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        boolean canManualAe = manualSensor && isoR != null && expR != null
                && contains(ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES), CameraMetadata.CONTROL_AE_MODE_OFF);
        if (canManualAe) {
            JSONArray ae = new JSONArray().put(opt("auto", "Auto")).put(opt("manual", "Manual"));
            c.put(choice("ae", "Exposure", "Exposure", "auto", ae));
            long frame = 1_000_000_000L / Math.max(1, settings.optInt("fps", 30));
            c.put(when(slider("iso", "ISO", "Exposure", isoR.getLower(), isoR.getUpper(), 1, 100, "iso", true), "ae", "manual"));
            c.put(when(slider("shutter", "Shutter", "Exposure", expR.getLower(), Math.min(expR.getUpper(), frame), 1, frame / 2, "shutter", true), "ae", "manual"));
        }
        Range<Integer> evR = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        Rational evStep = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        if (evR != null && evR.getUpper() > evR.getLower()) {
            JSONObject ev = slider("ev", "Brightness", "Exposure", evR.getLower(), evR.getUpper(), 1, 0, "ev", false);
            put(ev, "evStep", evStep == null ? 1.0 / 3 : evStep.doubleValue());
            c.put(canManualAe ? when(ev, "ae", "auto") : ev);
        }
        if (Boolean.TRUE.equals(ch.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE)))
            c.put(canManualAe ? when(toggle("aeLock", "Lock exposure", "Exposure", false), "ae", "auto") : toggle("aeLock", "Lock exposure", "Exposure", false));
        int[] ab = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES);
        if (ab != null && ab.length > 1)
            c.put(choice("antibanding", "Anti-flicker", "Exposure", contains(ab, 3) ? "3" : String.valueOf(ab[0]),
                    enumOpts(ab, new String[]{"Off", "50 Hz", "60 Hz", "Auto"})));

        // Color
        int[] awbModes = ch.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES);
        JSONArray awb = enumOpts(awbModes, new String[]{null, "Auto", "Tungsten", "Fluorescent", "Warm fluorescent", "Daylight", "Cloudy", "Twilight", "Shade"});
        if (manualPost) awb.put(opt("0", "Kelvin"));
        c.put(choice("awb", "White balance", "Color", "1", awb));
        if (manualPost) c.put(when(slider("kelvin", "Temperature", "Color", 2000, 10000, 50, 5000, "kelvin", false), "awb", "0"));
        if (Boolean.TRUE.equals(ch.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE)))
            c.put(when(toggle("awbLock", "Lock white balance", "Color", false), "awb", "1"));
        int[] fx = ch.get(CameraCharacteristics.CONTROL_AVAILABLE_EFFECTS);
        if (fx != null && fx.length > 1)
            c.put(choice("effect", "Effect", "Color", "0", enumOpts(fx, new String[]{"None", "Mono", "Negative", "Solarize", "Sepia", "Posterize", "Whiteboard", "Blackboard", "Aqua"})));

        // Image
        Range<Float> zr = ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        float zMin = zr != null ? zr.getLower() : 1f;
        float zMax = zr != null ? zr.getUpper() : ch.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
        if (zMax > zMin) c.put(slider("zoom", "Zoom", "Image", zMin, Math.min(zMax, 10), 0.01, 1, "zoom", true));
        if (Boolean.TRUE.equals(ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)))
            c.put(toggle("torch", "Torch", "Image", false));
        if (contains(ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION), 1))
            c.put(toggle("ois", "Optical stabilization", "Image", true));
        if (contains(ch.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES), 1))
            c.put(toggle("eis", "Digital stabilization (adds delay)", "Image", false));
        int[] nr = ch.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES);
        if (nr != null && nr.length > 1)
            c.put(choice("nr", "Noise reduction", "Image", contains(nr, 1) ? "1" : String.valueOf(nr[0]),
                    enumOpts(nr, new String[]{"Off", "Fast", "High quality", "Minimal", null})));
        int[] edge = ch.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES);
        if (edge != null && edge.length > 1)
            c.put(choice("edge", "Sharpening", "Image", contains(edge, 1) ? "1" : String.valueOf(edge[0]),
                    enumOpts(edge, new String[]{"Off", "Fast", "High quality", null})));
        controls = c;
    }

    /** Controls depend on settings (fps options depend on size), so settle in two passes. */
    private void refreshControls() {
        buildControls(); sanitize();
        buildControls(); sanitize();
    }

    /** Fills missing/invalid settings with each control's default and clamps sliders. */
    private void sanitize() {
        for (int i = 0; i < controls.length(); i++) {
            JSONObject c = controls.optJSONObject(i);
            String k = c.optString("key");
            switch (c.optString("type")) {
                case "choice": {
                    String v = settings.has(k) ? String.valueOf(settings.opt(k)) : null;
                    if (v == null || !hasOpt(c.optJSONArray("options"), v)) put(settings, k, c.opt("def"));
                    else put(settings, k, v);
                    break;
                }
                case "slider": {
                    double v = settings.optDouble(k, c.optDouble("def"));
                    put(settings, k, Math.max(c.optDouble("min"), Math.min(c.optDouble("max"), v)));
                    break;
                }
                case "toggle":
                    put(settings, k, settings.optBoolean(k, c.optBoolean("def")));
                    break;
            }
        }
        // Drop settings this camera has no control for (e.g. torch on the front camera).
        List<String> drop = new ArrayList<>();
        for (Iterator<String> it = settings.keys(); it.hasNext(); ) {
            String k = it.next();
            if (find(k) == null) drop.add(k);
        }
        for (String k : drop) settings.remove(k);
        // "ae" only exists on full-manual cameras; elsewhere it's implicitly auto.
    }

    // ---- helpers ----

    private float minFocus() {
        Float f = ch == null ? null : ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        return f == null ? 0 : f;
    }

    private int maxRegions(CameraCharacteristics.Key<Integer> key) {
        Integer n = ch.get(key);
        return n == null ? 0 : n;
    }

    private String camIdDefault() { return camId != null ? camId : "0"; }

    private String cameraLabel(String id) {
        try {
            CameraCharacteristics c = mgr.getCameraCharacteristics(id);
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            String side = facing == null ? "Lens" : facing == CameraMetadata.LENS_FACING_FRONT ? "Front"
                    : facing == CameraMetadata.LENS_FACING_BACK ? "Back" : "External";
            float[] fl = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            SizeF sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            if (fl == null || fl.length == 0 || sensor == null) return side + " " + id;
            double eq = fl[0] * 43.27 / Math.hypot(sensor.getWidth(), sensor.getHeight());
            Float minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            return side + " · " + Math.round(eq) + " mm" + (minFocus == null || minFocus == 0 ? " · fixed focus" : "");
        } catch (Exception e) {
            return "Camera " + id;
        }
    }

    private List<Size> streamSizes() {
        StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        MediaCodecInfo.VideoCapabilities vc = videoCaps(MediaFormat.MIMETYPE_VIDEO_AVC);
        TreeSet<Size> out = new TreeSet<>((a, b) -> b.getWidth() * b.getHeight() - a.getWidth() * a.getHeight());
        for (Size z : map.getOutputSizes(MediaCodec.class)) {
            int w = z.getWidth(), hh = z.getHeight();
            boolean wide = w * 9 == hh * 16, four3 = w * 3 == hh * 4;
            if (w < 640 || w > 3840 || !(wide || four3)) continue;
            if (vc != null && !vc.isSizeSupported(w, hh)) continue;
            out.add(z);
        }
        if (out.isEmpty()) out.add(new Size(1280, 720));
        return new ArrayList<>(out);
    }

    private List<Integer> fpsOptions(Size size) {
        StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        long minDur = 0;
        try { minDur = map.getOutputMinFrameDuration(MediaCodec.class, size); } catch (Exception ignored) { }
        double maxFps = minDur > 0 ? 1e9 / minDur : 30;
        TreeSet<Integer> out = new TreeSet<>();
        for (Range<Integer> r : ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES))
            if (r.getUpper() <= maxFps + 0.5 && r.getUpper() >= 10) out.add(r.getUpper());
        if (out.isEmpty()) out.add(30);
        return new ArrayList<>(out);
    }

    /** Prefers a fixed range (steady frame rate), otherwise the widest one ending at fps. */
    private Range<Integer> fpsRange(int fps) {
        Range<Integer> best = null;
        for (Range<Integer> r : ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)) {
            if (r.getUpper() != fps) continue;
            if (best == null || r.getLower() > best.getLower()) best = r;
        }
        return best != null ? best : new Range<>(fps, fps);
    }

    /** Phone preview: same aspect as the stream, but never above 1080p (saves the phone's GPU). */
    private Size choosePreviewSize(Size stream) {
        if (stream.getWidth() <= 1920) return stream;
        StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size best = null;
        for (Size z : map.getOutputSizes(SurfaceTexture.class)) {
            if ((long) z.getWidth() * stream.getHeight() != (long) z.getHeight() * stream.getWidth() || z.getWidth() > 1920) continue;
            if (best == null || z.getWidth() > best.getWidth()) best = z;
        }
        return best != null ? best : stream;
    }

    private MeteringRectangle region(float nx, float ny) {
        Rect a = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        Size s = parseSize(settings.optString("size"));
        // The stream is a centered crop of the sensor; map the tap into sensor coordinates.
        double streamAspect = (double) s.getWidth() / s.getHeight(), arrayAspect = (double) a.width() / a.height();
        double vw = a.width(), vh = a.height();
        if (streamAspect > arrayAspect) vh = a.width() / streamAspect; else vw = a.height() * streamAspect;
        double x = a.width() / 2.0 + (nx - 0.5) * vw, y = a.height() / 2.0 + (ny - 0.5) * vh;
        int half = (int) (Math.min(a.width(), a.height()) * 0.08);
        int l = (int) Math.max(0, x - half), t = (int) Math.max(0, y - half);
        int r = (int) Math.min(a.width() - 1, x + half), bt = (int) Math.min(a.height() - 1, y + half);
        return new MeteringRectangle(l, t, r - l, bt - t, MeteringRectangle.METERING_WEIGHT_MAX - 1);
    }

    private Rect crop(float zoom) {
        Rect a = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        int w = (int) (a.width() / zoom), hh = (int) (a.height() / zoom);
        return new Rect((a.width() - w) / 2, (a.height() - hh) / 2, (a.width() + w) / 2, (a.height() + hh) / 2);
    }

    /**
     * Blackbody color → per-channel gains (Tanner Helland's fit), normalized to green.
     * ponytail: ignores the sensor's own calibration, so Kelvin values are approximate; good
     * enough to dial by eye. Upgrade path: interpolate SENSOR_CALIBRATION/COLOR_TRANSFORM pairs.
     */
    static RggbChannelVector kelvinGains(int kelvin) {
        double t = kelvin / 100.0, r, g, b;
        if (t <= 66) { r = 255; g = 99.4708025861 * Math.log(t) - 161.1195681661; }
        else { r = 329.698727446 * Math.pow(t - 60, -0.1332047592); g = 288.1221695283 * Math.pow(t - 60, -0.0755148492); }
        if (t >= 66) b = 255; else if (t <= 19) b = 0; else b = 138.5177312231 * Math.log(t - 10) - 305.0447927307;
        r = clamp(r); g = clamp(g); b = clamp(b);
        float gr = (float) (g / r), gb = (float) (g / b);
        return new RggbChannelVector(gr, 1f, 1f, gb);
    }

    private static double clamp(double v) { return Math.max(1, Math.min(255, v)); }

    private static MediaCodecInfo.VideoCapabilities videoCaps(String mime) {
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!info.isEncoder()) continue;
            for (String t : info.getSupportedTypes())
                if (t.equalsIgnoreCase(mime)) return info.getCapabilitiesForType(t).getVideoCapabilities();
        }
        return null;
    }

    private static boolean hasEncoder(String mime) { return videoCaps(mime) != null; }

    static Size parseSize(String s) {
        try {
            String[] p = s.split("x");
            return new Size(Integer.parseInt(p[0]), Integer.parseInt(p[1]));
        } catch (Exception e) {
            return new Size(1920, 1080);
        }
    }

    private static String sizeLabel(Size z) {
        int w = z.getWidth(), hh = z.getHeight();
        String name = w == 3840 ? "4K" : hh == 1440 && w == 2560 ? "1440p" : w == 1920 && hh == 1080 ? "1080p"
                : w == 1280 && hh == 720 ? "720p" : null;
        String dims = w + "×" + hh + (w * 3 == hh * 4 ? " · 4:3" : "");
        return name != null ? name + "  " + dims : dims;
    }

    private JSONObject find(String key) {
        for (int i = 0; i < controls.length(); i++)
            if (key.equals(controls.optJSONObject(i).optString("key"))) return controls.optJSONObject(i);
        return null;
    }

    private static JSONObject base(String key, String label, String group, String type) {
        JSONObject o = new JSONObject();
        put(o, "key", key); put(o, "label", label); put(o, "group", group); put(o, "type", type);
        return o;
    }

    private static JSONObject choice(String key, String label, String group, String def, JSONArray options) {
        JSONObject o = base(key, label, group, "choice");
        put(o, "options", options); put(o, "def", def);
        return o;
    }

    private static JSONObject slider(String key, String label, String group, double min, double max, double step, double def, String format, boolean log) {
        JSONObject o = base(key, label, group, "slider");
        put(o, "min", min); put(o, "max", max); put(o, "step", step); put(o, "def", def);
        put(o, "format", format); put(o, "log", log);
        return o;
    }

    private static JSONObject toggle(String key, String label, String group, boolean def) {
        JSONObject o = base(key, label, group, "toggle");
        put(o, "def", def);
        return o;
    }

    /** Control is only shown while settings[key] == value. */
    private static JSONObject when(JSONObject c, String key, String value) {
        put(c, "if", obj(key, value));
        return c;
    }

    private static JSONObject obj(String k, Object v) { JSONObject o = new JSONObject(); put(o, k, v); return o; }

    private static JSONObject opt(String v, String label) {
        JSONObject o = new JSONObject();
        put(o, "v", v); put(o, "l", label);
        return o;
    }

    private static JSONArray enumOpts(int[] values, String[] labels) {
        JSONArray a = new JSONArray();
        if (values == null) return a;
        for (int v : values) if (v >= 0 && v < labels.length && labels[v] != null) a.put(opt(String.valueOf(v), labels[v]));
        return a;
    }

    private static boolean hasOpt(JSONArray opts, String v) {
        if (opts == null) return false;
        for (int i = 0; i < opts.length(); i++) if (v.equals(opts.optJSONObject(i).optString("v"))) return true;
        return false;
    }

    private static String firstOpt(JSONArray opts) {
        return opts.length() > 0 ? opts.optJSONObject(0).optString("v") : "";
    }

    private static boolean contains(int[] a, int v) {
        if (a == null) return false;
        for (int x : a) if (x == v) return true;
        return false;
    }

    static void put(JSONObject o, String k, Object v) {
        try { o.put(k, v); } catch (JSONException ignored) { }
    }
}
