package com.phonecam;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.HandlerThread;
import android.os.Handler;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;

/** Hardware H.264/HEVC encoder fed directly by the camera through its input surface (zero copy). */
final class Encoder {
    interface Sink {
        void onConfig(byte[] parameterSets, boolean hevc);
        void onFrame(byte[] data, long ptsUs, boolean key);
    }

    final Surface surface;
    private final MediaCodec codec;
    private final HandlerThread thread = new HandlerThread("encoder");

    Encoder(int w, int h, int fps, int mbps, boolean hevc, Sink sink) throws IOException {
        String mime = hevc ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
        MediaFormat f = MediaFormat.createVideoFormat(mime, w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, mbps * 1_000_000);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        // Latency: realtime priority, no B-frames (no reordering delay), one frame in flight.
        f.setInteger(MediaFormat.KEY_PRIORITY, 0);
        f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        f.setInteger(MediaFormat.KEY_LATENCY, 1);
        codec = MediaCodec.createEncoderByType(mime);
        thread.start();
        MediaCodec.Callback cb = new MediaCodec.Callback() {
            @Override public void onInputBufferAvailable(MediaCodec c, int i) { }
            @Override public void onOutputBufferAvailable(MediaCodec c, int i, MediaCodec.BufferInfo info) {
                try {
                    ByteBuffer b = c.getOutputBuffer(i);
                    byte[] d = new byte[info.size];
                    b.position(info.offset);
                    b.get(d);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) sink.onConfig(d, hevc);
                    else if (info.size > 0) sink.onFrame(d, info.presentationTimeUs, (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0);
                    c.releaseOutputBuffer(i, false);
                } catch (IllegalStateException ignored) { } // released while a buffer was in flight
            }
            @Override public void onError(MediaCodec c, MediaCodec.CodecException e) { Log.e(CameraEngine.TAG, "encoder", e); }
            @Override public void onOutputFormatChanged(MediaCodec c, MediaFormat format) { }
        };
        Handler handler = new Handler(thread.getLooper());
        codec.setCallback(cb, handler);
        try {
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (Exception e) {
            // Some encoders reject the latency hints; retry with the plain format.
            codec.reset();
            codec.setCallback(cb, handler);
            f.removeKey(MediaFormat.KEY_LATENCY);
            f.removeKey(MediaFormat.KEY_PRIORITY);
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        }
        surface = codec.createInputSurface();
        codec.start();
    }

    void requestKeyFrame() {
        Bundle b = new Bundle();
        b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
        try { codec.setParameters(b); } catch (IllegalStateException ignored) { }
    }

    void setBitrate(int mbps) {
        Bundle b = new Bundle();
        b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, mbps * 1_000_000);
        try { codec.setParameters(b); } catch (IllegalStateException ignored) { }
    }

    void release() {
        try { codec.stop(); } catch (Exception ignored) { }
        codec.release();
        surface.release();
        thread.quitSafely();
    }
}
