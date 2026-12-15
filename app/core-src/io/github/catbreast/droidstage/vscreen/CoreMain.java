package io.github.catbreast.droidstage.vscreen;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.MessageDigest;

/**
 * DroidStage virtual-screen core. Runs as a privileged app_process (root via su),
 * so the VirtualDisplay it creates can actually host other apps — an app-uid
 * MediaProjection display cannot. Speaks tiny JSON-over-HTTP on 127.0.0.1.
 * If the owning app stops polling (60s without any request) the core destroys
 * the display and exits, so no orphan screens survive.
 */
public class CoreMain {
    static final String BUILD = "droidstage-core-1";
    private static final long HEARTBEAT_TIMEOUT_MS = 600000L;
    private static final long FRAME_MIN_INTERVAL_MS = 80L;
    private static final long JPEG_MAX_AGE_MS = 1000L;

    private static int sPort = 8399;
    private static String sToken = "";
    private static String sDir = "/data/local/droidstage-work";
    private static volatile long sLastReqAt = System.currentTimeMillis();

    private static Context sCtx;
    private static VirtualDisplay sDisp;
    private static ImageReader sReader;
    private static HandlerThread sFrameThread;
    private static int sDisplayId = -1;
    private static int sW, sH;
    private static volatile byte[] sLastJpeg;
    private static volatile String sLastHash;
    private static volatile long sLastFrameAt;
    private static volatile long sLastGrabAt;
    private static volatile long sLastJpegAt;
    private static volatile byte[] sLastJpegSig;

    // Frame signatures (48x48 grayscale) backing until-conditions and meanwhile diffs.
    private static final int SIG_N = 48;
    private static volatile byte[] sLastSig;
    private static final Object sSigLock = new Object();
    private static final java.util.ArrayDeque<SigRec> sSigRing = new java.util.ArrayDeque<SigRec>();
    private static final int SIG_RING_MAX = 4000;
    private static final long SIG_RING_AGE_MS = 600000L;

    private static class SigRec {
        final long at;
        final byte[] sig;
        SigRec(long at, byte[] sig) { this.at = at; this.sig = sig; }
    }

    private static Object sInputManager;
    private static Method sInject;

    public static void main(String[] args) {
        Looper.prepareMainLooper();
        for (int i = 0; i + 1 < args.length; i += 2) {
            if (args[i].equals("--port")) sPort = Integer.parseInt(args[i + 1]);
            else if (args[i].equals("--token")) sToken = args[i + 1];
            else if (args[i].equals("--dir")) sDir = args[i + 1];
        }
        log("core starting build=" + BUILD + " port=" + sPort + " uid=" + android.os.Process.myUid());
        try {
            sCtx = FakeContext.get();
        } catch (Throwable t) {
            log("FakeContext failed: " + t);
            return;
        }
        startWatchdog();
        startServer();
        log("core ready");
        Looper.loop();
    }

    private static void log(String msg) {
        String line = System.currentTimeMillis() + " " + msg + "\n";
        try {
            FileOutputStream f = new FileOutputStream(sDir + "/vscreen-core.log", true);
            f.write(line.getBytes("UTF-8"));
            f.close();
        } catch (Exception ignored) {
        }
        System.err.print(line);
    }

