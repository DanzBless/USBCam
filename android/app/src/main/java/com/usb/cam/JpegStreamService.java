package com.usb.cam;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Foreground service that captures frames from Camera2 and streams them over USB or Wi-Fi.
 * Supports hardware-encoded H.264 / HEVC via MediaCodec (zero CPU copy, sharp video over
 * both USB and Wi-Fi) as well as high-quality JPEG fallback.
 */
public class JpegStreamService extends Service {

    private static final String TAG = "JpegStreamService";
    private static final String CHANNEL_ID = "stream";
    private static final int NOTIFICATION_ID = 1;

    // Intent extras (backward-compatible with original adb launch extras)
    public static final String EXTRA_SIZE_INDEX = "size_index";
    public static final String EXTRA_FACING = "facing";
    public static final String EXTRA_FIRST_START = "first_start";
    public static final String EXTRA_CODEC = "codec";
    public static final String EXTRA_QUALITY = "quality";
    public static final String EXTRA_FPS = "fps";
    public static final String EXTRA_CONN_MODE = "conn_mode";
    public static final String EXTRA_WIFI_HOST = "wifi_host";
    public static final String EXTRA_WIFI_PORT = "wifi_port";
    public static final String EXTRA_STABILIZATION = "stabilization";
    public static final String EXTRA_SHARPNESS = "sharpness";
    public static final String EXTRA_ORIENT = "orient";
    public static final String EXTRA_EV = "ev";
    public static final String EXTRA_ZOOM = "zoom";
    public static final String EXTRA_TORCH = "torch";
    public static final String EXTRA_FOCUS_LOCK = "focus_lock";
    public static final String EXTRA_TRIGGER_AF = "trigger_af";

    public interface StatusListener {
        void onStatusChanged(StreamStatus status);
    }

    public static final class StreamStatus {
        public final boolean running;
        public final boolean connected;
        public final String transport;
        public final String target;
        public final int facing;
        public final int sizeIndex;
        public final int actualWidth;
        public final int actualHeight;
        public final int codec;
        public final int qualityPreset;
        public final int targetFps;
        public final int bitrateMbps;
        public final int evIndex;
        public final int evMin;
        public final int evMax;
        public final float zoom;
        public final float maxZoom;
        public final boolean hasTorch;
        public final boolean torch;
        public final boolean focusLocked;
        public final boolean stabilization;
        public final int sharpness;
        public final int orientMode;

        StreamStatus(boolean running, boolean connected, String transport, String target,
                     int facing, int sizeIndex, int actualWidth, int actualHeight,
                     int codec, int qualityPreset, int targetFps, int bitrateMbps,
                     int evIndex, int evMin, int evMax, float zoom, float maxZoom,
                     boolean hasTorch, boolean torch, boolean focusLocked,
                     boolean stabilization, int sharpness, int orientMode) {
            this.running = running;
            this.connected = connected;
            this.transport = transport;
            this.target = target;
            this.facing = facing;
            this.sizeIndex = sizeIndex;
            this.actualWidth = actualWidth;
            this.actualHeight = actualHeight;
            this.codec = codec;
            this.qualityPreset = qualityPreset;
            this.targetFps = targetFps;
            this.bitrateMbps = bitrateMbps;
            this.evIndex = evIndex;
            this.evMin = evMin;
            this.evMax = evMax;
            this.zoom = zoom;
            this.maxZoom = maxZoom;
            this.hasTorch = hasTorch;
            this.torch = torch;
            this.focusLocked = focusLocked;
            this.stabilization = stabilization;
            this.sharpness = sharpness;
            this.orientMode = orientMode;
        }
    }

    private static volatile boolean serviceRunning = false;
    private static volatile StatusListener statusListener;
    private static volatile StreamStatus latestStatus;

    public static boolean isServiceRunning() {
        return serviceRunning;
    }

    public static StreamStatus getLatestStatus() {
        return latestStatus;
    }

    public static void setStatusListener(StatusListener l) {
        statusListener = l;
        if (l != null && latestStatus != null) {
            l.onStatusChanged(latestStatus);
        }
    }

    private final FrameSender sender = new FrameSender();

    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private CameraManager cameraManager;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private int sessionGen = 0;

    // JPEG capture path
    private ImageReader reader;

    // Hardware H.264 / HEVC MediaCodec path
    private MediaCodec encoder;
    private Surface encoderSurface;
    private Thread encoderDrainThread;
    private volatile boolean encoderRunning = false;

    private CaptureRequest.Builder requestBuilder;
    private CameraCharacteristics activeCharacteristics;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    // Connection / transport state
    private volatile boolean connected = false;
    private volatile String activeTransport = null;
    private volatile String activeTarget = null;
    private int connMode = StreamConfig.DEFAULT_CONN_MODE;
    private String wifiHost = "";
    private int wifiPort = StreamConfig.PORT;

