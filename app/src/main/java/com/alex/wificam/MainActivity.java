package com.alex.wificam;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;

/** One screen: QR code, address, viewers, Start/Stop. */
public class MainActivity extends Activity {

    private ImageView qr;
    private TextView addr;
    private TextView status;
    private Button toggle;
    private Button battery;
    private String shownUrl;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refresh();
            ui.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        float d = getResources().getDisplayMetrics().density;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.rgb(17, 24, 39));
        int pad = (int) (24 * d);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("WiFi Cam");
        title.setTextColor(Color.WHITE);
        title.setTextSize(28);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        qr = new ImageView(this);
        int q = (int) (260 * d);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(q, q);
        qlp.topMargin = (int) (16 * d);
        qlp.gravity = Gravity.CENTER_HORIZONTAL;
        root.addView(qr, qlp);

        addr = new TextView(this);
        addr.setTextColor(Color.rgb(96, 165, 250));
        addr.setTextSize(24);
        addr.setTypeface(Typeface.DEFAULT_BOLD);
        addr.setGravity(Gravity.CENTER);
        addr.setPadding(0, (int) (12 * d), 0, 0);
        root.addView(addr);

        status = new TextView(this);
        status.setTextColor(Color.rgb(156, 163, 175));
        status.setTextSize(15);
        status.setGravity(Gravity.CENTER);
        status.setPadding(0, (int) (8 * d), 0, (int) (16 * d));
        root.addView(status);

        toggle = new Button(this);
        toggle.setOnClickListener(v -> {
            if (CamService.running) {
                CamService.stop(this);
            } else {
                startServer();
            }
            ui.postDelayed(this::refresh, 300);
        });
        root.addView(toggle, new LinearLayout.LayoutParams((int) (260 * d), LinearLayout.LayoutParams.WRAP_CONTENT));

        battery = new Button(this);
        battery.setText("Allow running in background");
        battery.setOnClickListener(v -> askBattery());
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams((int) (260 * d), LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = (int) (8 * d);
        root.addView(battery, blp);

        setContentView(root);

        if (!CamService.running) {
            startServer();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.post(tick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(tick);
    }

    private void startServer() {
        if (Build.VERSION.SDK_INT >= 23) {
            boolean cam = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
            boolean notif = Build.VERSION.SDK_INT < 33
                    || checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED;
            if (!cam || !notif) {
                if (Build.VERSION.SDK_INT >= 33) {
                    requestPermissions(new String[]{Manifest.permission.CAMERA,
                            "android.permission.POST_NOTIFICATIONS"}, 1);
                } else {
                    requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
                }
                return;
            }
        }
        try {
            CamService.start(this);
        } catch (Exception e) {
            CamService.error = e.getMessage();
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            try {
                CamService.start(this);
            } catch (Exception e) {
                CamService.error = e.getMessage();
            }
        } else {
            CamService.error = "Camera permission is needed";
        }
        refresh();
    }

    private void askBattery() {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
            }
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {
            }
        }
    }

    private void refresh() {
        boolean on = CamService.running;
        toggle.setText(on ? "Stop" : "Start");

        boolean ignoring = true;
        if (Build.VERSION.SDK_INT >= 23) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            ignoring = pm.isIgnoringBatteryOptimizations(getPackageName());
        }
        battery.setVisibility(ignoring ? Button.GONE : Button.VISIBLE);

        String ip = ip();
        String url = ip != null ? "http://" + ip + ":" + CamService.PORT : null;
        if (on && url != null) {
            addr.setText(ip + ":" + CamService.PORT);
            if (!url.equals(shownUrl)) {
                qr.setImageBitmap(qr(url, 600));
                shownUrl = url;
            }
            qr.setAlpha(1f);
        } else {
            addr.setText(on ? "No Wi-Fi" : "Stopped");
            qr.setAlpha(0.15f);
        }

        String err = CamService.error;
        Cam c = CamService.cam;
        if (err == null && c != null) {
            err = c.error;
        }
        Server s = CamService.server;
        int viewers = s != null ? s.viewers.get() : 0;
        if (err != null) {
            status.setText("Error: " + err);
        } else if (!on) {
            status.setText("Tap Start");
        } else if (c != null && c.isRecording()) {
            status.setText("\u25cf Recording" + (viewers > 0 ? " · watching: " + viewers : ""));
        } else if (viewers > 0) {
            status.setText("Watching: " + viewers + (c != null && c.front ? " · front camera" : " · back camera"));
        } else {
            status.setText("Open the address in a browser on the same Wi-Fi");
        }
    }

    static String ip() {
        try {
            String other = null;
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        String s = a.getHostAddress();
                        String name = ni.getName();
                        if (name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan")) {
                            return s;
                        }
                        if (other == null && !name.startsWith("rmnet") && !name.startsWith("ccmni")) {
                            other = s;
                        }
                    }
                }
            }
            return other;
        } catch (Exception e) {
            return null;
        }
    }

    static Bitmap qr(String text, int size) {
        try {
            Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
            hints.put(EncodeHintType.MARGIN, 1);
            BitMatrix m = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints);
            int w = m.getWidth();
            int h = m.getHeight();
            int[] px = new int[w * h];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    px[y * w + x] = m.get(x, y) ? Color.BLACK : Color.WHITE;
                }
            }
            return Bitmap.createBitmap(px, w, h, Bitmap.Config.RGB_565);
        } catch (Exception e) {
            return null;
        }
    }
}