    private static void startWatchdog() {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                while (true) {
                    try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
                    if (System.currentTimeMillis() - sLastReqAt > HEARTBEAT_TIMEOUT_MS) {
                        log("heartbeat timeout, exiting");
                        releaseDisplay();
                        System.exit(0);
                    }
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    // ---------- HTTP ----------

    private static void startServer() {
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    ServerSocket ss = new ServerSocket(sPort, 16, InetAddress.getByName("127.0.0.1"));
                    while (true) {
                        final Socket s = ss.accept();
                        Thread h = new Thread(new Runnable() {
                            @Override public void run() { handle(s); }
                        });
                        h.setDaemon(true);
                        h.start();
                    }
                } catch (Exception e) {
                    log("server failed: " + e);
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private static void handle(Socket s) {
        try {
            s.setSoTimeout(20000);
            InputStream in = s.getInputStream();
            BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            String reqLine = br.readLine();
            if (reqLine == null) { s.close(); return; }
            String[] parts = reqLine.split(" ");
            String path = parts.length > 1 ? parts[1] : "/";
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            String token = "";
            int len = 0;
            String line;
            while ((line = br.readLine()) != null && line.length() > 0) {
                int c = line.indexOf(':');
                if (c > 0) {
                    String k = line.substring(0, c).trim().toLowerCase();
                    String v = line.substring(c + 1).trim();
                    if (k.equals("x-token")) token = v;
                    if (k.equals("content-length")) len = Integer.parseInt(v);
                }
            }
            StringBuilder body = new StringBuilder();
            char[] buf = new char[Math.max(len, 0)];
            int read = 0;
            while (read < len) {
                int n = br.read(buf, read, len - read);
                if (n < 0) break;
                read += n;
            }
            if (len > 0) body.append(buf, 0, read);

            sLastReqAt = System.currentTimeMillis();
            JSONObject out;
            int code = 200;
            if (sToken.length() > 0 && !sToken.equals(token)) {
                out = err("bad_token");
                code = 401;
            } else {
                try {
                    JSONObject args = body.length() > 0 ? new JSONObject(body.toString()) : new JSONObject();
                    out = route(path, args);
                } catch (Exception e) {
                    out = err(String.valueOf(e.getMessage() == null ? e : e.getMessage()));
                    code = 500;
                }
            }
            out.put("build", BUILD);
            byte[] resp = out.toString().getBytes("UTF-8");
            OutputStream os = s.getOutputStream();
            String head = "HTTP/1.0 " + code + " OK\r\nContent-Type: application/json\r\nContent-Length: "
                    + resp.length + "\r\nConnection: close\r\n\r\n";
            os.write(head.getBytes("UTF-8"));
            os.write(resp);
            os.flush();
            s.close();
        } catch (Exception e) {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    private static JSONObject err(String msg) throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", false);
        o.put("error", msg);
        return o;
    }

    private static JSONObject route(String path, JSONObject a) throws Exception {
        if (path.equals("/status")) return status();
        if (path.equals("/create")) return create(a);
        if (path.equals("/close")) { releaseDisplay(); JSONObject o = new JSONObject(); o.put("ok", true); o.put("closed", true); return o; }
        if (path.equals("/launch")) return launch(a);
        if (path.equals("/see")) return see(a);
        if (path.equals("/tap")) return tap(a);
        if (path.equals("/swipe")) return swipe(a);
        if (path.equals("/key")) return key(a);
        if (path.equals("/wait")) return waitCond(a);
        if (path.equals("/meanwhile")) return meanwhile(a);
        return err("unknown_path: " + path);
    }

    // ---------- display ----------

    private static synchronized JSONObject status() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("active", sDisp != null);
        o.put("displayId", sDisplayId);
        if (sDisp != null) {
            o.put("width", sW);
            o.put("height", sH);
            o.put("frameAgeMs", sLastFrameAt == 0 ? -1 : (System.currentTimeMillis() - sLastFrameAt));
            o.put("hasFrame", sLastJpeg != null);
        }
        return o;
    }

    private static int flag(String name, int fallback) {
        try {
            java.lang.reflect.Field f = DisplayManager.class.getField(name);
            return f.getInt(null);
        } catch (Exception e) {
            return fallback;
        }
    }

    private static synchronized JSONObject create(JSONObject a) throws Exception {
        if (sDisp != null) {
            JSONObject o = status();
            o.put("already", true);
            return o;
        }
        boolean landscape = "landscape".equals(a.optString("orientation", "portrait"));
        sW = a.optInt("width", landscape ? 1792 : 1008);
        sH = a.optInt("height", landscape ? 1008 : 1792);
        int dpi = a.optInt("dpi", 320);

        sFrameThread = new HandlerThread("droidstage-core-frame");
        sFrameThread.start();
        Handler handler = new Handler(sFrameThread.getLooper());
        sReader = ImageReader.newInstance(sW, sH, PixelFormat.RGBA_8888, 2);
        sReader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            @Override public void onImageAvailable(ImageReader r) { grabFrame(r); }
        }, handler);

        int flags = flag("VIRTUAL_DISPLAY_FLAG_PUBLIC", 1)
                | flag("VIRTUAL_DISPLAY_FLAG_PRESENTATION", 2)
                | flag("VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY", 8)
                | flag("VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH", 64)
                | flag("VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT", 128)
                | flag("VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL", 256)
                | flag("VIRTUAL_DISPLAY_FLAG_TRUSTED", 1024)
                | flag("VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED", 4096);
        DisplayManager dm = (DisplayManager) sCtx.getSystemService(Context.DISPLAY_SERVICE);
        sDisp = dm.createVirtualDisplay("DroidStageScreen", sW, sH, dpi, sReader.getSurface(), flags, null, handler);
        if (sDisp == null) throw new Exception("createVirtualDisplay_null");
        sDisplayId = sDisp.getDisplay().getDisplayId();

        long deadline = System.currentTimeMillis() + 3000;
        while (sLastJpeg == null && System.currentTimeMillis() < deadline) Thread.sleep(100);

        JSONObject o = status();
        o.put("width", sW);
        o.put("height", sH);
        o.put("dpi", dpi);
        o.put("firstFrame", sLastJpeg != null);
        log("display created id=" + sDisplayId + " " + sW + "x" + sH);
        return o;
    }

    private static synchronized void releaseDisplay() {
        if (sDisp != null) { try { sDisp.release(); } catch (Exception ignored) {} sDisp = null; }
        if (sReader != null) { try { sReader.close(); } catch (Exception ignored) {} sReader = null; }
        if (sFrameThread != null) { sFrameThread.quitSafely(); sFrameThread = null; }
        sDisplayId = -1;
        sLastJpeg = null;
        sLastHash = null;
        sLastFrameAt = 0;
        sLastGrabAt = 0;
        sLastJpegAt = 0;
        sLastJpegSig = null;
        sLastSig = null;
        synchronized (sSigLock) { sSigRing.clear(); }
    }

    private static void grabFrame(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null) return;
            long now = System.currentTimeMillis();
            if (sLastJpeg != null && now - sLastGrabAt < FRAME_MIN_INTERVAL_MS) {
                return;
            }
            sLastGrabAt = now;
            byte[] jpeg = imageToJpeg(img, sW, sH, now);
            if (jpeg != null) {
                sLastJpeg = jpeg;
                sLastHash = sha256(jpeg);
                sLastJpegAt = now;
            }
            sLastFrameAt = now;
        } catch (Exception ignored) {
        } finally {
            if (img != null) img.close();
        }
    }

    private static byte[] imageToJpeg(Image img, int w, int h, long now) {
        Image.Plane[] planes = img.getPlanes();
        ByteBuffer buffer = planes[0].getBuffer();
        int pixelStride = planes[0].getPixelStride();
        int rowStride = planes[0].getRowStride();
        int rowPadding = rowStride - pixelStride * w;
        Bitmap bmp = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888);
        bmp.copyPixelsFromBuffer(buffer);
        if (rowPadding > 0) {
            Bitmap cropped = Bitmap.createBitmap(bmp, 0, 0, w, h);
            bmp.recycle();
            bmp = cropped;
        }
        byte[] sig = computeSig(bmp);
        if (sig != null) pushSig(sig);

        boolean needEncode = (sLastJpeg == null || sLastJpegSig == null
                || now - sLastJpegAt >= JPEG_MAX_AGE_MS);
        if (!needEncode && sig != null) {
            double[] d = diff(sLastJpegSig, sig, null);
            if (d[0] > 0.0 || d[1] > 4.0) needEncode = true;
        }
        if (!needEncode) {
            bmp.recycle();
            return null;
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, 70, bos);
        bmp.recycle();
        sLastJpegSig = sig;
        return bos.toByteArray();
    }

    static String sha256(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    // ---------- frame signatures / pixel conditions ----------

    private static byte[] computeSig(Bitmap bmp) {
        try {
            Bitmap small = Bitmap.createScaledBitmap(bmp, SIG_N, SIG_N, true);
            int[] px = new int[SIG_N * SIG_N];
            small.getPixels(px, 0, SIG_N, 0, 0, SIG_N, SIG_N);
            if (small != bmp) small.recycle();
            byte[] sig = new byte[SIG_N * SIG_N];
            for (int i = 0; i < px.length; i++) {
                int c = px[i];
                sig[i] = (byte) ((299 * ((c >> 16) & 0xff) + 587 * ((c >> 8) & 0xff) + 114 * (c & 0xff)) / 1000);
            }
            return sig;
        } catch (Exception e) {
            return null;
        }
    }

    private static void pushSig(byte[] sig) {
        sLastSig = sig;
        long now = System.currentTimeMillis();
        synchronized (sSigLock) {
            sSigRing.addLast(new SigRec(now, sig));
            while (sSigRing.size() > SIG_RING_MAX) sSigRing.pollFirst();
            while (!sSigRing.isEmpty() && now - sSigRing.peekFirst().at > SIG_RING_AGE_MS) sSigRing.pollFirst();
        }
    }

    private static int clampI(int v, int lo, int hi) { return v < lo ? lo : (v > hi ? hi : v); }

    /** Pixel area [x1,y1,x2,y2] from the body's "area" -> half-open cell range; null = full screen. */
    private static int[] cellRange(JSONObject a) {
        if (a == null || !a.has("area")) return null;
        try {
            org.json.JSONArray ar = a.getJSONArray("area");
            int w = Math.max(1, sW), h = Math.max(1, sH);
            int cx1 = clampI(ar.getInt(0) * SIG_N / w, 0, SIG_N - 1);
            int cy1 = clampI(ar.getInt(1) * SIG_N / h, 0, SIG_N - 1);
            int cx2 = clampI((ar.getInt(2) * SIG_N + w - 1) / w, cx1 + 1, SIG_N);
            int cy2 = clampI((ar.getInt(3) * SIG_N + h - 1) / h, cy1 + 1, SIG_N);
            return new int[]{cx1, cy1, cx2, cy2};
        } catch (Exception e) {
            return null;
        }
    }

    /** {ratio of cells with |delta|>24, maxDelta} of a vs b over the cell range (null = full). */
    private static double[] diff(byte[] a, byte[] b, int[] cells) {
        if (a == null || b == null || a.length != b.length) return new double[]{0, 0};
        int x1 = cells == null ? 0 : cells[0], y1 = cells == null ? 0 : cells[1];
        int x2 = cells == null ? SIG_N : cells[2], y2 = cells == null ? SIG_N : cells[3];
        int changed = 0, total = 0, max = 0;
        for (int y = y1; y < y2; y++) {
            for (int x = x1; x < x2; x++) {
                int d = Math.abs((a[y * SIG_N + x] & 0xff) - (b[y * SIG_N + x] & 0xff));
                if (d > max) max = d;
                if (d > 24) changed++;
                total++;
            }
        }
        return new double[]{total == 0 ? 0 : (double) changed / total, max};
    }

    /** Full-frame diff with the bounding box of changed cells: {ratio, maxDelta, minCx, minCy, maxCx, maxCy}. */
    private static double[] diffBox(byte[] a, byte[] b) {
        if (a == null || b == null || a.length != b.length) return new double[]{0, 0, 0, 0, 0, 0};
        int changed = 0, max = 0, argMax = 0;
        int minX = SIG_N, minY = SIG_N, maxX = -1, maxY = -1;
        for (int i = 0; i < a.length; i++) {
            int d = Math.abs((a[i] & 0xff) - (b[i] & 0xff));
            if (d > max) { max = d; argMax = i; }
            if (d > 24) {
                changed++;
                int x = i % SIG_N, y = i / SIG_N;
                if (x < minX) minX = x;
                if (x > maxX) maxX = x;
                if (y < minY) minY = y;
                if (y > maxY) maxY = y;
            }
        }
        if (maxX < 0) { minX = maxX = argMax % SIG_N; minY = maxY = argMax / SIG_N; }
        return new double[]{(double) changed / a.length, max, minX, minY, maxX, maxY};
    }

    /**
     * Pixel-level condition wait on the frame stream.
     * change: ref->now ratio >= 0.01 or maxDelta >= 96.
     * still: ref->now stays ratio <= 0.004 and maxDelta <= 48 for a continuous 500ms.
     * stable: frame-to-frame ratio stays <= 0.004 for a continuous 500ms (no frames = calm).
     */
    private static JSONObject waitUntil(String kind, int[] cells, long timeoutMs, byte[] ref) throws Exception {
        long t0 = System.currentTimeMillis();
        long deadline = t0 + Math.max(100, Math.min(15000, timeoutMs));
        boolean met = false;
        long calmSince = -1;
        long lastMoveAt = t0;
        byte[] prevSig = ref;
        long prevFrameAt = sLastFrameAt;
        while (true) {
            long now = System.currentTimeMillis();
            byte[] cur = sLastSig;
            if (ref == null && cur != null) {
                // 动作紧跟建屏、首帧未到时 ref 为空：以第一帧为参考点重新起算
                ref = cur;
                prevSig = cur;
                prevFrameAt = sLastFrameAt;
                lastMoveAt = now;
                calmSince = -1;
            }
            if (cur != null && ref != null) {
                if ("change".equals(kind)) {
                    double[] d = diff(ref, cur, cells);
                    if (d[0] >= 0.01 || d[1] >= 96) met = true;
                } else if ("still".equals(kind)) {
                    double[] d = diff(ref, cur, cells);
                    if (d[0] <= 0.004 && d[1] <= 48) {
                        if (calmSince < 0) calmSince = now;
                        if (now - calmSince >= 500) met = true;
                    } else {
                        calmSince = -1;
                    }
                } else { // stable
                    long fa = sLastFrameAt;
                    if (fa != prevFrameAt && prevSig != null) {
                        double[] d = diff(prevSig, cur, cells);
                        if (d[0] > 0.004) lastMoveAt = now;
                        prevSig = cur;
                        prevFrameAt = fa;
                    }
                    if (now - lastMoveAt >= 500) met = true;
                }
            }
            if (met || now >= deadline) break;
            Thread.sleep(50);
        }
        double[] fin = diff(ref, sLastSig, cells);
        JSONObject o = new JSONObject();
        o.put("kind", kind);
        o.put("met", met);
        o.put("elapsedMs", System.currentTimeMillis() - t0);
        o.put("diffRatio", Math.round(fin[0] * 10000.0) / 10000.0);
        o.put("maxDelta", (int) fin[1]);
        return o;
    }

    private static JSONObject untilSpec(JSONObject a) {
        if (a == null || !a.has("until")) return null;
        return a.optJSONObject("until");
    }

    private static JSONObject runUntil(JSONObject u, byte[] ref) throws Exception {
        return waitUntil(u.optString("kind", "stable"), cellRange(u), u.optLong("timeoutMs", 5000), ref);
    }

    private static JSONObject waitCond(JSONObject a) throws Exception {
        needDisplay();
        JSONObject o = waitUntil(a.optString("kind", "stable"), cellRange(a),
                a.optLong("timeoutMs", 5000), sLastSig);
        o.put("ok", true);
        return o;
    }

    /** 【这段时间】: change segments in the signature ring since sinceMs (default 60s ago). */
    private static JSONObject meanwhile(JSONObject a) throws Exception {
        needDisplay();
        long since = a.optLong("sinceMs", System.currentTimeMillis() - 60000);
        java.util.ArrayList<SigRec> win = new java.util.ArrayList<SigRec>();
        synchronized (sSigLock) {
            for (SigRec r : sSigRing) if (r.at >= since) win.add(r);
        }
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("frames", win.size());
        java.util.ArrayList<long[]> rawSegs = new java.util.ArrayList<long[]>();
        java.util.ArrayList<Double> peaks = new java.util.ArrayList<Double>();
        long segStart = 0, segEnd = 0;
        int bMinX = 0, bMinY = 0, bMaxX = 0, bMaxY = 0;
        double segPeak = 0;
        boolean inSeg = false;
        for (int i = 1; i < win.size(); i++) {
            SigRec prev = win.get(i - 1), cur = win.get(i);
            double[] d = diffBox(prev.sig, cur.sig);
            boolean point = d[0] >= 0.01 || d[1] >= 96;
            if (!point) continue;
            if (inSeg && cur.at - segEnd <= 600) {
                segEnd = cur.at;
                segPeak = Math.max(segPeak, d[0]);
                bMinX = Math.min(bMinX, (int) d[2]);
                bMinY = Math.min(bMinY, (int) d[3]);
                bMaxX = Math.max(bMaxX, (int) d[4]);
                bMaxY = Math.max(bMaxY, (int) d[5]);
            } else {
                if (inSeg) { rawSegs.add(new long[]{segStart, segEnd, bMinX, bMinY, bMaxX, bMaxY}); peaks.add(segPeak); }
                inSeg = true;
                segStart = prev.at;
                segEnd = cur.at;
                segPeak = d[0];
                bMinX = (int) d[2]; bMinY = (int) d[3]; bMaxX = (int) d[4]; bMaxY = (int) d[5];
            }
        }
        if (inSeg) { rawSegs.add(new long[]{segStart, segEnd, bMinX, bMinY, bMaxX, bMaxY}); peaks.add(segPeak); }
        org.json.JSONArray segs = new org.json.JSONArray();
        int w = Math.max(1, sW), h = Math.max(1, sH);
        for (int i = 0; i < rawSegs.size() && i < 12; i++) {
            long[] s = rawSegs.get(i);
            JSONObject sg = new JSONObject();
            sg.put("startAt", s[0]);
            sg.put("endAt", s[1]);
            sg.put("durMs", s[1] - s[0]);
            org.json.JSONArray bb = new org.json.JSONArray();
            bb.put((int) (s[2] * w / SIG_N));
            bb.put((int) (s[3] * h / SIG_N));
            bb.put((int) ((s[4] + 1) * w / SIG_N));
            bb.put((int) ((s[5] + 1) * h / SIG_N));
            sg.put("bbox", bb);
            sg.put("peakRatio", Math.round(peaks.get(i) * 10000.0) / 10000.0);
            segs.put(sg);
        }
        o.put("segments", segs);
        if (rawSegs.size() > 12) o.put("truncated", true);
        JSONObject fl = new JSONObject();
        if (win.size() >= 2) {
            double[] d = diff(win.get(0).sig, win.get(win.size() - 1).sig, null);
            fl.put("changed", d[0] >= 0.01 || d[1] >= 96);
            fl.put("ratio", Math.round(d[0] * 10000.0) / 10000.0);
        } else {
            fl.put("changed", false);
            fl.put("ratio", 0);
        }
        o.put("firstLast", fl);
        return o;
    }

    // ---------- actions ----------

    private static void needDisplay() throws Exception {
        if (sDisp == null || sDisplayId < 0) throw new Exception("vscreen_not_created");
    }

    private static JSONObject see(JSONObject a) throws Exception {
        needDisplay();
        long deadline = System.currentTimeMillis() + 2500;
        while (sLastJpeg == null && System.currentTimeMillis() < deadline) Thread.sleep(100);
        JSONObject o = new JSONObject();
        if (sLastJpeg == null) {
            o.put("ok", false);
            o.put("errorCode", "no_frame");
            return o;
        }
        String prev = a.optString("lastHash", "");
        boolean changed = prev.length() == 0 || !prev.equals(sLastHash);
        o.put("ok", true);
        o.put("displayId", sDisplayId);
        o.put("frameAgeMs", System.currentTimeMillis() - sLastFrameAt);
        o.put("hash", sLastHash);
        o.put("screenChanged", changed);
        // 0.10.4：画面未变时不回传整张图，泵侧只拿 hash 对比；
        // 首帧（prev 为空）或变化时照常回传。
        if (changed) o.put("jpeg_base64", Base64.encodeToString(sLastJpeg, Base64.NO_WRAP));
        return o;
    }

    // 0.10.4：合并 stderr 到 stdout（原先先读完 stdout 再读 stderr，
    // stderr 超 64KB 管道缓冲即与子进程永久死锁），并加 15 秒超时。
    private static String exec(String cmd) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("sh", "-c", cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        InputStream is = p.getInputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        is.close();
        if (!p.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new Exception("core_exec_timeout");
        }
        return bos.toString("UTF-8");
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, String> sLaunchCompCache =
            new java.util.concurrent.ConcurrentHashMap<String, String>();

    private static String resolveLaunchComponent(String pkg) throws Exception {
        String cached = sLaunchCompCache.get(pkg);
        if (cached != null) return cached;
        try {
            android.content.Intent intent = sCtx.getPackageManager().getLaunchIntentForPackage(pkg);
            if (intent != null && intent.getComponent() != null) {
                String comp = intent.getComponent().flattenToShortString();
                sLaunchCompCache.put(pkg, comp);
                return comp;
            }
        } catch (Throwable ignored) {
        }
        String res = exec("cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER '" + pkg + "'");
        String comp = null;
        for (String ln : res.split("\n")) {
            ln = ln.trim();
            if (ln.contains("/")) comp = ln;
        }
        if (comp == null) throw new Exception("launcher_activity_not_found: " + pkg);
        sLaunchCompCache.put(pkg, comp);
        return comp;
    }

    private static JSONObject launch(JSONObject a) throws Exception {
        needDisplay();
        String pkg = a.getString("package");
        if (!pkg.matches("[A-Za-z0-9_.]+")) throw new Exception("bad_package_name");
        String comp = resolveLaunchComponent(pkg);
        String before = sLastHash;
        byte[] refSig = sLastSig;
        String outTxt = exec("am start --display " + sDisplayId + " -n '" + comp + "'");
        JSONObject u = untilSpec(a);
        JSONObject untilRes;
        if (u != null) {
            untilRes = runUntil(u, refSig);
        } else {
            // 默认等画面真正变化即提前返回（上限 1200ms），代替固定死等 900ms
            untilRes = waitUntil("change", null, 1200, refSig);
        }
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("component", comp);
        o.put("displayId", sDisplayId);
        o.put("stdout", outTxt.trim());
        o.put("screenChanged", before == null ? (sLastHash != null) : !before.equals(sLastHash));
        if (untilRes != null) o.put("until", untilRes);
        return o;
    }

    private static void inject(InputEvent ev) throws Exception {
        if (sInputManager == null) {
            Method getService = Class.forName("android.os.ServiceManager").getMethod("getService", String.class);
            Object binder = getService.invoke(null, "input");
            Class<?> stub = Class.forName("android.hardware.input.IInputManager$Stub");
            sInputManager = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
            sInject = sInputManager.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
        }
        try {
            InputEvent.class.getMethod("setDisplayId", int.class).invoke(ev, sDisplayId);
        } catch (Exception ignored) {
        }
        sInject.invoke(sInputManager, ev, 0);
    }

    private static JSONObject tap(JSONObject a) throws Exception {
        needDisplay();
        byte[] refSig = sLastSig;
        JSONObject u = untilSpec(a);
        float x = (float) a.getDouble("x");
        float y = (float) a.getDouble("y");
        long down = SystemClock.uptimeMillis();
        MotionEvent d = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x, y, 0);
        inject(d);
        d.recycle();
        MotionEvent u2 = MotionEvent.obtain(down, down + 60, MotionEvent.ACTION_UP, x, y, 0);
        inject(u2);
        u2.recycle();
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("x", x);
        o.put("y", y);
        o.put("displayId", sDisplayId);
        if (u != null) o.put("until", runUntil(u, refSig));
        return o;
    }

    private static JSONObject swipe(JSONObject a) throws Exception {
        needDisplay();
        byte[] refSig = sLastSig;
        JSONObject u = untilSpec(a);
        float x1 = (float) a.getDouble("x1"), y1 = (float) a.getDouble("y1");
        float x2 = (float) a.getDouble("x2"), y2 = (float) a.getDouble("y2");
        long ms = a.optLong("ms", 300);
        long down = SystemClock.uptimeMillis();
        MotionEvent d = MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x1, y1, 0);
        inject(d);
        d.recycle();
        int steps = Math.max(2, Math.min(40, (int) (ms / 16)));
        long stepMs = Math.max(8L, ms / steps);
        for (int i = 1; i < steps; i++) {
            Thread.sleep(stepMs);
            float f = (float) i / steps;
            long now = SystemClock.uptimeMillis();
            MotionEvent m = MotionEvent.obtain(down, now, MotionEvent.ACTION_MOVE,
                    x1 + (x2 - x1) * f, y1 + (y2 - y1) * f, 0);
            inject(m);
            m.recycle();
        }
        Thread.sleep(stepMs);
        long upAt = SystemClock.uptimeMillis();
        MotionEvent u2 = MotionEvent.obtain(down, upAt, MotionEvent.ACTION_UP, x2, y2, 0);
        inject(u2);
        u2.recycle();
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("displayId", sDisplayId);
        if (u != null) o.put("until", runUntil(u, refSig));
        return o;
    }

    private static JSONObject key(JSONObject a) throws Exception {
        needDisplay();
        byte[] refSig = sLastSig;
        JSONObject u = untilSpec(a);
        int code;
        if (a.has("code")) {
            code = a.getInt("code");
        } else {
            String name = a.optString("name", "").toUpperCase();
            if (name.equals("BACK")) code = 4;
            else if (name.equals("HOME")) code = 3;
            else if (name.equals("ENTER")) code = 66;
            else if (name.equals("DEL")) code = 67;
            else if (name.equals("TAB")) code = 61;
            else if (name.equals("ESCAPE")) code = 111;
            else if (name.equals("APP_SWITCH")) code = 187;
            else throw new Exception("unknown_key_name");
        }
        long down = SystemClock.uptimeMillis();
        KeyEvent kd = new KeyEvent(down, down, KeyEvent.ACTION_DOWN, code, 0);
        inject(kd);
        KeyEvent ku = new KeyEvent(down, down + 50, KeyEvent.ACTION_UP, code, 0);
        inject(ku);
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("code", code);
        if (u != null) o.put("until", runUntil(u, refSig));
        return o;
    }
}