    // Stream configuration
    private int facing = StreamConfig.FACING_BACK;
    private int sizeIndex = StreamConfig.DEFAULT_SIZE_INDEX;
    private Size size = new Size(1920, 1080);
    private Size captureSize = size;
    private int requestedCodec = StreamConfig.DEFAULT_CODEC;
    private int activeCodec = StreamConfig.DEFAULT_CODEC;
    private int qualityPreset = StreamConfig.DEFAULT_QUALITY;
    private int requestedFps = 30;
    private int activeFps = 30;
    private int bitrateBps = 16_000_000;
    private int orientMode = StreamConfig.DEFAULT_ORIENT;
    private volatile int rotationDegrees = 0;

    // Live ISP / lens controls
    private boolean stabilization = false; // EIS off by default (OIS remains on; EIS adds lookahead delay)
    private int sharpness = StreamConfig.DEFAULT_SHARP;
    private int evIndex = 0;
    private int evMin = 0;
    private int evMax = 0;
    private float zoomRatio = 1.0f;
    private float minZoomRatio = 1.0f;
    private float maxZoomRatio = 1.0f;
    private boolean hasTorch = false;
    private boolean torch = false;
    private boolean focusLocked = false;

    @Override
    public void onCreate() {
        super.onCreate();
        cameraThread = new HandlerThread("camera-thread");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
        cameraManager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);

