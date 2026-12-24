package com.lovespouse.controller;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity {
    private static final String TAG = "LoveSpouseMainActivity";
    private static final int PERMISSION_REQ_CODE = 1001;
    private WebView webView;
    private LoveSpouseBleManager bleManager;
    private PowerManager.WakeLock wakeLock;
    private final AtomicBoolean camFrameBusy = new AtomicBoolean(false);
    private final AtomicBoolean audioChunkBusy = new AtomicBoolean(false);

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        try {
            // Keep CPU active even when screen turns off or app is minimized
            PowerManager powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (powerManager != null) {
                wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LoveSpouseAdvance:WakeLock");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(10 * 60 * 60 * 1000L); // 10 hour safe timeout
            }
        } catch (Throwable t) {
            Log.w(TAG, "WakeLock init warning: " + t.getMessage());
        }

        try {
            // Notch cutout support for Android 9+ (Pie, API 28)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                getWindow().setAttributes(lp);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Cutout mode warning: " + t.getMessage());
        }

        try {
            // Keep status bar and navigation bar solid pitch black
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
                getWindow().setStatusBarColor(Color.BLACK);
                getWindow().setNavigationBarColor(Color.BLACK);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Status bar color warning: " + t.getMessage());
        }

        // Initialize BLE manager safely
        bleManager = new LoveSpouseBleManager(this);

        // Initialize WebView
        webView = new WebView(this);
        webView.setBackgroundColor(Color.BLACK);
        setContentView(webView);

        // Apply sticky immersive fullscreen
        applyFullScreenImmersive();

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setAllowFileAccessFromFileURLs(true);
        settings.setAllowUniversalAccessFromFileURLs(true);
        settings.setMediaPlaybackRequiresUserGesture(false);

        // Automatically grant WebView WebRTC permissions for camera & audio
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> {
                    try {
                        request.grant(request.getResources());
                    } catch (Throwable t) {
                        Log.e(TAG, "Error granting WebRTC permissions: " + t.getMessage());
                    }
                });
            }
        });
        webView.setWebViewClient(new WebViewClient());

        webView.addJavascriptInterface(new Object() {
            @JavascriptInterface
            public void sendCommand(int speed, String mode) {
                if (bleManager != null) {
                    bleManager.sendCommand(speed, mode);
                }
            }
            @JavascriptInterface
            public boolean isBleSupported() {
                return true;
            }
            @JavascriptInterface
            public void requestAllPermissions() {
                runOnUiThread(() -> checkAndRequestMandatoryPermissions());
            }
            @JavascriptInterface
            public boolean isNativeStreamSupported() {
                return true;
            }
            @JavascriptInterface
            public void startNativeStream(boolean frontCamera) {
                sendStreamServiceAction(BackgroundStreamService.ACTION_START_STREAM, frontCamera);
            }
            @JavascriptInterface
            public void stopNativeStream() {
                sendStreamServiceAction(BackgroundStreamService.ACTION_STOP_STREAM, false);
            }
            @JavascriptInterface
            public void switchNativeCamera(boolean frontCamera) {
                sendStreamServiceAction(BackgroundStreamService.ACTION_SWITCH_CAMERA, frontCamera);
            }
            @JavascriptInterface
            public boolean hasOverlayPermission() {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
                return Settings.canDrawOverlays(MainActivity.this);
            }
            @JavascriptInterface
            public void requestOverlayAndBatteryPermissions() {
                runOnUiThread(() -> {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(MainActivity.this)) {
                            Intent intent = new Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:" + getPackageName())
                            );
                            startActivity(intent);
                            return;
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                            if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
                                Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                                intent.setData(Uri.parse("package:" + getPackageName()));
                                startActivity(intent);
                            }
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "Overlay/Battery settings warning: " + t.getMessage());
                    }
                });
            }
        }, "AndroidBLE");

        // Bridge native Camera2 + AudioRecord frames from BackgroundStreamService to WebView PeerJS
        BackgroundStreamService.setFrameListener(new BackgroundStreamService.FrameListener() {
            @Override
            public void onCameraFrame(final String base64Jpeg, final int rotationDeg, final boolean isFront) {
                if (webView == null || !camFrameBusy.compareAndSet(false, true)) return;
                runOnUiThread(() -> {
                    try {
                        if (webView == null) {
                            camFrameBusy.set(false);
                            return;
                        }
                        String js = "window.__onNativeCameraFrame&&window.__onNativeCameraFrame('"
                            + base64Jpeg + "'," + rotationDeg + "," + isFront + ");";
                        webView.evaluateJavascript(js, value -> camFrameBusy.set(false));
                    } catch (Throwable t) {
                        camFrameBusy.set(false);
                    }
                });
            }

            @Override
            public void onAudioPcm(final String base64Int16, final int sampleRate) {
                if (webView == null || !audioChunkBusy.compareAndSet(false, true)) return;
                runOnUiThread(() -> {
                    try {
                        if (webView == null) {
                            audioChunkBusy.set(false);
                            return;
                        }
                        String js = "window.__onNativeAudioPcm&&window.__onNativeAudioPcm('"
                            + base64Int16 + "'," + sampleRate + ");";
                        webView.evaluateJavascript(js, value -> audioChunkBusy.set(false));
                    } catch (Throwable t) {
                        audioChunkBusy.set(false);
                    }
                });
            }
        });

        webView.loadUrl("file:///android_asset/lovespouse_controller.html");

        // Start Persistent Background Streaming & BLE Service
        startOrUpdateBackgroundService();

        // Enforce mandatory app permissions on launch
        checkAndRequestMandatoryPermissions();
    }

    private void sendStreamServiceAction(String action, boolean frontCamera) {
        try {
            Intent svcIntent = new Intent(this, BackgroundStreamService.class);
            svcIntent.setAction(action);
            svcIntent.putExtra(BackgroundStreamService.EXTRA_FRONT_CAMERA, frontCamera);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svcIntent);
            } else {
                startService(svcIntent);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Stream action error (" + action + "): " + t.getMessage());
        }
    }

    private void startOrUpdateBackgroundService() {
        try {
            Intent svcIntent = new Intent(this, BackgroundStreamService.class);
            svcIntent.setAction(BackgroundStreamService.ACTION_REFRESH_FOREGROUND);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svcIntent);
            } else {
                startService(svcIntent);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Error starting BackgroundStreamService: " + t.getMessage());
        }
    }

    private void applyFullScreenImmersive() {
        try {
            View decorView = getWindow().getDecorView();
            if (decorView != null) {
                decorView.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                );
            }
        } catch (Throwable t) {
            Log.w(TAG, "Immersive fullscreen warning: " + t.getMessage());
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyFullScreenImmersive();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        try {
            if (webView != null) {
                webView.resumeTimers();
            }
        } catch (Throwable ignored) {}
    }

    // Keep WebView, WebRTC, and timers active even when minimized or screen turned off
    @Override
    protected void onPause() {
        super.onPause();
        // Do NOT call webView.onPause() so WebRTC & BLE remain active in background
    }

    @Override
    protected void onStop() {
        super.onStop();
        // Do NOT stop timers or pause webview
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        BackgroundStreamService.setFrameListener(null);
        sendStreamServiceAction(BackgroundStreamService.ACTION_STOP_STREAM, false);
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable ignored) {}
    }

    private void checkAndRequestMandatoryPermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return;
        }

        try {
            List<String> needed = new ArrayList<>();

            // Mandatory Camera & Microphone permissions
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.CAMERA);
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.RECORD_AUDIO);
            }

            // Notification permission for background service (Android 13+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    needed.add(Manifest.permission.POST_NOTIFICATIONS);
                }
            }

            // Mandatory Bluetooth permissions for BLE broadcasting
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED) {
                    needed.add(Manifest.permission.BLUETOOTH_ADVERTISE);
                }
                if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                    needed.add(Manifest.permission.BLUETOOTH_CONNECT);
                }
            } else {
                if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                    needed.add(Manifest.permission.ACCESS_FINE_LOCATION);
                }
            }

            if (!needed.isEmpty()) {
                requestPermissions(needed.toArray(new String[0]), PERMISSION_REQ_CODE);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Permissions request error: " + t.getMessage());
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERMISSION_REQ_CODE) {
            boolean allGranted = true;
            for (int res : grantResults) {
                if (res != PackageManager.PERMISSION_GRANTED) {
                    allGranted = false;
                    break;
                }
            }

            if (!allGranted) {
                // Still update service for any permissions that were granted
                startOrUpdateBackgroundService();
                try {
                    new AlertDialog.Builder(this, AlertDialog.THEME_DEVICE_DEFAULT_DARK)
                        .setTitle("Permissions Required")
                        .setMessage("These permissions are required to connect to the toy and make it work.\n\nPlease grant all permissions to continue.")
                        .setCancelable(false)
                        .setPositiveButton("Grant Permissions", (dialog, which) -> checkAndRequestMandatoryPermissions())
                        .setNegativeButton("Open Settings", (dialog, which) -> {
                            try {
                                Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                                intent.setData(Uri.fromParts("package", getPackageName(), null));
                                startActivity(intent);
                            } catch (Throwable ignored) {}
                        })
                        .show();
                } catch (Throwable t) {
                    Log.e(TAG, "Dialog show warning: " + t.getMessage());
                }
            } else {
                // Upgrade foreground service now that camera, microphone, and Bluetooth permissions are granted
                startOrUpdateBackgroundService();
            }
        }
    }
}
