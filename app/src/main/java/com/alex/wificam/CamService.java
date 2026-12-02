package com.alex.wificam;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/** Foreground service that keeps the camera server alive in the background. */
public class CamService extends Service {

    static final String ACTION_STOP = "com.alex.wificam.STOP";
    static final int PORT = 8081;
    private static final String CH = "cam";

    static volatile boolean running;
    static volatile String error;
    static volatile Server server;
    static volatile Cam cam;

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    static void start(Context c) {
        Intent i = new Intent(c, CamService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            c.startForegroundService(i);
        } else {
            c.startService(i);
        }
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, CamService.class));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
            } else {
                startForeground(1, n);
            }
        } catch (Exception e) {
            error = "Can't run in background: " + e.getMessage();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (server == null) {
            Cam c = new Cam(this);
            Server s = new Server(c, PORT);
            try {
                s.start();
            } catch (Exception e) {
                error = "Port " + PORT + " busy: " + e.getMessage();
                c.release();
                stopSelf();
                return START_NOT_STICKY;
            }
            cam = c;
            server = s;
            running = true;
            error = null;
            takeLocks();
        }
        return START_NOT_STICKY;
    }

    @SuppressWarnings("deprecation")
    private void takeLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WiFiCam:server");
            wakeLock.acquire();
        } catch (Exception ignored) {
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            int mode = Build.VERSION.SDK_INT >= 29
                    ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
            wifiLock = wm.createWifiLock(mode, "WiFiCam:wifi");
            wifiLock.acquire();
        } catch (Exception ignored) {
        }
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null) {
            NotificationChannel ch = new NotificationChannel(CH, "Camera server", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        int pf = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), pf | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, CamService.class).setAction(ACTION_STOP), pf | PendingIntent.FLAG_UPDATE_CURRENT);
        String ip = MainActivity.ip();
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CH)
                : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("WiFi Cam is running")
                .setContentText(ip != null ? "http://" + ip + ":" + PORT : "Waiting for Wi-Fi")
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build());
        return b.build();
    }

    @Override
    public void onDestroy() {
        running = false;
        Server s = server;
        server = null;
        if (s != null) {
            s.stop();
        }
        Cam c = cam;
        cam = null;
        if (c != null) {
            c.release();
        }
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {
        }
        try {
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