        sender.setListener(new FrameSender.Listener() {
            @Override
            public void onStateChange(boolean isConnected, String transport, String target) {
                connected = isConnected;
                activeTransport = transport;
                activeTarget = target;
                Log.i(TAG, isConnected ? ("PC connected (" + transport + " " + target + ")") : "PC disconnected");
                if (isConnected) {
                    pushMetaPacket();
                }
                updateNotification();
                publishStatus();
            }

            @Override
            public void onRequestKeyframe() {
                requestEncoderSyncFrame();
            }

            @Override
            public void onCommand(String commandLine) {
                cameraHandler.post(() -> handleRemoteCommand(commandLine));
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getBooleanExtra("stop", false)) {
            stopSelf();
            return START_NOT_STICKY;
        }

        boolean needsReopen = (camera == null);
        boolean needsLiveUpdate = false;

        if (intent != null) {
            if (intent.hasExtra(EXTRA_CONN_MODE) || intent.hasExtra(EXTRA_WIFI_HOST) || intent.hasExtra(EXTRA_WIFI_PORT)) {
                connMode = intent.getIntExtra(EXTRA_CONN_MODE, connMode);
                String h = intent.getStringExtra(EXTRA_WIFI_HOST);
                if (h != null) wifiHost = h.trim();
                wifiPort = intent.getIntExtra(EXTRA_WIFI_PORT, wifiPort);
                sender.setTarget(connMode, wifiHost, wifiPort);
            }

            int newFacing = intent.getIntExtra(EXTRA_FACING, facing);
            int newIdx = intent.getIntExtra(EXTRA_SIZE_INDEX, sizeIndex);
            newIdx = Math.max(0, Math.min(newIdx, StreamConfig.SIZES.length - 1));
            int newCodec = intent.getIntExtra(EXTRA_CODEC, requestedCodec);
            int newQuality = intent.getIntExtra(EXTRA_QUALITY, qualityPreset);
            int newFps = intent.getIntExtra(EXTRA_FPS, requestedFps);
            boolean newStab = intent.getBooleanExtra(EXTRA_STABILIZATION, stabilization);
            int newSharp = intent.getIntExtra(EXTRA_SHARPNESS, sharpness);
            int newOrient = intent.getIntExtra(EXTRA_ORIENT, orientMode);

            if (newFacing != facing || newIdx != sizeIndex || newCodec != requestedCodec
                    || newQuality != qualityPreset || newFps != requestedFps) {
                needsReopen = true;
            }
            if (newStab != stabilization || newSharp != sharpness) {
                needsLiveUpdate = true;
            }

            facing = newFacing;
            sizeIndex = newIdx;
            size = new Size(StreamConfig.SIZES[newIdx][0], StreamConfig.SIZES[newIdx][1]);
            requestedCodec = newCodec;
            qualityPreset = newQuality;
            requestedFps = newFps;
            stabilization = newStab;
            sharpness = newSharp;

            if (newOrient != orientMode) {
                orientMode = newOrient;
                cameraHandler.post(this::refreshRotation);
            }

            if (intent.hasExtra(EXTRA_EV)) {
                evIndex = intent.getIntExtra(EXTRA_EV, evIndex);
                needsLiveUpdate = true;
            }
            if (intent.hasExtra(EXTRA_ZOOM)) {
                zoomRatio = intent.getFloatExtra(EXTRA_ZOOM, zoomRatio);
                needsLiveUpdate = true;
            }
            if (intent.hasExtra(EXTRA_TORCH)) {
                torch = intent.getBooleanExtra(EXTRA_TORCH, torch);
                needsLiveUpdate = true;
            }
            if (intent.hasExtra(EXTRA_FOCUS_LOCK)) {
                focusLocked = intent.getBooleanExtra(EXTRA_FOCUS_LOCK, focusLocked);
                needsLiveUpdate = true;
            }
            if (intent.getBooleanExtra(EXTRA_TRIGGER_AF, false)) {
                cameraHandler.post(this::triggerAutoFocus);
            }
        }

        if (needsReopen) {
            cameraHandler.post(this::openCameraAndStream);
        } else if (needsLiveUpdate) {
            cameraHandler.post(this::applyLiveParameters);
        }

        startForeground(NOTIFICATION_ID, buildNotification());
        serviceRunning = true;
        sender.setTarget(connMode, wifiHost, wifiPort);
        sender.start();
        acquireLocks();
        publishStatus();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        serviceRunning = false;
        releaseLocks();
        closeCamera();
        sender.stop();
        if (cameraThread != null) {
            cameraThread.quitSafely();
            cameraThread = null;
        }
        publishStatus();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        cameraHandler.post(this::refreshRotation);
    }

    private void acquireLocks() {
        if (wakeLock == null) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "usbcam:stream");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        }
        if (wifiLock == null) {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                int mode = Build.VERSION.SDK_INT >= 29
                        ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                        : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                wifiLock = wm.createWifiLock(mode, "usbcam:wifi");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        }
    }

    private void releaseLocks() {
        if (wakeLock != null) {
            try { wakeLock.release(); } catch (Exception ignored) {}
            wakeLock = null;
        }
        if (wifiLock != null) {
            try { wifiLock.release(); } catch (Exception ignored) {}
            wifiLock = null;
        }
    }

    // ---------- notification ----------

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Camera stream",
                    NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        String text = connected
                ? ("Connected via " + activeTransport + " (" + StreamConfig.codecName(activeCodec)
                + " " + captureSize.getWidth() + "x" + captureSize.getHeight() + ")")
                : "Waiting for PC receiver (USB or Wi-Fi)";
        return b.setContentTitle("USBCam streaming")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void updateNotification() {
        if (!serviceRunning) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIFICATION_ID, buildNotification());
        }
    }

    // ---------- camera open / close ----------

    private String cameraIdFor(int targetFacing) throws CameraAccessException {
        for (String id : cameraManager.getCameraIdList()) {
            Integer f = cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING);
            if (f == null) continue;
            if (targetFacing == StreamConfig.FACING_BACK && f == CameraCharacteristics.LENS_FACING_BACK)
                return id;
            if (targetFacing == StreamConfig.FACING_FRONT && f == CameraCharacteristics.LENS_FACING_FRONT)
                return id;
        }
        return null;
    }

    private void openCameraAndStream() {
        sender.resetStream(true);
        closeCamera();
        try {
            String id = cameraIdFor(facing);
            if (id == null) {
                Log.e(TAG, "no camera for facing " + facing);
                return;
            }
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                Log.e(TAG, "camera permission missing");
                return;
            }

            CameraCharacteristics cc = cameraManager.getCameraCharacteristics(id);
            activeCharacteristics = cc;
            readCameraCapabilities(cc);

            activeCodec = resolveSupportedCodec(requestedCodec);
            captureSize = chooseSize(cc, activeCodec);
            refreshRotationInternal(cc);

            Log.i(TAG, "opening camera " + id + " codec=" + StreamConfig.codecName(activeCodec)
                    + " size=" + captureSize + " rot=" + rotationDegrees);

            cameraManager.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice cam) {
                    camera = cam;
                    cameraHandler.postDelayed(JpegStreamService.this::startSessionSafe, 120);
                }
                @Override public void onDisconnected(CameraDevice cam) { closeCamera(); }
                @Override public void onError(CameraDevice cam, int error) {
                    Log.e(TAG, "camera error " + error);
                    closeCamera();
                }
            }, cameraHandler);
        } catch (CameraAccessException | SecurityException e) {
            Log.e(TAG, "open failed", e);
        }
    }

    private void readCameraCapabilities(CameraCharacteristics cc) {
        Range<Integer> evRange = cc.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        if (evRange != null) {
            evMin = evRange.getLower();
            evMax = evRange.getUpper();
            evIndex = Math.max(evMin, Math.min(evMax, evIndex));
        } else {
            evMin = 0;
            evMax = 0;
            evIndex = 0;
        }

        if (Build.VERSION.SDK_INT >= 30) {
            Range<Float> zRange = cc.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            if (zRange != null) {
                minZoomRatio = zRange.getLower();
                maxZoomRatio = Math.min(8.0f, zRange.getUpper());
            } else {
                minZoomRatio = 1.0f;
                Float mz = cc.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
                maxZoomRatio = mz != null ? Math.min(8.0f, mz) : 1.0f;
            }
        } else {
            minZoomRatio = 1.0f;
            Float mz = cc.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            maxZoomRatio = mz != null ? Math.min(8.0f, mz) : 1.0f;
        }
        zoomRatio = Math.max(minZoomRatio, Math.min(maxZoomRatio, zoomRatio));

        Boolean flashAvail = cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
        hasTorch = (flashAvail != null && flashAvail && facing == StreamConfig.FACING_BACK);
        if (!hasTorch) torch = false;
    }

    private int resolveSupportedCodec(int desired) {
        if (desired == StreamConfig.CODEC_JPEG) return StreamConfig.CODEC_JPEG;
        if (desired == StreamConfig.CODEC_HEVC && hasHardwareEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC)) {
            return StreamConfig.CODEC_HEVC;
        }
        if (hasHardwareEncoder(MediaFormat.MIMETYPE_VIDEO_AVC)) {
            return StreamConfig.CODEC_H264;
        }
        return StreamConfig.CODEC_JPEG;
    }

    private static boolean hasHardwareEncoder(String mime) {
        return findEncoderInfo(mime) != null;
    }

    private static MediaCodecInfo findEncoderInfo(String mime) {
        MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
        MediaCodecInfo fallback = null;
        for (MediaCodecInfo info : list.getCodecInfos()) {
            if (!info.isEncoder()) continue;
            for (String t : info.getSupportedTypes()) {
                if (t.equalsIgnoreCase(mime)) {
                    String name = info.getName().toLowerCase(Locale.US);
                    boolean isSoftware = name.startsWith("omx.google.") || name.startsWith("c2.android.");
                    if (!isSoftware) return info;
                    if (fallback == null) fallback = info;
                }
            }
        }
        return fallback;
    }

    /**
     * Pick the requested size if supported; otherwise score aspect-ratio match first,
     * then area closeness (fixes 1080p picking 4:3/1:1 sizes with similar pixel count).
     */
    private Size chooseSize(CameraCharacteristics cc, int codec) {
        StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) return size;

        Size[] candidates = (codec == StreamConfig.CODEC_JPEG)
                ? map.getOutputSizes(ImageFormat.JPEG)
                : map.getOutputSizes(MediaCodec.class);
        if (candidates == null || candidates.length == 0) {
            candidates = map.getOutputSizes(android.graphics.SurfaceTexture.class);
        }
        if (candidates == null || candidates.length == 0) return size;

        MediaCodecInfo.VideoCapabilities videoCaps = null;
        if (codec != StreamConfig.CODEC_JPEG) {
            String mime = codec == StreamConfig.CODEC_HEVC
                    ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
            MediaCodecInfo enc = findEncoderInfo(mime);
            if (enc != null) {
                try {
                    videoCaps = enc.getCapabilitiesForType(mime).getVideoCapabilities();
                } catch (Exception ignored) {}
            }
        }

        double wantAr = (double) size.getWidth() / size.getHeight();
        double wantArea = (double) size.getWidth() * size.getHeight();
        Size best = null;
        double bestScore = Double.MAX_VALUE;

        for (Size s : candidates) {
            if (videoCaps != null && !videoCaps.isSizeSupported(s.getWidth(), s.getHeight())) {
                continue;
            }
            if (s.getWidth() == size.getWidth() && s.getHeight() == size.getHeight()) {
                return s;
            }
            double ar = (double) s.getWidth() / s.getHeight();
            double area = (double) s.getWidth() * s.getHeight();
            double arDiff = Math.abs(ar - wantAr);
            double areaDiff = Math.abs(area - wantArea) / wantArea;
            double score = arDiff * 100.0 + areaDiff;
            if (score < bestScore) {
                bestScore = score;
                best = s;
            }
        }
        return best != null ? best : candidates[0];
    }

    private void refreshRotation() {
        if (activeCharacteristics == null) return;
        refreshRotationInternal(activeCharacteristics);
        pushMetaPacket();
        publishStatus();
    }

    private void refreshRotationInternal(CameraCharacteristics cc) {
        if (orientMode == StreamConfig.ORIENT_RAW) {
            rotationDegrees = 0;
            return;
        }
        Integer sensorOrient = cc.get(CameraCharacteristics.SENSOR_ORIENTATION);
        int sensor = sensorOrient == null ? 90 : sensorOrient;
        if (orientMode == StreamConfig.ORIENT_PORTRAIT) {
            rotationDegrees = sensor;
            return;
        }
        if (orientMode == StreamConfig.ORIENT_LANDSCAPE) {
            android.hardware.display.DisplayManager dm =
                    (android.hardware.display.DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            int device = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY).getRotation() * 90;
            int autoRot = (facing == StreamConfig.FACING_FRONT)
                    ? (sensor + device) % 360
                    : (sensor - device + 360) % 360;
            rotationDegrees = (autoRot == 180) ? 180 : 0;
            return;
        }
        // ORIENT_AUTO: official Camera2 upright rotation formula
        android.hardware.display.DisplayManager dm =
                (android.hardware.display.DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        int device = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY).getRotation() * 90;
        if (facing == StreamConfig.FACING_FRONT) {
            rotationDegrees = (sensor + device) % 360;
        } else {
            rotationDegrees = (sensor - device + 360) % 360;
        }
    }

    private int rotationIndex() {
        return ((rotationDegrees / 90) % 4 + 4) % 4;
    }

    private void startSessionSafe() {
        if (camera == null) return;
        startSession();
    }

    private void startSession() {
        try {
            final int gen = ++sessionGen;
            CameraCharacteristics cc = activeCharacteristics != null
                    ? activeCharacteristics
                    : cameraManager.getCameraCharacteristics(camera.getId());

            Range<Integer> chosenFpsRange = chooseFpsRange(cc, requestedFps);
            activeFps = chosenFpsRange != null ? chosenFpsRange.getUpper() : 30;

            List<Surface> surfaces = new ArrayList<>();
            if (activeCodec != StreamConfig.CODEC_JPEG) {
                if (startVideoEncoder(activeCodec, captureSize.getWidth(), captureSize.getHeight(), activeFps)) {
                    surfaces.add(encoderSurface);
                } else {
                    Log.w(TAG, "MediaCodec init failed; falling back to JPEG");
                    activeCodec = StreamConfig.CODEC_JPEG;
                    captureSize = chooseSize(cc, activeCodec);
                }
            }

            if (activeCodec == StreamConfig.CODEC_JPEG) {
                reader = ImageReader.newInstance(captureSize.getWidth(), captureSize.getHeight(),
                        ImageFormat.JPEG, 3);
                reader.setOnImageAvailableListener(this::onJpegImage, cameraHandler);
                surfaces.add(reader.getSurface());
            }

            camera.createCaptureSession(surfaces, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    if (gen != sessionGen || camera == null) {
                        try { s.close(); } catch (Exception ignored) {}
                        return;
                    }
                    session = s;
                    try {
                        requestBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                        for (Surface surf : surfaces) {
                            requestBuilder.addTarget(surf);
                        }
                        if (chosenFpsRange != null) {
                            requestBuilder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, chosenFpsRange);
                        }
                        applyIspSettings(requestBuilder, cc);
                        session.setRepeatingRequest(requestBuilder.build(), null, cameraHandler);
                        Log.i(TAG, "streaming started " + StreamConfig.codecName(activeCodec)
                                + " " + captureSize + " @ " + activeFps + "fps");
                        pushMetaPacket();
                        updateNotification();
                        publishStatus();
                    } catch (CameraAccessException | IllegalStateException e) {
                        Log.w(TAG, "repeating request failed", e);
                    }
                }

                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    Log.e(TAG, "session configure failed");
                    final int curGen = sessionGen;
                    cameraHandler.postDelayed(() -> {
                        if (camera != null && session == null && curGen == sessionGen) {
                            if (activeCodec != StreamConfig.CODEC_JPEG) {
                                // Some sensors disallow MediaCodec surface at 4K/60fps; fallback safely
                                requestedFps = 30;
                                activeCodec = StreamConfig.CODEC_JPEG;
                            }
                            openCameraAndStream();
                        }
                    }, 300);
                }
            }, cameraHandler);
        } catch (CameraAccessException e) {
            Log.e(TAG, "startSession failed", e);
        }
    }

    private Range<Integer> chooseFpsRange(CameraCharacteristics cc, int desiredFps) {
        Range<Integer>[] fpsRanges = cc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (fpsRanges == null || fpsRanges.length == 0) return null;

        Range<Integer> best = null;
        if (desiredFps >= 55) {
            for (Range<Integer> r : fpsRanges) {
                if (r.getLower() == 60 && r.getUpper() == 60) return r;
            }
            for (Range<Integer> r : fpsRanges) {
                if (r.getUpper() >= 55 && (best == null || r.getLower() > best.getLower())) best = r;
            }
            if (best != null) return best;
        }
        // 1) Exact [30,30] first: constant 30 fps without low-light throttle.
        for (Range<Integer> r : fpsRanges) {
            if (r.getLower() == 30 && r.getUpper() == 30) return r;
        }
        // 2) Narrowest range reaching 30.
        for (Range<Integer> r : fpsRanges) {
            if (r.getUpper() >= 30 && (best == null || r.getLower() > best.getLower())) best = r;
        }
        // 3) Highest upper bound <= 60.
        if (best == null) {
            for (Range<Integer> r : fpsRanges) {
                if (r.getUpper() <= 60 && (best == null || r.getUpper() > best.getUpper())) best = r;
            }
        }
        return best;
    }

    private void applyIspSettings(CaptureRequest.Builder b, CameraCharacteristics cc) {
        // Focus mode
        int[] afModes = cc.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if (focusLocked && contains(afModes, CaptureRequest.CONTROL_AF_MODE_AUTO)) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
        } else if (contains(afModes, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        }

        // Exposure compensation
        if (evMin < evMax) {
            int clampedEv = Math.max(evMin, Math.min(evMax, evIndex));
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clampedEv);
        }

        // Zoom
        if (Build.VERSION.SDK_INT >= 30 && maxZoomRatio > 1.0f) {
            float z = Math.max(minZoomRatio, Math.min(maxZoomRatio, zoomRatio));
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, z);
        } else if (maxZoomRatio > 1.0f) {
            Rect activeRect = cc.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            if (activeRect != null) {
                float z = Math.max(1.0f, Math.min(maxZoomRatio, zoomRatio));
                int cropW = Math.round(activeRect.width() / z);
                int cropH = Math.round(activeRect.height() / z);
                int dx = (activeRect.width() - cropW) / 2;
                int dy = (activeRect.height() - cropH) / 2;
                b.set(CaptureRequest.SCALER_CROP_REGION,
                        new Rect(activeRect.left + dx, activeRect.top + dy,
                                activeRect.left + dx + cropW, activeRect.top + dy + cropH));
            }
        }

        // Torch
        if (hasTorch) {
            b.set(CaptureRequest.FLASH_MODE,
                    torch ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
        }

        // Optical stabilization (0ms latency -> always prefer ON) + EIS (opt-in, adds lookahead)
        int[] oisModes = cc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
        if (oisModes != null && contains(oisModes, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
        }
        int[] eisModes = cc.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES);
        if (eisModes != null) {
            int wantEis = stabilization
                    ? CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                    : CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF;
            if (contains(eisModes, wantEis)) {
                b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, wantEis);
            }
        }

        // Sharpness & Noise Reduction
        int[] edgeModes = cc.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES);
        int[] nrModes = cc.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES);
        boolean highResOr60 = ((long) captureSize.getWidth() * captureSize.getHeight() > 1920L * 1080L)
                || activeFps >= 55;
        if (sharpness == StreamConfig.SHARP_CRISP) {
            int wantEdge = (!highResOr60 && contains(edgeModes, CaptureRequest.EDGE_MODE_HIGH_QUALITY))
                    ? CaptureRequest.EDGE_MODE_HIGH_QUALITY
                    : CaptureRequest.EDGE_MODE_FAST;
            if (contains(edgeModes, wantEdge)) {
                b.set(CaptureRequest.EDGE_MODE, wantEdge);
            }
            if (contains(nrModes, CaptureRequest.NOISE_REDUCTION_MODE_FAST)) {
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST);
            }
        } else {
            if (contains(edgeModes, CaptureRequest.EDGE_MODE_FAST)) {
                b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST);
            }
            if (contains(nrModes, CaptureRequest.NOISE_REDUCTION_MODE_FAST)) {
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST);
            }
        }

        // JPEG quality (for JPEG codec mode); keep JPEG_ORIENTATION = 0 so PC handles rotIdx uniformly
        if (activeCodec == StreamConfig.CODEC_JPEG) {
            b.set(CaptureRequest.JPEG_QUALITY, (byte) StreamConfig.jpegQualityFor(
                    captureSize.getWidth(), captureSize.getHeight(), qualityPreset));
            b.set(CaptureRequest.JPEG_ORIENTATION, 0);
        }
    }

    private void applyLiveParameters() {
        if (session == null || requestBuilder == null || activeCharacteristics == null) return;
        try {
            applyIspSettings(requestBuilder, activeCharacteristics);
            session.setRepeatingRequest(requestBuilder.build(), null, cameraHandler);
            pushMetaPacket();
            publishStatus();
        } catch (CameraAccessException | IllegalStateException e) {
            Log.w(TAG, "live update failed", e);
        }
    }

    private void triggerAutoFocus() {
        if (session == null || requestBuilder == null || activeCharacteristics == null) return;
        try {
            int[] afModes = activeCharacteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            if (!contains(afModes, CaptureRequest.CONTROL_AF_MODE_AUTO)) return;
            focusLocked = true;
            applyIspSettings(requestBuilder, activeCharacteristics);
            requestBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
            session.capture(requestBuilder.build(), null, cameraHandler);
            requestBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
            session.setRepeatingRequest(requestBuilder.build(), null, cameraHandler);
            pushMetaPacket();
            publishStatus();
        } catch (CameraAccessException | IllegalStateException e) {
            Log.w(TAG, "trigger AF failed", e);
        }
    }

    private static boolean contains(int[] arr, int value) {
        if (arr == null) return false;
        for (int v : arr) {
            if (v == value) return true;
        }
        return false;
    }

    // ---------- MediaCodec hardware encoder ----------

    private boolean startVideoEncoder(int codecId, int width, int height, int fps) {
        stopVideoEncoder();
        String mime = (codecId == StreamConfig.CODEC_HEVC)
                ? MediaFormat.MIMETYPE_VIDEO_HEVC
                : MediaFormat.MIMETYPE_VIDEO_AVC;
        bitrateBps = StreamConfig.bitrateFor(width, height, fps, qualityPreset, codecId);

        MediaCodecInfo info = findEncoderInfo(mime);
        if (info == null) return false;

        try {
            encoder = MediaCodec.createByCodecName(info.getName());
            MediaFormat fmt = createBaseFormat(mime, width, height, fps, bitrateBps);
            try {
                applyHighProfileIfSupported(fmt, info, mime, codecId);
                encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (Exception profileEx) {
                Log.w(TAG, "High profile config rejected, retrying base format: " + profileEx.getMessage());
                encoder.release();
                encoder = MediaCodec.createByCodecName(info.getName());
                fmt = createBaseFormat(mime, width, height, fps, bitrateBps);
                encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            }

            encoderSurface = encoder.createInputSurface();
            encoder.start();
            encoderRunning = true;
            encoderDrainThread = new Thread(() -> drainEncoderLoop(codecId), "encoder-drain");
            encoderDrainThread.setDaemon(true);
            encoderDrainThread.start();
            Log.i(TAG, "MediaCodec started: " + info.getName() + " " + width + "x" + height
                    + " @ " + (bitrateBps / 1_000_000) + " Mbps");
            return true;
        } catch (Exception e) {
            Log.e(TAG, "startVideoEncoder failed", e);
            stopVideoEncoder();
            return false;
        }
    }

    private static MediaFormat createBaseFormat(String mime, int width, int height, int fps, int bps) {
        MediaFormat fmt = MediaFormat.createVideoFormat(mime, width, height);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bps);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
        if (Build.VERSION.SDK_INT >= 29) {
            fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            fmt.setInteger(MediaFormat.KEY_LATENCY, 1);
        }
        return fmt;
    }

    private static void applyHighProfileIfSupported(MediaFormat fmt, MediaCodecInfo info, String mime, int codecId) {
        MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(mime);
        if (caps == null || caps.profileLevels == null) return;
        if (codecId == StreamConfig.CODEC_H264) {
            int bestLevel = -1;
            for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
                if (pl.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh && pl.level > bestLevel) {
                    bestLevel = pl.level;
                }
            }
            if (bestLevel > 0) {
                fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
                fmt.setInteger(MediaFormat.KEY_LEVEL, bestLevel);
            }
        } else if (codecId == StreamConfig.CODEC_HEVC) {
            int bestLevel = -1;
            for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
                if (pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain && pl.level > bestLevel) {
                    bestLevel = pl.level;
                }
            }
            if (bestLevel > 0) {
                fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain);
                fmt.setInteger(MediaFormat.KEY_LEVEL, bestLevel);
            }
        }
    }

    private void drainEncoderLoop(int codecId) {
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        while (encoderRunning) {
            MediaCodec mc = encoder;
            if (mc == null) break;
            try {
                int idx = mc.dequeueOutputBuffer(bi, 20_000);
                if (idx >= 0) {
                    ByteBuffer outBuf = mc.getOutputBuffer(idx);
                    if (outBuf != null && bi.size > 0) {
                        outBuf.position(bi.offset);
                        outBuf.limit(bi.offset + bi.size);

                        boolean isConfig = (bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        boolean isKey = (bi.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;

                        byte[] pkt = new byte[3 + bi.size];
                        pkt[0] = StreamConfig.MAGIC_VIDEO;
                        pkt[1] = (byte) codecId;
                        int flags = (facing & 0x01)
                                | ((rotationIndex() & 0x03) << 1)
                                | (isConfig ? StreamConfig.FLAG_CONFIG : 0)
                                | (isKey ? StreamConfig.FLAG_KEYFRAME : 0);
                        pkt[2] = (byte) flags;
                        outBuf.get(pkt, 3, bi.size);

                        if (sender.isRunning()) {
                            if (isConfig) {
                                sender.offerCodecConfig(pkt);
                            } else {
                                sender.offerEncodedFrame(pkt, isKey);
                            }
                        }
                    }
                    mc.releaseOutputBuffer(idx, false);
                    if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            } catch (IllegalStateException e) {
                if (encoderRunning) Log.w(TAG, "encoder drain stopped", e);
                break;
            }
        }
    }

    private void requestEncoderSyncFrame() {
        MediaCodec mc = encoder;
        if (mc != null && encoderRunning) {
            try {
                Bundle params = new Bundle();
                params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                mc.setParameters(params);
            } catch (Exception ignored) {}
        }
    }

    private void stopVideoEncoder() {
        encoderRunning = false;
        if (encoderDrainThread != null) {
            encoderDrainThread.interrupt();
            try { encoderDrainThread.join(300); } catch (InterruptedException ignored) {}
            encoderDrainThread = null;
        }
        if (encoder != null) {
            try { encoder.stop(); } catch (Exception ignored) {}
            try { encoder.release(); } catch (Exception ignored) {}
            encoder = null;
        }
        if (encoderSurface != null) {
            try { encoderSurface.release(); } catch (Exception ignored) {}
            encoderSurface = null;
        }
    }

    // ---------- JPEG frame pump ----------

    private void onJpegImage(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null) return;
            if (sender.isRunning()) {
                ByteBuffer buf = img.getPlanes()[0].getBuffer();
                int len = buf.remaining();
                if (len > 3) {
                    byte[] out = new byte[3 + len];
                    out[0] = StreamConfig.MAGIC_VIDEO;
                    out[1] = (byte) StreamConfig.CODEC_JPEG;
                    out[2] = (byte) ((facing & 0x01)
                            | ((rotationIndex() & 0x03) << 1)
                            | StreamConfig.FLAG_KEYFRAME);
                    buf.get(out, 3, len);
                    sender.offerJpeg(out);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "jpeg frame error", e);
        } finally {
            if (img != null) img.close();
        }
    }

    private void closeSessionOnly() {
        sessionGen++;
        if (session != null) {
            try { session.close(); } catch (Exception ignored) {}
            session = null;
        }
        if (reader != null) {
            reader.close();
            reader = null;
        }
        stopVideoEncoder();
    }

    private void closeCamera() {
        closeSessionOnly();
        if (camera != null) {
            camera.close();
            camera = null;
        }
        requestBuilder = null;
    }

    // ---------- Remote commands from PC + metadata ----------

    private void handleRemoteCommand(String line) {
        // Format: CMD key=value [key=value ...]
        if (!line.startsWith("CMD ")) return;
        String[] tokens = line.substring(4).trim().split("\\s+");
        boolean reopen = false;
        boolean liveUpdate = false;
        for (String tok : tokens) {
            int eq = tok.indexOf('=');
            if (eq <= 0) continue;
            String k = tok.substring(0, eq).toLowerCase(Locale.US);
            String v = tok.substring(eq + 1);
            try {
                switch (k) {
                    case "facing":
                        int nf = Integer.parseInt(v);
                        if (nf != facing) { facing = nf; reopen = true; }
                        break;
                    case "size":
                        int ns = Math.max(0, Math.min(StreamConfig.SIZES.length - 1, Integer.parseInt(v)));
                        if (ns != sizeIndex) {
                            sizeIndex = ns;
                            size = new Size(StreamConfig.SIZES[ns][0], StreamConfig.SIZES[ns][1]);
                            reopen = true;
                        }
                        break;
                    case "codec":
                        int nc = Integer.parseInt(v);
                        if (nc != requestedCodec) { requestedCodec = nc; reopen = true; }
                        break;
                    case "quality":
                        int nq = Integer.parseInt(v);
                        if (nq != qualityPreset) { qualityPreset = nq; reopen = true; }
                        break;
                    case "fps":
                        int nfps = Integer.parseInt(v);
                        if (nfps != requestedFps) { requestedFps = nfps; reopen = true; }
                        break;
                    case "ev":
                        evIndex = Integer.parseInt(v);
                        liveUpdate = true;
                        break;
                    case "zoom":
                        zoomRatio = Float.parseFloat(v);
                        liveUpdate = true;
                        break;
                    case "stab":
                        stabilization = "1".equals(v) || "true".equalsIgnoreCase(v);
                        liveUpdate = true;
                        break;
                    case "sharp":
                        sharpness = Integer.parseInt(v);
                        liveUpdate = true;
                        break;
                    case "torch":
                        torch = "1".equals(v) || "true".equalsIgnoreCase(v);
                        liveUpdate = true;
                        break;
                    case "af":
                        if ("trigger".equalsIgnoreCase(v)) {
                            triggerAutoFocus();
                        } else if ("auto".equalsIgnoreCase(v)) {
                            focusLocked = false;
                            liveUpdate = true;
                        } else if ("lock".equalsIgnoreCase(v)) {
                            focusLocked = true;
                            liveUpdate = true;
                        }
                        break;
                    case "orient":
                        orientMode = Integer.parseInt(v);
                        refreshRotation();
                        break;
                    case "idr":
                        requestEncoderSyncFrame();
                        break;
                }
            } catch (Exception ignored) {}
        }
        if (reopen) {
            openCameraAndStream();
        } else if (liveUpdate) {
            applyLiveParameters();
        }
    }

    private void pushMetaPacket() {
        String json = String.format(Locale.US,
                "{\"facing\":%d,\"sizeIndex\":%d,\"width\":%d,\"height\":%d,"
                        + "\"codec\":%d,\"quality\":%d,\"fps\":%d,\"bitrateMbps\":%d,"
                        + "\"ev\":%d,\"evMin\":%d,\"evMax\":%d,"
                        + "\"zoom\":%.2f,\"maxZoom\":%.2f,"
                        + "\"hasTorch\":%s,\"torch\":%s,\"focusLocked\":%s,"
                        + "\"stab\":%s,\"sharp\":%d,\"orient\":%d,\"rot\":%d}",
                facing, sizeIndex, captureSize.getWidth(), captureSize.getHeight(),
                activeCodec, qualityPreset, activeFps, Math.max(1, bitrateBps / 1_000_000),
                evIndex, evMin, evMax,
                zoomRatio, maxZoomRatio,
                hasTorch ? "true" : "false",
                torch ? "true" : "false",
                focusLocked ? "true" : "false",
                stabilization ? "true" : "false",
                sharpness, orientMode, rotationDegrees);
        byte[] jb = json.getBytes(StandardCharsets.UTF_8);
        byte[] pkt = new byte[1 + jb.length];
        pkt[0] = StreamConfig.MAGIC_META;
        System.arraycopy(jb, 0, pkt, 1, jb.length);
        sender.offerMeta(pkt);
    }

    private void publishStatus() {
        StreamStatus st = new StreamStatus(
                serviceRunning, connected, activeTransport, activeTarget,
                facing, sizeIndex, captureSize.getWidth(), captureSize.getHeight(),
                activeCodec, qualityPreset, activeFps,
                activeCodec == StreamConfig.CODEC_JPEG ? 0 : Math.max(1, bitrateBps / 1_000_000),
                evIndex, evMin, evMax, zoomRatio, maxZoomRatio,
                hasTorch, torch, focusLocked, stabilization, sharpness, orientMode);
        latestStatus = st;
        StatusListener l = statusListener;
        if (l != null) {
            l.onStatusChanged(st);
        }
    }
}
