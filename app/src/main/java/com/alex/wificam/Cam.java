package com.alex.wificam;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Camera2 capture: JPEG frames for the live view and, on request, an MP4 recording (no sound).
 * The camera is opened only while someone is watching or recording, and closed after a few idle seconds.
 */
final class Cam {

    private static final int MAX_W = 1280;
    private static final int MAX_H = 720;
    private static final int QUALITY = 60;
    private static final long IDLE_MS = 8000;

    private final Context ctx;
    private final HandlerThread thread;
    private final Handler h;

    private CameraDevice dev;
    private CameraCharacteristics chars;
    private CameraCaptureSession session;
    private ImageReader reader;
    private Size size;
    private boolean opening;
    private long lastFrameAt;
    private byte[] nv21;
    private final ByteArrayOutputStream bos = new ByteArrayOutputStream(150000);

    private MediaRecorder recorder;
    private Surface recSurface;
    private volatile boolean recorderStarted;
    private volatile File recFile;

    volatile boolean front;
    /** Target frames per second for the live view (5..30). */
    volatile int fps = 15;
    /** Brightness (exposure compensation) in EV, -2..+2. */
    volatile float ev = 0f;
    volatile boolean night;
    /** Rotation set on the web page — written into recordings so they play upright. */
    volatile int rotation;
    volatile String error;
    /** True while the user wants a recording. */
    volatile boolean recordWanted;
    volatile long recStartedAt;
    private volatile long lastDemand;

    private final Object lock = new Object();
    private byte[] jpeg;
    private long seq;
    private volatile int framesSinceOpen;

    Cam(Context c) {
        ctx = c.getApplicationContext();
        thread = new HandlerThread("cam");
        thread.start();
        h = new Handler(thread.getLooper());
        h.postDelayed(idleCheck, 2000);
    }

    private final Runnable idleCheck = new Runnable() {
        @Override
        public void run() {
            if (dev != null && !recordWanted && System.currentTimeMillis() - lastDemand > IDLE_MS) {
                close();
            }
            h.postDelayed(this, 2000);
        }
    };

    // ---------------------------------------------------------------- public API (any thread)

    boolean isOn() {
        return dev != null;
    }

    boolean isRecording() {
        return recordWanted && recorderStarted;
    }

    int framesSinceOpen() {
        return framesSinceOpen;
    }

    long currentSeq() {
        synchronized (lock) {
            return seq;
        }
    }

    File dir() {
        File d = ctx.getExternalFilesDir("recordings");
        if (d == null) {
            d = new File(ctx.getFilesDir(), "recordings");
        }
        if (!d.exists()) {
            d.mkdirs();
        }
        return d;
    }

    /** The file being written right now, or null. */
    File currentFile() {
        return isRecording() ? recFile : null;
    }

    void demand() {
        lastDemand = System.currentTimeMillis();
        post(new Runnable() {
            @Override
            public void run() {
                if (dev == null && !opening) {
                    open();
                }
            }
        });
    }

    void switchCamera() {
        front = !front;
        post(new Runnable() {
            @Override
            public void run() {
                boolean wasOn = dev != null || opening || recordWanted;
                close();
                if (wasOn && !opening) {
                    open();
                }
            }
        });
    }

    void setRecording(final boolean on) {
        post(new Runnable() {
            @Override
            public void run() {
                if (on == recordWanted) {
                    return;
                }
                recordWanted = on;
                lastDemand = System.currentTimeMillis();
                if (dev == null) {
                    if (on && !opening) {
                        open();
                    }
                    return;
                }
                // Rebuild the session with (or without) the recorder surface.
                closeSession();
                if (!on) {
                    stopRecorder();
                }
                startSession(dev);
            }
        });
    }

    /** Re-applies brightness / night settings to the running camera. */
    void applySettings() {
        post(new Runnable() {
            @Override
            public void run() {
                repeat();
            }
        });
    }

    boolean evSupported() {
        CameraCharacteristics c = chars;
        if (c == null) {
            return true;
        }
        Range<Integer> r = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        return r != null && (r.getLower() != 0 || r.getUpper() != 0);
    }

