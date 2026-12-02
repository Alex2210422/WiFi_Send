package com.alex.wificam;

import java.io.BufferedOutputStream;
import java.io.IOException;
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
            String target = readPath(s.getInputStream());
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
                json(out);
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

    private static String readPath(InputStream in) throws IOException {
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
        String[] parts = line.split(" ");
        if (parts.length < 2) {
            return null;
        }
        return parts[1];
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
