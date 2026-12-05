package com.phonecam;

import android.util.Log;

import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.BufferedOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Localhost TCP server; the Mac reaches it through `adb forward tcp:27183 tcp:27183`, i.e. over
 * the USB cable. One client at a time. Packets both ways: [type:1][length:4 BE][payload].
 *   phone → Mac: 'C' codec config (byte 0: 1 = HEVC, then Annex-B parameter sets)
 *                'F' frame (pts µs:8, key:1, Annex-B data)   'S' state JSON   'L' live JSON
 *   Mac → phone: 'J' JSON {"set": {...}, "tap": [x, y], "key": true}
 */
final class Streamer implements Encoder.Sink {
    static final int PORT = 27183;
    /** Frames waiting to be written. Past this the link is behind, so we skip to the next key frame. */
    private static final int MAX_QUEUED_FRAMES = 4;

    interface Listener {
        void onClient(boolean connected);
        void onMessage(JSONObject msg);
        void needKeyFrame();
    }

    private final Listener listener;
    private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
    private final AtomicInteger queuedFrames = new AtomicInteger();
    private volatile boolean connected, waitingForKey;
    private volatile ServerSocket server;
    private volatile Socket client;
    private volatile long sentBytes;
    private volatile double latencyMs = -1;

    Streamer(Listener listener) { this.listener = listener; }

    void start() {
        Thread t = new Thread(this::acceptLoop, "server");
        t.setDaemon(true);
        t.start();
    }

    void stop() {
        try { if (server != null) server.close(); } catch (IOException ignored) { }
        closeClient();
    }

    boolean isConnected() { return connected; }

    long sentBytes() { return sentBytes; }

    /** Average time from the sensor capturing a frame to it leaving on the USB socket, -1 if unknown. */
    double latencyMs() { return latencyMs; }

    /** Camera timestamps use either the boot-time or the monotonic clock; take whichever makes sense. */
    private void measure(byte[] p) {
        long pts = 0;
        for (int i = 0; i < 8; i++) pts = (pts << 8) | (p[5 + i] & 0xFF);
        long a = android.os.SystemClock.elapsedRealtimeNanos() / 1000 - pts, b = System.nanoTime() / 1000 - pts;
        long us = a >= 0 && a < 2_000_000 ? a : b >= 0 && b < 2_000_000 ? b : -1;
        if (us < 0) return;
        latencyMs = latencyMs < 0 ? us / 1000.0 : latencyMs * 0.9 + us / 10000.0;
    }

    // ---- outgoing ----

    void sendState(JSONObject state) { if (connected) enqueue('S', state.toString().getBytes(StandardCharsets.UTF_8)); }

    void sendLive(JSONObject live) { if (connected) enqueue('L', live.toString().getBytes(StandardCharsets.UTF_8)); }

    @Override public void onConfig(byte[] ps, boolean hevc) {
        if (!connected) return;
        byte[] p = new byte[ps.length + 1];
        p[0] = (byte) (hevc ? 1 : 0);
        System.arraycopy(ps, 0, p, 1, ps.length);
        enqueue('C', p);
    }

    @Override public void onFrame(byte[] data, long ptsUs, boolean key) {
        if (!connected) return;
        if (waitingForKey && !key) return;
        if (queuedFrames.get() >= MAX_QUEUED_FRAMES) {
            // Dropping one frame breaks every frame that references it, so drop until the next key frame.
            waitingForKey = true;
            listener.needKeyFrame();
            return;
        }
        waitingForKey = false;
        byte[] p = new byte[data.length + 9];
        for (int i = 0; i < 8; i++) p[i] = (byte) (ptsUs >>> (56 - 8 * i));
        p[8] = (byte) (key ? 1 : 0);
        System.arraycopy(data, 0, p, 9, data.length);
        queuedFrames.incrementAndGet();
        enqueue('F', p);
    }

    private void enqueue(char type, byte[] payload) {
        byte[] p = new byte[payload.length + 5];
        p[0] = (byte) type;
        int n = payload.length;
        p[1] = (byte) (n >>> 24); p[2] = (byte) (n >>> 16); p[3] = (byte) (n >>> 8); p[4] = (byte) n;
        System.arraycopy(payload, 0, p, 5, n);
        queue.offer(p);
    }

    // ---- connection ----

    private void acceptLoop() {
        while (true) {
            try {
                if (server == null || server.isClosed()) {
                    server = new ServerSocket(PORT, 1, InetAddress.getByName("127.0.0.1"));
                    server.setReuseAddress(true);
                }
                Socket s = server.accept();
                s.setTcpNoDelay(true);
                serve(s);
            } catch (IOException e) {
                if (server != null && server.isClosed()) return; // stopped
                Log.w(CameraEngine.TAG, "server", e);
                try { Thread.sleep(500); } catch (InterruptedException ie) { return; }
            }
        }
    }

    /** Runs one client: a writer thread drains the queue, this thread reads commands. */
    private void serve(Socket s) throws IOException {
        client = s;
        queue.clear();
        queuedFrames.set(0);
        waitingForKey = false;
        connected = true;
        Thread writer = new Thread(() -> {
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 1 << 16))) {
                while (connected) {
                    byte[] p = queue.take();
                    out.write(p);
                    if (queue.isEmpty()) out.flush();
                    if (p[0] == 'F') { queuedFrames.decrementAndGet(); measure(p); }
                    sentBytes += p.length;
                }
            } catch (IOException | InterruptedException ignored) {
            } finally {
                closeClient();
            }
        }, "writer");
        writer.start();
        listener.onClient(true);
        try (DataInputStream in = new DataInputStream(s.getInputStream())) {
            while (true) {
                int type = in.readUnsignedByte();
                int len = in.readInt();
                if (len < 0 || len > 1 << 20) throw new IOException("bad packet");
                byte[] b = new byte[len];
                in.readFully(b);
                if (type == 'J') {
                    try { listener.onMessage(new JSONObject(new String(b, StandardCharsets.UTF_8))); }
                    catch (Exception e) { Log.w(CameraEngine.TAG, "bad message", e); }
                }
            }
        } catch (IOException ignored) {
        } finally {
            closeClient();
            writer.interrupt();
            listener.onClient(false);
        }
    }

    private void closeClient() {
        connected = false;
        Socket c = client;
        client = null;
        if (c != null) try { c.close(); } catch (IOException ignored) { }
    }
}
