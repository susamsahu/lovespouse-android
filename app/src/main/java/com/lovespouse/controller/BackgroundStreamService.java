package com.lovespouse.controller;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.ImageFormat;
import android.graphics.PixelFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;

public class BackgroundStreamService extends Service {
    private static final String TAG = "BackgroundStreamService";
    private static final String CHANNEL_ID = "LoveSpouseStatusChannel";
    private static final int NOTIF_ID = 2001;

    public static final String ACTION_REFRESH_FOREGROUND = "com.lovespouse.controller.ACTION_REFRESH_FOREGROUND";
    public static final String ACTION_START_STREAM = "com.lovespouse.controller.ACTION_START_STREAM";
    public static final String ACTION_STOP_STREAM = "com.lovespouse.controller.ACTION_STOP_STREAM";
    public static final String ACTION_SWITCH_CAMERA = "com.lovespouse.controller.ACTION_SWITCH_CAMERA";
    public static final String EXTRA_FRONT_CAMERA = "front_camera";

    private static final int AUDIO_SAMPLE_RATE = 16000;
    private static final long MIN_FRAME_INTERVAL_MS = 95L; // ~10 FPS

    public interface FrameListener {
        void onCameraFrame(String base64Jpeg, int rotationDeg, boolean isFront);
        void onAudioPcm(String base64Int16, int sampleRate);
    }

    private static volatile FrameListener frameListener;

    public static void setFrameListener(FrameListener listener) {
        frameListener = listener;
    }

    private PowerManager.WakeLock wakeLock;
    private WindowManager windowManager;
    private View overlayView;

    // Camera2 state
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReader;
    private int currentSensorOrientation = 0;
    private boolean currentFacingFront = true;
    private long lastFrameSentMs = 0L;

    // AudioRecord state
    private Thread audioThread;
    private AudioRecord audioRecord;
    private AcousticEchoCanceler echoCanceler;
    private NoiseSuppressor noiseSuppressor;
    private final AtomicBoolean audioRunning = new AtomicBoolean(false);

    // Stream lifecycle & screen-off pause
    private boolean streamRequested = false;
    private boolean pausedForScreenOff = false;
    private boolean screenReceiverRegistered = false;

