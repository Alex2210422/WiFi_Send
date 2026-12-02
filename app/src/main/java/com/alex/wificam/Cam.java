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
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Size;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Collections;

/**
 * Camera2 capture that produces JPEG frames. The camera is opened only while someone
 * is watching (or taking a snapshot) and closed again after a few idle seconds.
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
    private CameraCaptureSession session;
    private ImageReader reader;
    private boolean opening;
    private long lastFrameAt;
    private byte[] nv21;
    private final ByteArrayOutputStream bos = new ByteArrayOutputStream(150000);

    volatile boolean front;
    /** Target frames per second (5..30), chosen from the web page. */
    volatile int fps = 15;
    volatile String error;
    private volatile long lastDemand;

    private final Object lock = new Object();
    private byte[] jpeg;
    private long seq;
    /** Frames delivered since the camera was last opened. */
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
            if (dev != null && System.currentTimeMillis() - lastDemand > IDLE_MS) {
                close();
            }
            h.postDelayed(this, 2000);
        }
    };

    boolean isOn() {
        return dev != null;
    }

    int framesSinceOpen() {
        return framesSinceOpen;
    }

    long currentSeq() {
        synchronized (lock) {
            return seq;
        }
    }

    /** Called by viewers: keeps the camera open (opens it if needed). */
    void demand() {
        lastDemand = System.currentTimeMillis();
        h.post(new Runnable() {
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
        h.post(new Runnable() {
            @Override
            public void run() {
                boolean wasOn = dev != null || opening;
                close();
                if (wasOn && !opening) {
                    open();
                }
            }
        });
    }

    /** Waits for a frame newer than last[0]. Returns null on timeout. */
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
        h.post(new Runnable() {
            @Override
            public void run() {
                h.removeCallbacks(idleCheck);
                close();
                thread.quitSafely();
            }
        });
    }

    // ---- camera thread only below ----

    private void open() {
        try {
            CameraManager m = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            String id = pick(m, front);
            if (id == null) {
                error = "No camera found";
                return;
            }
            Size sz = pickSize(m.getCameraCharacteristics(id));
            reader = ImageReader.newInstance(sz.getWidth(), sz.getHeight(), ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(onImage, h);
            opening = true;
            m.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice d) {
                    opening = false;
                    if (reader == null || System.currentTimeMillis() - lastDemand > IDLE_MS) {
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
        try {
            d.createCaptureSession(Collections.singletonList(reader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession s) {
                            if (dev != d || reader == null) {
                                s.close();
                                return;
                            }
                            session = s;
                            try {
                                CaptureRequest.Builder b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                b.addTarget(reader.getSurface());
                                b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                                s.setRepeatingRequest(b.build(), null, h);
                                error = null;
                            } catch (Exception e) {
                                error = String.valueOf(e.getMessage());
                                close();
                            }
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession s) {
                            error = "Camera setup failed";
                            close();
                        }
                    }, h);
        } catch (Exception e) {
            error = String.valueOf(e.getMessage());
            close();
        }
    }

    private void close() {
        if (session != null) {
            try {
                session.close();
            } catch (Exception ignored) {
            }
            session = null;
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
