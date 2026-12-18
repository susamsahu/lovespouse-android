package com.lovespouse.controller;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

public class BackgroundStreamService extends Service {
    private static final String TAG = "BackgroundStreamService";
    private static final String CHANNEL_ID = "LoveSpouseStreamChannel";
    private static final int NOTIF_ID = 2001;
    private PowerManager.WakeLock wakeLock;

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        acquireWakeLock();
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                return;
            }
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LoveSpouseAdvance:StreamServiceWakeLock");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(12 * 60 * 60 * 1000L); // 12 hours
            }
        } catch (Throwable t) {
            Log.w(TAG, "WakeLock error: " + t.getMessage());
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "Love Spouse Active Session",
                NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Keeps live stream, audio, and BLE connection active while minimized");
            channel.setShowBadge(false);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.createNotificationChannel(channel);
            }
        }
    }

    private boolean hasPerm(String perm) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;
        }
        try {
            return checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            Intent appIntent = new Intent(this, MainActivity.class);
            appIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pendingIntent = PendingIntent.getActivity(this, 0, appIntent, pendingFlags);

            Notification.Builder builder;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder = new Notification.Builder(this, CHANNEL_ID);
            } else {
                builder = new Notification.Builder(this);
            }

            builder.setContentTitle("Love Spouse Advance Active")
                   .setContentText("Live Stream & BLE Radio running in background")
                   .setSmallIcon(android.R.drawable.stat_notify_sync)
                   .setContentIntent(pendingIntent)
                   .setOngoing(true);

            Notification notification = builder.build();

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // On Android 14+ (API 34+), only include foreground service types whose runtime permissions are granted
                int serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
                if (hasPerm(Manifest.permission.CAMERA)) {
                    serviceType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
                }
                if (hasPerm(Manifest.permission.RECORD_AUDIO)) {
                    serviceType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                }
                boolean hasBtConnect = hasPerm(Manifest.permission.BLUETOOTH_CONNECT);
                boolean hasBtAdvertise = hasPerm(Manifest.permission.BLUETOOTH_ADVERTISE);
                if (hasBtConnect || hasBtAdvertise) {
                    serviceType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
                }
                try {
                    startForeground(NOTIF_ID, notification, serviceType);
                } catch (Throwable sec) {
                    Log.w(TAG, "Fallback to mediaPlayback foreground type: " + sec.getMessage());
                    startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                int serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    if (hasPerm(Manifest.permission.CAMERA)) {
                        serviceType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
                    }
                    if (hasPerm(Manifest.permission.RECORD_AUDIO)) {
                        serviceType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (hasPerm(Manifest.permission.BLUETOOTH_CONNECT) || hasPerm(Manifest.permission.BLUETOOTH_ADVERTISE)) {
                        serviceType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
                    }
                } else {
                    serviceType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
                }
                startForeground(NOTIF_ID, notification, serviceType);
            } else {
                startForeground(NOTIF_ID, notification);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Foreground service start warning: " + t.getMessage());
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