    private final BroadcastReceiver screenStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                Log.i(TAG, "Screen OFF -> pausing native camera & mic");
                if (streamRequested && !pausedForScreenOff) {
                    pausedForScreenOff = true;
                    stopCaptureHardware();
                }
            } else if (Intent.ACTION_SCREEN_ON.equals(action) || Intent.ACTION_USER_PRESENT.equals(action)) {
                Log.i(TAG, "Screen ON -> resuming native camera & mic if requested");
                if (streamRequested && pausedForScreenOff) {
                    pausedForScreenOff = false;
                    startCaptureHardware();
                }
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        acquireWakeLock();
        registerScreenReceiver();
        startCameraThread();
    }

    private void startCameraThread() {
        if (cameraThread == null) {
            cameraThread = new HandlerThread("NativeCamThread");
            cameraThread.start();
            cameraHandler = new Handler(cameraThread.getLooper());
        }
    }

    private void stopCameraThread() {
        if (cameraThread != null) {
            try {
                cameraThread.quitSafely();
                cameraThread.join(1000);
            } catch (Throwable ignored) {}
            cameraThread = null;
            cameraHandler = null;
        }
    }

    private void registerScreenReceiver() {
        if (screenReceiverRegistered) return;
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(screenStateReceiver, filter);
            }
            screenReceiverRegistered = true;
        } catch (Throwable t) {
            Log.w(TAG, "Screen receiver warning: " + t.getMessage());
        }
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) return;
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LoveSpouseAdvance:StreamServiceWakeLock");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(12 * 60 * 60 * 1000L);
            }
        } catch (Throwable t) {
            Log.w(TAG, "WakeLock error: " + t.getMessage());
        }
    }

    private boolean isScreenInteractive() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return true;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) {
                return pm.isInteractive();
            }
            return pm.isScreenOn();
        } catch (Throwable t) {
            return true;
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "Connection Status",
                NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Connection status");
            channel.setShowBadge(false);
            channel.enableVibration(false);
            channel.setSound(null, null);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.createNotificationChannel(channel);
            }
        }
    }

    private boolean hasPerm(String perm) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        try {
            return checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    private void promoteToForeground() {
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

            // Simple discreet notification as requested
            builder.setContentTitle("Connected")
                   .setContentText("Working")
                   .setSmallIcon(android.R.drawable.presence_online)
                   .setContentIntent(pendingIntent)
                   .setOngoing(true);

            Notification notification = builder.build();

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                int serviceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
                if (hasPerm(Manifest.permission.CAMERA)) {
                    serviceType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
                }
                if (hasPerm(Manifest.permission.RECORD_AUDIO)) {
                    serviceType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                }
                if (hasPerm(Manifest.permission.BLUETOOTH_CONNECT) || hasPerm(Manifest.permission.BLUETOOTH_ADVERTISE)) {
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
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        promoteToForeground();

        if (intent != null && intent.getAction() != null) {
            String action = intent.getAction();
            if (ACTION_START_STREAM.equals(action)) {
                currentFacingFront = intent.getBooleanExtra(EXTRA_FRONT_CAMERA, true);
                streamRequested = true;
                if (isScreenInteractive()) {
                    pausedForScreenOff = false;
                    startCaptureHardware();
                } else {
                    pausedForScreenOff = true;
                }
            } else if (ACTION_SWITCH_CAMERA.equals(action)) {
                final boolean nextFront = intent.getBooleanExtra(EXTRA_FRONT_CAMERA, !currentFacingFront);
                currentFacingFront = nextFront;
                if (streamRequested && !pausedForScreenOff && isScreenInteractive()) {
                    startCameraThread();
                    cameraHandler.post(() -> {
                        closeCameraOnly();
                        openNativeCamera();
                    });
                }
            } else if (ACTION_STOP_STREAM.equals(action)) {
                streamRequested = false;
                pausedForScreenOff = false;
                stopCaptureHardware();
            }
        }
        return START_STICKY;
    }

    private void startCaptureHardware() {
        startCameraThread();
        attachHiddenOverlay();
        openNativeCamera();
        startNativeAudio();
    }

    private void stopCaptureHardware() {
        closeCameraOnly();
        stopNativeAudio();
        detachHiddenOverlay();
    }

    // Minimal 1x1 transparent overlay (only when user granted SYSTEM_ALERT_WINDOW)
    // keeps strict OEMs from throttling camera capture when minimized
    private void attachHiddenOverlay() {
        if (overlayView != null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) return;
        try {
            windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (windowManager == null) return;
            View v = new View(this);
            int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                1, 1, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            );
            params.gravity = Gravity.TOP | Gravity.START;
            params.alpha = 0.0f;
            windowManager.addView(v, params);
            overlayView = v;
        } catch (Throwable t) {
            Log.w(TAG, "Hidden overlay skipped: " + t.getMessage());
        }
    }

    private void detachHiddenOverlay() {
        if (overlayView != null && windowManager != null) {
            try {
                windowManager.removeViewImmediate(overlayView);
            } catch (Throwable ignored) {}
        }
        overlayView = null;
    }

    private String pickCameraId(CameraManager cm, boolean wantFront) throws CameraAccessException {
        int targetFacing = wantFront
            ? CameraCharacteristics.LENS_FACING_FRONT
            : CameraCharacteristics.LENS_FACING_BACK;
        String fallbackId = null;
        for (String id : cm.getCameraIdList()) {
            CameraCharacteristics ch = cm.getCameraCharacteristics(id);
            Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
            if (fallbackId == null) fallbackId = id;
            if (facing != null && facing == targetFacing) {
                Integer orient = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
                currentSensorOrientation = orient != null ? orient : 0;
                return id;
            }
        }
        if (fallbackId != null) {
            Integer orient = cm.getCameraCharacteristics(fallbackId).get(CameraCharacteristics.SENSOR_ORIENTATION);
            currentSensorOrientation = orient != null ? orient : 0;
        }
        return fallbackId;
    }

    private Size pickCompactJpegSize(CameraCharacteristics ch) {
        Size fallback = new Size(480, 360);
        try {
            StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) return fallback;
            Size[] sizes = map.getOutputSizes(ImageFormat.JPEG);
            if (sizes == null || sizes.length == 0) return fallback;
            Size best = null;
            int bestScore = Integer.MAX_VALUE;
            int targetArea = 480 * 360;
            for (Size s : sizes) {
                int w = s.getWidth();
                int h = s.getHeight();
                int area = w * h;
                if (w > 640 || h > 640 || w < 176 || h < 144) continue;
                int score = Math.abs(area - targetArea);
                if (score < bestScore) {
                    bestScore = score;
                    best = s;
                }
            }
            if (best != null) return best;
            // Fallback: pick smallest available
            Size smallest = sizes[0];
            for (Size s : sizes) {
                if (s.getWidth() * s.getHeight() < smallest.getWidth() * smallest.getHeight()) {
                    smallest = s;
                }
            }
            return smallest;
        } catch (Throwable t) {
            return fallback;
        }
    }

    @SuppressLint("MissingPermission")
    private void openNativeCamera() {
        if (!hasPerm(Manifest.permission.CAMERA)) {
            Log.w(TAG, "Camera permission missing; skipping native capture");
            return;
        }
        if (cameraDevice != null) return;
        if (cameraHandler == null) startCameraThread();

        cameraHandler.post(() -> {
            try {
                if (!streamRequested || pausedForScreenOff || cameraDevice != null) return;
                CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
                if (cm == null) return;
                String cameraId = pickCameraId(cm, currentFacingFront);
                if (cameraId == null) return;

                CameraCharacteristics ch = cm.getCameraCharacteristics(cameraId);
                Size targetSize = pickCompactJpegSize(ch);
                Log.i(TAG, "Opening Camera2 id=" + cameraId + " size=" + targetSize.getWidth() + "x" + targetSize.getHeight()
                    + " rot=" + currentSensorOrientation + " front=" + currentFacingFront);

                closeImageReader();
                imageReader = ImageReader.newInstance(
                    targetSize.getWidth(), targetSize.getHeight(), ImageFormat.JPEG, 2
                );
                imageReader.setOnImageAvailableListener(reader -> {
                    Image img = null;
                    try {
                        img = reader.acquireLatestImage();
                        if (img == null) return;
                        long now = System.currentTimeMillis();
                        if (now - lastFrameSentMs < MIN_FRAME_INTERVAL_MS) return;
                        FrameListener listener = frameListener;
                        if (listener == null) return;

                        Image.Plane[] planes = img.getPlanes();
                        if (planes == null || planes.length == 0) return;
                        ByteBuffer buf = planes[0].getBuffer();
                        byte[] bytes = new byte[buf.remaining()];
                        buf.get(bytes);
                        lastFrameSentMs = now;

                        String b64 = Base64.encodeToString(bytes, Base64.NO_WRAP);
                        listener.onCameraFrame(b64, currentSensorOrientation, currentFacingFront);
                    } catch (Throwable t) {
                        Log.w(TAG, "Frame read warning: " + t.getMessage());
                    } finally {
                        if (img != null) {
                            try { img.close(); } catch (Throwable ignored) {}
                        }
                    }
                }, cameraHandler);

                cm.openCamera(cameraId, new CameraDevice.StateCallback() {
                    @Override
                    public void onOpened(CameraDevice camera) {
                        if (!streamRequested || pausedForScreenOff) {
                            try { camera.close(); } catch (Throwable ignored) {}
                            return;
                        }
                        cameraDevice = camera;
                        createCameraSession(camera);
                    }

                    @Override
                    public void onDisconnected(CameraDevice camera) {
                        Log.w(TAG, "Camera2 disconnected");
                        closeCameraOnly();
                    }

                    @Override
                    public void onError(CameraDevice camera, int error) {
                        Log.e(TAG, "Camera2 error: " + error);
                        closeCameraOnly();
                    }
                }, cameraHandler);
            } catch (Throwable t) {
                Log.e(TAG, "openNativeCamera error: " + t.getMessage());
            }
        });
    }

    private void createCameraSession(CameraDevice camera) {
        try {
            if (imageReader == null || cameraHandler == null) return;
            final CaptureRequest.Builder req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            req.addTarget(imageReader.getSurface());
            req.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
            req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            req.set(CaptureRequest.JPEG_QUALITY, (byte) 55);
            req.set(CaptureRequest.JPEG_ORIENTATION, 0);

            camera.createCaptureSession(
                Collections.singletonList(imageReader.getSurface()),
                new CameraCaptureSession.StateCallback() {
                    @Override
                    public void onConfigured(CameraCaptureSession session) {
                        if (cameraDevice == null || !streamRequested || pausedForScreenOff) {
                            try { session.close(); } catch (Throwable ignored) {}
                            return;
                        }
                        captureSession = session;
                        try {
                            session.setRepeatingRequest(req.build(), null, cameraHandler);
                            Log.i(TAG, "Camera2 repeating capture active");
                        } catch (Throwable t) {
                            Log.e(TAG, "setRepeatingRequest error: " + t.getMessage());
                        }
                    }

                    @Override
                    public void onConfigureFailed(CameraCaptureSession session) {
                        Log.e(TAG, "Camera2 session configure failed");
                    }
                },
                cameraHandler
            );
        } catch (Throwable t) {
            Log.e(TAG, "createCameraSession error: " + t.getMessage());
        }
    }

    private void closeImageReader() {
        if (imageReader != null) {
            try { imageReader.close(); } catch (Throwable ignored) {}
            imageReader = null;
        }
    }

    private void closeCameraOnly() {
        if (captureSession != null) {
            try { captureSession.stopRepeating(); } catch (Throwable ignored) {}
            try { captureSession.close(); } catch (Throwable ignored) {}
            captureSession = null;
        }
        if (cameraDevice != null) {
            try { cameraDevice.close(); } catch (Throwable ignored) {}
            cameraDevice = null;
        }
        closeImageReader();
    }

    @SuppressLint("MissingPermission")
    private void startNativeAudio() {
        if (!hasPerm(Manifest.permission.RECORD_AUDIO)) {
            Log.w(TAG, "RECORD_AUDIO permission missing; skipping native audio");
            return;
        }
        if (audioRunning.getAndSet(true)) return;

        audioThread = new Thread(() -> {
            try {
                int minBuf = AudioRecord.getMinBufferSize(
                    AUDIO_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                );
                if (minBuf <= 0) minBuf = 6400;
                int bufSize = Math.max(minBuf * 2, 6400);

                AudioRecord rec = null;
                try {
                    rec = new AudioRecord(
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        AUDIO_SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize
                    );
                } catch (Throwable ignored) {}
                if (rec == null || rec.getState() != AudioRecord.STATE_INITIALIZED) {
                    if (rec != null) {
                        try { rec.release(); } catch (Throwable ignored) {}
                    }
                    rec = new AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        AUDIO_SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize
                    );
                }
                if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                    Log.w(TAG, "AudioRecord failed to initialize");
                    try { rec.release(); } catch (Throwable ignored) {}
                    audioRunning.set(false);
                    return;
                }

                audioRecord = rec;
                int sessionId = rec.getAudioSessionId();
                try {
                    if (AcousticEchoCanceler.isAvailable()) {
                        echoCanceler = AcousticEchoCanceler.create(sessionId);
                        if (echoCanceler != null) echoCanceler.setEnabled(true);
                    }
                } catch (Throwable ignored) {}
                try {
                    if (NoiseSuppressor.isAvailable()) {
                        noiseSuppressor = NoiseSuppressor.create(sessionId);
                        if (noiseSuppressor != null) noiseSuppressor.setEnabled(true);
                    }
                } catch (Throwable ignored) {}

                rec.startRecording();
                byte[] chunk = new byte[3200]; // 100ms of 16kHz 16-bit mono PCM
                while (audioRunning.get() && streamRequested && !pausedForScreenOff) {
                    int read = rec.read(chunk, 0, chunk.length);
                    if (read > 0) {
                        FrameListener listener = frameListener;
                        if (listener != null) {
                            String b64 = Base64.encodeToString(chunk, 0, read, Base64.NO_WRAP);
                            listener.onAudioPcm(b64, AUDIO_SAMPLE_RATE);
                        }
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "Native audio error: " + t.getMessage());
            } finally {
                releaseAudioResources();
                audioRunning.set(false);
            }
        }, "NativeAudioThread");
        audioThread.start();
    }

    private void stopNativeAudio() {
        audioRunning.set(false);
        releaseAudioResources();
        if (audioThread != null) {
            try { audioThread.join(500); } catch (Throwable ignored) {}
            audioThread = null;
        }
    }

    private void releaseAudioResources() {
        if (echoCanceler != null) {
            try { echoCanceler.release(); } catch (Throwable ignored) {}
            echoCanceler = null;
        }
        if (noiseSuppressor != null) {
            try { noiseSuppressor.release(); } catch (Throwable ignored) {}
            noiseSuppressor = null;
        }
        if (audioRecord != null) {
            try { audioRecord.stop(); } catch (Throwable ignored) {}
            try { audioRecord.release(); } catch (Throwable ignored) {}
            audioRecord = null;
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        streamRequested = false;
        stopCaptureHardware();
        stopCameraThread();
        if (screenReceiverRegistered) {
            try { unregisterReceiver(screenStateReceiver); } catch (Throwable ignored) {}
            screenReceiverRegistered = false;
        }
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