    byte[] next(long[] last, long timeoutMs) {
        synchronized (lock) {
            long end = System.currentTimeMillis() + timeoutMs;
            while (seq == last[0]) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) {
                    return null;
                }
                try {
                    lock.wait(left);
                } catch (InterruptedException e) {
                    return null;
                }
            }
            last[0] = seq;
            return jpeg;
        }
    }

    void release() {
        post(new Runnable() {
            @Override
            public void run() {
                h.removeCallbacks(idleCheck);
                recordWanted = false;
                close();
                thread.quitSafely();
            }
        });
    }

    private void post(Runnable r) {
        try {
            h.post(r);
        } catch (Exception ignored) {
        }
    }

    // ---------------------------------------------------------------- camera thread only

    private void open() {
        try {
            CameraManager m = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            String id = pick(m, front);
            if (id == null) {
                error = "No camera found";
                return;
            }
            chars = m.getCameraCharacteristics(id);
            size = pickSize(chars);
            reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(onImage, h);
            opening = true;
            m.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice d) {
                    opening = false;
                    if (reader == null
                            || (!recordWanted && System.currentTimeMillis() - lastDemand > IDLE_MS)) {
                        d.close();
                        closeReader();
                        return;
                    }
                    dev = d;
                    framesSinceOpen = 0;
                    startSession(d);
                }

                @Override
                public void onDisconnected(CameraDevice d) {
                    opening = false;
                    d.close();
                    if (dev == d) {
                        dev = null;
                    }
                    error = "Camera taken by another app";
                    close();
                }

                @Override
                public void onError(CameraDevice d, int code) {
                    opening = false;
                    d.close();
                    if (dev == d) {
                        dev = null;
                    }
                    error = "Camera error " + code;
                    close();
                }
            }, h);
        } catch (SecurityException e) {
            opening = false;
            error = "No camera permission";
            closeReader();
        } catch (Exception e) {
            opening = false;
            error = String.valueOf(e.getMessage());
            closeReader();
        }
    }

    @SuppressWarnings("deprecation")
    private void startSession(final CameraDevice d) {
        if (reader == null) {
            return;
        }
        List<Surface> targets = new ArrayList<>();
        targets.add(reader.getSurface());
        if (recordWanted && recorder == null) {
            prepareRecorder();
        }
        if (recSurface != null) {
            targets.add(recSurface);
        }
        try {
            d.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    if (dev != d || reader == null) {
                        s.close();
                        return;
                    }
                    session = s;
                    if (repeat()) {
                        if (recorder != null && !recorderStarted) {
                            try {
                                recorder.start();
                                recorderStarted = true;
                                recStartedAt = System.currentTimeMillis();
                            } catch (Exception e) {
                                error = "Recording failed: " + e.getMessage();
                                recordWanted = false;
                                stopRecorder();
                            }
                        }
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    error = "Camera setup failed";
                    if (recordWanted) {
                        recordWanted = false;
                        stopRecorder();
                    }
                    close();
                }
            }, h);
        } catch (Exception e) {
            error = String.valueOf(e.getMessage());
            close();
        }
    }

    /** (Re)starts the repeating request with the current settings. */
    private boolean repeat() {
        CameraCaptureSession s = session;
        CameraDevice d = dev;
        if (s == null || d == null || reader == null) {
            return false;
        }
        try {
            CaptureRequest.Builder b = d.createCaptureRequest(
                    recSurface != null ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
            b.addTarget(reader.getSurface());
            if (recSurface != null) {
                b.addTarget(recSurface);
            }
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);

            Range<Integer> evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
            Rational step = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
            if (evRange != null && step != null && step.floatValue() > 0) {
                int idx = Math.round(ev / step.floatValue());
                idx = Math.max(evRange.getLower(), Math.min(evRange.getUpper(), idx));
                b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, idx);
            }

            Range<Integer> fpsRange = pickFpsRange(night);
            if (fpsRange != null) {
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange);
            }
            if (night) {
                int[] scenes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES);
                if (scenes != null) {
                    for (int sc : scenes) {
                        if (sc == CaptureRequest.CONTROL_SCENE_MODE_NIGHT) {
                            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_USE_SCENE_MODE);
                            b.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_NIGHT);
                            break;
                        }
                    }
                }
            }
            s.setRepeatingRequest(b.build(), null, h);
            error = null;
            return true;
        } catch (Exception e) {
            error = String.valueOf(e.getMessage());
            return false;
        }
    }

    /** Night: allow the slowest frame rate (longer exposure). Day: up to 30 fps. */
    private Range<Integer> pickFpsRange(boolean nightMode) {
        Range<Integer>[] ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null || ranges.length == 0) {
            return null;
        }
        Range<Integer> best = null;
        for (Range<Integer> r : ranges) {
            if (r.getUpper() > 30) {
                continue;
            }
            if (best == null) {
                best = r;
                continue;
            }
            if (nightMode) {
                // lowest minimum, then highest maximum
                if (r.getLower() < best.getLower()
                        || (r.getLower().equals(best.getLower()) && r.getUpper() > best.getUpper())) {
                    best = r;
                }
            } else {
                // highest maximum, then widest (lowest minimum) so it can still adapt in dim light
                if (r.getUpper() > best.getUpper()
                        || (r.getUpper().equals(best.getUpper()) && r.getLower() < best.getLower())) {
                    best = r;
                }
            }
        }
        return best;
    }

    @SuppressWarnings("deprecation")
    private void prepareRecorder() {
        try {
            String name = "rec_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4";
            recFile = new File(dir(), name);
            MediaRecorder r = new MediaRecorder();
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            r.setOutputFile(recFile.getAbsolutePath());
            r.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            r.setVideoSize(size.getWidth(), size.getHeight());
            r.setVideoFrameRate(30);
            r.setVideoEncodingBitRate(3000000);
            r.setOrientationHint(rotation);
            r.prepare();
            recorder = r;
            recSurface = r.getSurface();
            recorderStarted = false;
        } catch (Exception e) {
            error = "Recording failed: " + e.getMessage();
            recordWanted = false;
            stopRecorder();
        }
    }

    private void stopRecorder() {
        MediaRecorder r = recorder;
        boolean started = recorderStarted;
        recorder = null;
        recSurface = null;
        recorderStarted = false;
        if (r != null) {
            boolean ok = false;
            if (started) {
                try {
                    r.stop();
                    ok = true;
                } catch (Exception ignored) {
                }
            }
            try {
                r.release();
            } catch (Exception ignored) {
            }
            if (!ok && recFile != null) {
                recFile.delete();
            }
        }
        recFile = null;
    }

    private void closeSession() {
        if (session != null) {
            try {
                session.stopRepeating();
            } catch (Exception ignored) {
            }
            try {
                session.close();
            } catch (Exception ignored) {
            }
            session = null;
        }
    }

    private void close() {
        closeSession();
        if (recorder != null) {
            // Camera is going away (switch / error): finish this file; a new one starts when reopened.
            stopRecorder();
        }
        if (dev != null) {
            try {
                dev.close();
            } catch (Exception ignored) {
            }
            dev = null;
        }
        closeReader();
    }

    private void closeReader() {
        if (reader != null) {
            try {
                reader.close();
            } catch (Exception ignored) {
            }
            reader = null;
        }
    }

    private final ImageReader.OnImageAvailableListener onImage = new ImageReader.OnImageAvailableListener() {
        @Override
        public void onImageAvailable(ImageReader r) {
            Image img = null;
            try {
                img = r.acquireLatestImage();
                if (img == null) {
                    return;
                }
                long now = SystemClock.elapsedRealtime();
                if (now - lastFrameAt < 1000 / Math.max(1, fps) - 5) {
                    return;
                }
                // Nobody is watching (only recording): skip JPEG work.
                if (System.currentTimeMillis() - lastDemand > 3000) {
                    return;
                }
                lastFrameAt = now;
                int w = img.getWidth();
                int hh = img.getHeight();
                toNv21(img, w, hh);
                bos.reset();
                new YuvImage(nv21, ImageFormat.NV21, w, hh, null)
                        .compressToJpeg(new Rect(0, 0, w, hh), QUALITY, bos);
                byte[] j = bos.toByteArray();
                framesSinceOpen++;
                synchronized (lock) {
                    jpeg = j;
                    seq++;
                    lock.notifyAll();
                }
            } catch (Exception ignored) {
            } finally {
                if (img != null) {
                    img.close();
                }
            }
        }
    };

    private void toNv21(Image img, int w, int hh) {
        int need = w * hh * 3 / 2;
        if (nv21 == null || nv21.length != need) {
            nv21 = new byte[need];
        }
        Image.Plane[] p = img.getPlanes();
        ByteBuffer y = p[0].getBuffer();
        int yRow = p[0].getRowStride();
        int pos = 0;
        if (yRow == w) {
            y.position(0);
            y.get(nv21, 0, w * hh);
            pos = w * hh;
        } else {
            for (int row = 0; row < hh; row++) {
                y.position(row * yRow);
                y.get(nv21, pos, w);
                pos += w;
            }
        }
        ByteBuffer u = p[1].getBuffer();
        ByteBuffer v = p[2].getBuffer();
        int uRow = p[1].getRowStride();
        int uPix = p[1].getPixelStride();
        int vRow = p[2].getRowStride();
        int vPix = p[2].getPixelStride();
        int ch = hh / 2;
        int cw = w / 2;
        for (int row = 0; row < ch; row++) {
            int ur = row * uRow;
            int vr = row * vRow;
            for (int col = 0; col < cw; col++) {
                nv21[pos++] = v.get(vr + col * vPix);
                nv21[pos++] = u.get(ur + col * uPix);
            }
        }
    }

    private static String pick(CameraManager m, boolean wantFront) throws Exception {
        String first = null;
        int want = wantFront ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
        for (String id : m.getCameraIdList()) {
            if (first == null) {
                first = id;
            }
            Integer f = m.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
            if (f != null && f == want) {
                return id;
            }
        }
        return first;
    }

    private static Size pickSize(CameraCharacteristics c) {
        StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = map != null ? map.getOutputSizes(ImageFormat.YUV_420_888) : null;
        if (sizes == null || sizes.length == 0) {
            return new Size(640, 480);
        }
        Size best = null;
        Size smallest = sizes[0];
        for (Size s : sizes) {
            int a = s.getWidth() * s.getHeight();
            if (a < smallest.getWidth() * smallest.getHeight()) {
                smallest = s;
            }
            if (s.getWidth() <= MAX_W && s.getHeight() <= MAX_H) {
                if (best == null || a > best.getWidth() * best.getHeight()) {
                    best = s;
                }
            }
        }
        return best != null ? best : smallest;
    }
}
