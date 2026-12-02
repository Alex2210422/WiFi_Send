package com.alex.wificam;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Arrays;
import java.util.Comparator;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** Tiny HTTP server: web page, MJPEG stream, snapshot and a few controls. */
final class Server {

    private final Cam cam;
    private final int port;
    private ServerSocket ss;
    private volatile boolean running;
    private final ExecutorService pool = Executors.newCachedThreadPool();

    final AtomicInteger viewers = new AtomicInteger();
    volatile int rotation;

    Server(Cam cam, int port) {
        this.cam = cam;
        this.port = port;
    }

    void start() throws IOException {
        ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(port));
        running = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running) {
                    try {
                        final Socket s = ss.accept();
                        pool.execute(new Runnable() {
                            @Override
                            public void run() {
                                handle(s);
                            }
                        });
                    } catch (IOException e) {
                        if (!running) {
                            return;
                        }
                    }
                }
            }
        }, "http");
        t.start();
    }

    void stop() {
        running = false;
        try {
            if (ss != null) {
                ss.close();
            }
        } catch (IOException ignored) {
        }
        pool.shutdownNow();
    }

    private void handle(Socket s) {
        try {
            s.setSoTimeout(15000);
            s.setTcpNoDelay(true);
            String[] req = new String[1];
            String target = readPath(s.getInputStream(), req);
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), 65536);
            if (target == null) {
                return;
            }
            int q = target.indexOf('?');
            String path = q >= 0 ? target.substring(0, q) : target;
            String query = q >= 0 ? target.substring(q + 1) : "";
            if (path.equals("/") || path.equals("/index.html")) {
                send(out, "200 OK", "text/html; charset=utf-8", Page.HTML.getBytes(StandardCharsets.UTF_8), null);
            } else if (path.equals("/stream")) {
                stream(out);
            } else if (path.equals("/snap.jpg")) {
                snap(out);
            } else if (path.equals("/switch")) {
                cam.switchCamera();
                json(out);
            } else if (path.equals("/rotate")) {
                rotation = (rotation + 90) % 360;
                cam.rotation = rotation;
                json(out);
            } else if (path.equals("/record")) {
                cam.setRecording("1".equals(param(query, "on")));
                json(out);
            } else if (path.equals("/ev")) {
                try {
                    float v = Float.parseFloat(param(query, "v"));
                    if (Float.isNaN(v)) {
                        v = 0f;
                    }
                    cam.ev = Math.max(-2f, Math.min(2f, v));
                    cam.applySettings();
                } catch (Exception ignored) {
                }
                json(out);
            } else if (path.equals("/night")) {
                cam.night = "1".equals(param(query, "on"));
                cam.applySettings();
                json(out);
            } else if (path.equals("/recs")) {
                recs(out);
            } else if (path.equals("/delall")) {
                deleteAll(out);
            } else if (path.startsWith("/rec/")) {
                file(out, path.substring(5), req[0]);
            } else if (path.equals("/fps")) {
                int v = intParam(query, "v", cam.fps);
                if (v == 5 || v == 10 || v == 15 || v == 20 || v == 25 || v == 30) {
                    cam.fps = v;
                }
                json(out);
            } else if (path.equals("/info")) {
                json(out);
            } else {
                send(out, "404 Not Found", "text/plain", "Not found".getBytes(StandardCharsets.UTF_8), null);
            }
        } catch (Exception ignored) {
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static String readPath(InputStream in, String[] rangeOut) throws IOException {
        byte[] buf = new byte[8192];
        int n = 0;
        while (n < buf.length) {
            int b = in.read();
            if (b < 0) {
                return null;
            }
            buf[n++] = (byte) b;
            if (n >= 4 && buf[n - 4] == '\r' && buf[n - 3] == '\n' && buf[n - 2] == '\r' && buf[n - 1] == '\n') {
                break;
            }
        }
        String head = new String(buf, 0, n, StandardCharsets.US_ASCII);
        int eol = head.indexOf("\r\n");
        String line = eol >= 0 ? head.substring(0, eol) : head;
        for (String hl : head.split("\r\n")) {
            if (hl.regionMatches(true, 0, "Range:", 0, 6)) {
                rangeOut[0] = hl.substring(6).trim();
            }
        }
        String[] parts = line.split(" ");
        if (parts.length < 2) {
            return null;
        }
        return parts[1];
    }

    private static String param(String query, String name) {
        for (String kv : query.split("&")) {
            if (kv.startsWith(name + "=")) {
                return kv.substring(name.length() + 1);
            }
        }
        return "";
    }

    private File[] list() {
        File[] fs = cam.dir().listFiles();
        if (fs == null) {
            return new File[0];
        }
        java.util.List<File> keep = new java.util.ArrayList<>();
        for (File f : fs) {
            if (f.isFile() && f.getName().endsWith(".mp4")) {
                keep.add(f);
            }
        }
        fs = keep.toArray(new File[0]);
        Arrays.sort(fs, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return b.getName().compareTo(a.getName());
            }
        });
        return fs;
    }

    private void recs(OutputStream out) throws IOException {
        File cur = cam.currentFile();
        StringBuilder sb = new StringBuilder("[");
        for (File f : list()) {
            if (sb.length() > 1) {
                sb.append(',');
            }
            sb.append("{\"name\":\"").append(f.getName())
                    .append("\",\"size\":").append(f.length())
                    .append(",\"live\":").append(cur != null && cur.getName().equals(f.getName()))
                    .append('}');
        }
        sb.append(']');
        send(out, "200 OK", "application/json", sb.toString().getBytes(StandardCharsets.UTF_8), null);
    }

    private void deleteAll(OutputStream out) throws IOException {
        File cur = cam.currentFile();
        for (File f : list()) {
            if (cur == null || !cur.getName().equals(f.getName())) {
                f.delete();
            }
        }
        recs(out);
    }

    private void file(OutputStream out, String name, String range) throws IOException {
        if (!name.matches("rec_[0-9_]+\\.mp4")) {
            send(out, "404 Not Found", "text/plain", "Not found".getBytes(StandardCharsets.UTF_8), null);
            return;
        }
        File f = new File(cam.dir(), name);
        if (!f.isFile()) {
            send(out, "404 Not Found", "text/plain", "Not found".getBytes(StandardCharsets.UTF_8), null);
            return;
        }
        long len = f.length();
        long start = 0;
        long end = len - 1;
        boolean partial = false;
        if (range != null && range.startsWith("bytes=") && !range.contains(",")) {
            String r = range.substring(6);
            int dash = r.indexOf('-');
            try {
                if (dash == 0) {
                    long n = Long.parseLong(r.substring(1));
                    start = Math.max(0, len - n);
                } else {
                    start = Long.parseLong(r.substring(0, dash));
                    if (dash < r.length() - 1) {
                        end = Math.min(len - 1, Long.parseLong(r.substring(dash + 1)));
                    }
                }
                partial = start <= end && start < len;
            } catch (NumberFormatException ignored) {
                start = 0;
                end = len - 1;
            }
        }
        long count = end - start + 1;
        String head = "HTTP/1.1 " + (partial ? "206 Partial Content" : "200 OK") + "\r\n"
                + "Content-Type: video/mp4\r\n"
                + "Content-Length: " + count + "\r\n"
                + "Accept-Ranges: bytes\r\n"
                + (partial ? "Content-Range: bytes " + start + "-" + end + "/" + len + "\r\n" : "")
                + "Content-Disposition: attachment; filename=\"" + name + "\"\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(start);
            byte[] buf = new byte[65536];
            long left = count;
            while (left > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) {
                    break;
                }
                out.write(buf, 0, n);
                left -= n;
            }
        }
        out.flush();
    }

    private static int intParam(String query, String name, int def) {
        for (String kv : query.split("&")) {
            if (kv.startsWith(name + "=")) {
                try {
                    return Integer.parseInt(kv.substring(name.length() + 1));
                } catch (NumberFormatException e) {
                    return def;
                }
            }
        }
        return def;
    }

    private void stream(OutputStream out) throws IOException {
        viewers.incrementAndGet();
        try {
            out.write(("HTTP/1.1 200 OK\r\n"
                    + "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n"
                    + "Cache-Control: no-cache, no-store\r\n"
                    + "Pragma: no-cache\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            long[] last = {cam.currentSeq()};
            int misses = 0;
            while (running) {
                cam.demand();
                byte[] j = cam.next(last, 3000);
                if (j == null) {
                    if (++misses >= 10) {
                        return;
                    }
                    continue;
                }
                misses = 0;
                out.write(("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + j.length + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.write(j);
                out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }
        } finally {
            viewers.decrementAndGet();
        }
    }

    private void snap(OutputStream out) throws IOException {
        boolean wasOn = cam.isOn();
        long[] last = {cam.currentSeq()};
        byte[] j = null;
        long end = System.currentTimeMillis() + 6000;
        while (System.currentTimeMillis() < end) {
            cam.demand();
            byte[] f = cam.next(last, 1000);
            if (f == null) {
                continue;
            }
            j = f;
            // Let auto-exposure settle when the camera was just switched on.
            if (wasOn || cam.framesSinceOpen() >= 6) {
                break;
            }
        }
        if (j == null) {
            String err = cam.error != null ? cam.error : "No frame from camera";
            send(out, "503 Service Unavailable", "text/plain", err.getBytes(StandardCharsets.UTF_8), null);
            return;
        }
        String name = "cam_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".jpg";
        send(out, "200 OK", "image/jpeg", j, "Content-Disposition: attachment; filename=\"" + name + "\"\r\n");
    }

    private void json(OutputStream out) throws IOException {
        String err = cam.error;
        String body = "{\"front\":" + cam.front
                + ",\"rotation\":" + rotation
                + ",\"fps\":" + cam.fps
                + ",\"ev\":" + cam.ev
                + ",\"evOk\":" + cam.evSupported()
                + ",\"night\":" + cam.night
                + ",\"rec\":" + cam.recordWanted
                + ",\"recOn\":" + cam.isRecording()
                + ",\"recSec\":" + (cam.isRecording() ? (System.currentTimeMillis() - cam.recStartedAt) / 1000 : 0)
                + ",\"viewers\":" + viewers.get()
                + ",\"error\":" + (err == null ? "null" : "\"" + err.replace("\\", "\\\\").replace("\"", "'") + "\"")
                + "}";
        send(out, "200 OK", "application/json", body.getBytes(StandardCharsets.UTF_8), null);
    }

    private static void send(OutputStream out, String status, String type, byte[] body, String extra)
            throws IOException {
        String head = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-cache\r\n"
                + (extra != null ? extra : "")
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }
}
