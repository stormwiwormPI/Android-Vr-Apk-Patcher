package com.xrpatcher.runtime;

import android.Manifest;
import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.PixelFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Size;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.Map;

/**
 * Android stereo SurfaceView + Camera2 Dual-Hand Optical Controller Tracker + NativeActivity-safe
 * touch fallback bridge injected into patched OpenXR APKs.
 *
 * Maps Left & Right real hands directly to 2 standard VR controllers (Pinch = Trigger Click,
 * no 3D hand mesh) and uses a non-focusable TYPE_APPLICATION_PANEL touch catcher so touchscreen
 * controller aiming & clicking works even when NativeActivity calls takeInputQueue(this).
 */
public final class PhoneXrOverlay {

    private static final int CAMERA_PERM_REQUEST_CODE = 0x5852;

    private static volatile boolean sAttached = false;
    private static volatile boolean sCameraRequested = false;
    private static volatile long sLastTouchTimeMs = 0L;

    private static WeakReference<Activity> sActivityRef = new WeakReference<>(null);
    private static WeakReference<SurfaceView> sSurfaceViewRef = new WeakReference<>(null);
    private static WeakReference<View> sTouchPanelRef = new WeakReference<>(null);
    private static OpticalHandTracker sHandTracker = null;

    public static native void nativeOnSurfaceChanged(Surface surface, int width, int height);
    public static native void nativeOnSurfaceDestroyed();
    public static native void nativeOnHandTouchState(
        boolean leftActive,
        float leftNormX,
        float leftNormY,
        boolean leftPinch,
        boolean rightActive,
        float rightNormX,
        float rightNormY,
        boolean rightPinch,
        float dragDeltaX,
        float dragDeltaY
    );
    public static native void nativeOnDualControllerState(
        boolean leftActive,
        float leftX,
        float leftY,
        float leftZ,
        boolean leftPinch,
        boolean leftGrip,
        boolean rightActive,
        float rightX,
        float rightY,
        float rightZ,
        boolean rightPinch,
        boolean rightGrip,
        float dragDeltaX,
        float dragDeltaY
    );

    private PhoneXrOverlay() {}

    public static void attach(final Context context) {
        if (context == null) return;
        Context cur = context;
        for (int depth = 0; depth < 6 && cur != null; depth++) {
            if (cur instanceof Activity) {
                attachToActivity((Activity) cur);
                break;
            }
            if (cur instanceof ContextWrapper) {
                Context base = ((ContextWrapper) cur).getBaseContext();
                if (base == cur) break;
                cur = base;
            } else {
                break;
            }
        }

        if (sActivityRef.get() == null) {
            Activity running = findRunningActivity();
            if (running != null) {
                attachToActivity(running);
            }
        }

        Context appCtx = context.getApplicationContext();
        if (appCtx instanceof Application) {
            final Application app = (Application) appCtx;
            app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
                    attachToActivity(activity);
                }

                @Override
                public void onActivityStarted(Activity activity) {
                    attachToActivity(activity);
                }

                @Override
                public void onActivityResumed(Activity activity) {
                    attachToActivity(activity);
                    ensureCameraHandTrackingStarted(activity);
                    requestCameraPermissionIfNeeded(activity, new Handler(Looper.getMainLooper()), 0);
                }

                @Override
                public void onActivityPaused(Activity activity) {
                    if (sActivityRef.get() == activity && sHandTracker != null) {
                        sHandTracker.stop();
                    }
                }

                @Override public void onActivityStopped(Activity activity) {}
                @Override public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

                @Override
                public void onActivityDestroyed(Activity activity) {
                    Activity curAct = sActivityRef.get();
                    if (curAct == activity) {
                        detachTouchPanel(activity);
                        if (sHandTracker != null) {
                            sHandTracker.stop();
                            sHandTracker = null;
                        }
                        sAttached = false;
                        sActivityRef = new WeakReference<>(null);
                        sSurfaceViewRef = new WeakReference<>(null);
                    }
                }
            });
        }
    }

    private static Activity findRunningActivity() {
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Method currentAt = atClass.getMethod("currentActivityThread");
            Object at = currentAt.invoke(null);
            if (at == null) return null;
            Field activitiesField = atClass.getDeclaredField("mActivities");
            activitiesField.setAccessible(true);
            Object mapObj = activitiesField.get(at);
            if (!(mapObj instanceof Map)) return null;
            Map<?, ?> activities = (Map<?, ?>) mapObj;
            Activity fallback = null;
            for (Object record : activities.values()) {
                if (record == null) continue;
                Class<?> recCls = record.getClass();
                Field actField = recCls.getDeclaredField("activity");
                actField.setAccessible(true);
                Object actObj = actField.get(record);
                if (!(actObj instanceof Activity)) continue;
                Activity act = (Activity) actObj;
                if (act.isFinishing()) continue;
                Field pausedField = recCls.getDeclaredField("paused");
                pausedField.setAccessible(true);
                if (!pausedField.getBoolean(record)) {
                    return act;
                }
                fallback = act;
            }
            return fallback;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void detachTouchPanel(Activity activity) {
        try {
            View panel = sTouchPanelRef.get();
            sTouchPanelRef = new WeakReference<>(null);
            if (panel != null && activity != null) {
                WindowManager wm = activity.getWindowManager();
                if (wm != null) wm.removeViewImmediate(panel);
            }
        } catch (Throwable ignored) {}
    }

    public static void attachToActivity(final Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        Activity prev = sActivityRef.get();
        SurfaceView prevSv = sSurfaceViewRef.get();
        if (sAttached && prev == activity && prevSv != null && prevSv.isAttachedToWindow()) {
            ensureCameraHandTrackingStarted(activity);
            requestCameraPermissionIfNeeded(activity, new Handler(Looper.getMainLooper()), 0);
            return;
        }
        sActivityRef = new WeakReference<>(activity);
        sAttached = true;

        final Handler mainHandler = new Handler(Looper.getMainLooper());
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (activity.isFinishing() || activity.isDestroyed()) return;

                    SurfaceView existingSv = sSurfaceViewRef.get();
                    if (existingSv != null && existingSv.isAttachedToWindow()) {
                        ensureCameraHandTrackingStarted(activity);
                        return;
                    }

                    try {
                        activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    } catch (Throwable ignored) {}

                    try {
                        View decor = activity.getWindow().getDecorView();
                        decor.setSystemUiVisibility(
                            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        );
                    } catch (Throwable ignored) {}

                    final SurfaceView sv = new SurfaceView(activity);
                    // setZOrderOnTop(true) renders above NativeActivity's opaque window surface.
                    // PixelFormat.OPAQUE prevents SurfaceFlinger alpha transparency glitches on Quest scenes.
                    sv.setZOrderOnTop(true);
                    sv.getHolder().setFormat(PixelFormat.OPAQUE);
                    sv.getHolder().addCallback(new SurfaceHolder.Callback() {
                        @Override
                        public void surfaceCreated(SurfaceHolder holder) {
                            Surface s = holder.getSurface();
                            if (s != null && s.isValid()) {
                                int w = sv.getWidth() > 0 ? sv.getWidth() : 1920;
                                int h = sv.getHeight() > 0 ? sv.getHeight() : 1080;
                                try {
                                    nativeOnSurfaceChanged(s, w, h);
                                } catch (Throwable ignored) {}
                            }
                        }

                        @Override
                        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                            Surface s = holder.getSurface();
                            if (s != null && s.isValid() && width > 0 && height > 0) {
                                try {
                                    nativeOnSurfaceChanged(s, width, height);
                                } catch (Throwable ignored) {}
                            }
                        }

                        @Override
                        public void surfaceDestroyed(SurfaceHolder holder) {
                            try {
                                nativeOnSurfaceDestroyed();
                            } catch (Throwable ignored) {}
                        }
                    });

                    final DualTouchControllerListener touchListener = new DualTouchControllerListener(mainHandler);
                    sv.setOnTouchListener(touchListener);

                    View content = activity.findViewById(android.R.id.content);
                    ViewGroup root = (content instanceof ViewGroup)
                        ? (ViewGroup) content
                        : (activity.getWindow().getDecorView() instanceof ViewGroup
                            ? (ViewGroup) activity.getWindow().getDecorView()
                            : null);
                    if (root != null) {
                        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        );
                        root.addView(sv, lp);
                        sSurfaceViewRef = new WeakReference<>(sv);
                    }

                    // Attach a separate non-focusable TYPE_APPLICATION_PANEL touch catcher so touches
                    // STILL work even on NativeActivity (which intercepts View touches via takeInputQueue).
                    attachTouchPanelWhenReady(activity, touchListener, mainHandler, 0);

                    // Start Camera2 hand tracking immediately if permission is granted, otherwise ask for
                    // CAMERA once the activity has window focus (never while NativeActivity/Unity is booting
                    // or while another permission dialog is showing, which would silently auto-deny it).
                    if (hasCameraPermission(activity)) {
                        ensureCameraHandTrackingStarted(activity);
                    } else {
                        requestCameraPermissionIfNeeded(activity, mainHandler, 0);
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    private static void attachTouchPanelWhenReady(
        final Activity activity,
        final View.OnTouchListener listener,
        final Handler mainHandler,
        final int attempt
    ) {
        if (attempt > 12 || activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        try {
            if (sTouchPanelRef.get() != null) return;
            View decor = activity.getWindow() != null ? activity.getWindow().getDecorView() : null;
            if (decor == null || decor.getWindowToken() == null) {
                mainHandler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        attachTouchPanelWhenReady(activity, listener, mainHandler, attempt + 1);
                    }
                }, 250L);
                return;
            }
            View touchPanel = new View(activity);
            touchPanel.setBackgroundColor(0x00000000);
            touchPanel.setOnTouchListener(listener);

            WindowManager.LayoutParams wlp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            );
            wlp.token = decor.getWindowToken();
            wlp.gravity = Gravity.FILL;

            WindowManager wm = activity.getWindowManager();
            if (wm != null) {
                wm.addView(touchPanel, wlp);
                sTouchPanelRef = new WeakReference<>(touchPanel);
            }
        } catch (Throwable ignored) {
            // Fall back silently to SurfaceView touch listener
        }
    }

    private static boolean hasCameraPermission(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        try {
            return ctx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Asks for the CAMERA runtime permission at most once per process. The request is only issued
     * while the activity is resumed and has window focus; otherwise it is retried (up to ~30s) so it
     * is not lost behind a splash screen, a game's own permission dialog or the activity start-up.
     * The result is picked up by onActivityResumed(), which starts the Camera2 tracker once granted.
     */
    private static void requestCameraPermissionIfNeeded(
        final Activity activity, final Handler handler, final int attempt
    ) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        if (hasCameraPermission(activity)) {
            ensureCameraHandTrackingStarted(activity);
            return;
        }
        if (sCameraRequested || attempt > 30) return;
        if (!activity.hasWindowFocus()) {
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    requestCameraPermissionIfNeeded(activity, handler, attempt + 1);
                }
            }, 1000L);
            return;
        }
        try {
            sCameraRequested = true;
            activity.requestPermissions(
                new String[]{Manifest.permission.CAMERA},
                CAMERA_PERM_REQUEST_CODE
            );
        } catch (Throwable ignored) {
            sCameraRequested = false;
        }
    }

    private static void ensureCameraHandTrackingStarted(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (!hasCameraPermission(activity)) return;
        try {
            if (sHandTracker == null) {
                sHandTracker = new OpticalHandTracker(activity.getApplicationContext());
            }
            sHandTracker.start();
        } catch (Throwable ignored) {}
    }

    private static void pushControllerState(
        boolean la, float lx, float ly, float lz, boolean lp, boolean lg,
        boolean ra, float rx, float ry, float rz, boolean rp, boolean rg,
        float dx, float dy
    ) {
        try {
            nativeOnDualControllerState(la, lx, ly, lz, lp, lg, ra, rx, ry, rz, rp, rg, dx, dy);
        } catch (Throwable ignored) {
            try {
                nativeOnHandTouchState(la, lx, ly, lp, ra, rx, ry, rp, dx, dy);
            } catch (Throwable ignored2) {}
        }
    }

    /**
     * Smooth Left/Right touchscreen VR controller handler:
     * - Left half aims Left Controller, Right half aims Right Controller (persists aim on release).
     * - Quick tap pulses Pinch = Trigger Click for 180ms; 2 fingers on one side or steady press > 300ms
     *   holds Trigger Click down for dragging VR windows & menus.
     */
    private static final class DualTouchControllerListener implements View.OnTouchListener {
        private final Handler mainHandler;
        private float leftX = 0f, leftY = 0f;
        private float rightX = 0f, rightY = 0f;
        private boolean leftPulse = false;
        private boolean rightPulse = false;
        private float lastSingleX = -1f, lastSingleY = -1f;
        private long downTimeMs = 0L;
        private float downX = 0f, downY = 0f;
        private boolean downWasRight = true;
        private boolean movedSignificantly = false;

        DualTouchControllerListener(Handler handler) {
            this.mainHandler = handler;
        }

        @Override
        public boolean onTouch(View v, MotionEvent ev) {
            int vw = v.getWidth();
            int vh = v.getHeight();
            if (vw <= 0 || vh <= 0) return true;

            sLastTouchTimeMs = SystemClock.uptimeMillis();
            int action = ev.getActionMasked();
            int actionIdx = ev.getActionIndex();
            int count = ev.getPointerCount();

            float dragDx = 0f, dragDy = 0f;
            if (action == MotionEvent.ACTION_DOWN && count == 1) {
                downTimeMs = sLastTouchTimeMs;
                downX = ev.getX(0);
                downY = ev.getY(0);
                downWasRight = (downX >= vw * 0.5f);
                movedSignificantly = false;
                lastSingleX = downX;
                lastSingleY = downY;
            } else if (action == MotionEvent.ACTION_MOVE && count == 1) {
                float cx = ev.getX(0);
                float cy = ev.getY(0);
                if (Math.hypot(cx - downX, cy - downY) > 28f) {
                    movedSignificantly = true;
                }
                if (lastSingleX >= 0f) {
                    dragDx = (cx - lastSingleX) / (float) vw;
                    dragDy = (cy - lastSingleY) / (float) vh;
                }
                lastSingleX = cx;
                lastSingleY = cy;
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (action == MotionEvent.ACTION_UP && !movedSignificantly && (sLastTouchTimeMs - downTimeMs) < 300L) {
                    triggerClickPulse(downWasRight);
                }
                lastSingleX = -1f;
                lastSingleY = -1f;
            }

            int leftCount = 0;
            int rightCount = 0;
            float sumLX = 0f, sumLY = 0f;
            float sumRX = 0f, sumRY = 0f;

            for (int i = 0; i < count; i++) {
                if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_CANCEL)
                    && i == actionIdx) {
                    continue;
                }
                float px = ev.getX(i);
                float py = ev.getY(i);
                float ny = 1.0f - (2.0f * (py / (float) vh));
                if (px < vw * 0.5f) {
                    leftCount++;
                    sumLX += (px / (vw * 0.5f)) * 2.0f - 1.0f;
                    sumLY += ny;
                } else {
                    rightCount++;
                    sumRX += ((px - vw * 0.5f) / (vw * 0.5f)) * 2.0f - 1.0f;
                    sumRY += ny;
                }
            }

            boolean leftActive = leftCount > 0;
            boolean rightActive = rightCount > 0;
            if (leftActive) {
                leftX = sumLX / leftCount;
                leftY = sumLY / leftCount;
            }
            if (rightActive) {
                rightX = sumRX / rightCount;
                rightY = sumRY / rightCount;
            }

            boolean holdClick = !movedSignificantly && (sLastTouchTimeMs - downTimeMs) >= 300L;
            boolean leftPinch = leftPulse || leftCount >= 2 || (leftActive && holdClick && !downWasRight);
            boolean rightPinch = rightPulse || rightCount >= 2 || (rightActive && holdClick && downWasRight);
            boolean leftGrip = leftCount >= 3;
            boolean rightGrip = rightCount >= 3;

            pushControllerState(
                leftActive, leftX, leftY, 0f, leftPinch, leftGrip,
                rightActive, rightX, rightY, 0f, rightPinch, rightGrip,
                dragDx, dragDy
            );
            return true;
        }

        private void triggerClickPulse(final boolean isRight) {
            if (isRight) rightPulse = true; else leftPulse = true;
            pushControllerState(
                !isRight, leftX, leftY, 0f, leftPulse, false,
                isRight, rightX, rightY, 0f, rightPulse, false,
                0f, 0f
            );
            mainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (isRight) rightPulse = false; else leftPulse = false;
                    pushControllerState(
                        false, leftX, leftY, 0f, leftPulse, false,
                        false, rightX, rightY, 0f, rightPulse, false,
                        0f, 0f
                    );
                }
            }, 180L);
        }
    }

    /**
     * Lightweight, zero-dependency Camera2 YUV_420_888 optical Dual-Hand Controller Tracker.
     * Detects up to 2 hands in real time, distinguishes Left vs Right hand consistently,
     * computes smooth 3D controller position (x, y, z), and detects Pinch = Trigger Click.
     */
    private static final class OpticalHandTracker {
        private static final int GRID_W = 80;
        private static final int GRID_H = 60;
        private static final int GRID_N = GRID_W * GRID_H;

        private final Context appContext;
        private HandlerThread thread;
        private Handler handler;
        private CameraDevice cameraDevice;
        private CameraCaptureSession captureSession;
        private ImageReader imageReader;
        private volatile boolean running = false;
        private boolean isFrontCamera = false;
        private int sensorOrientation = 90;

        // MediaPipe hand-landmark path (21 points / hand). Falls back to the colour tracker if unavailable.
        private HandLandmarkEngine mp = null;
        private boolean mpTried = false;
        private boolean mpWanted = false;
        private Bitmap mpBitmap = null;
        private int[] mpPixels = null;
        private boolean pinchStateL = false, pinchStateR = false;
        private boolean gripStateL = false, gripStateR = false;

        // Reusable buffers (zero GC allocation per frame)
        private final byte[] mask = new byte[GRID_N];
        private final byte[] cleanMask = new byte[GRID_N];
        private final byte[] visited = new byte[GRID_N];
        private final int[] queue = new int[GRID_N];

        // Temporal smoothing & adaptive pinch baseline per hand
        private boolean hasLeft = false, hasRight = false;
        private float smLX = -0.35f, smLY = 0f, smLZ = 0f;
        private float smRX = 0.35f, smRY = 0f, smRZ = 0f;
        private float baseFillL = 0.48f, baseFillR = 0.48f;
        private boolean pinchL = false, pinchR = false;
        private boolean gripL = false, gripR = false;
        private int missL = 0, missR = 0;

        OpticalHandTracker(Context ctx) {
            this.appContext = ctx;
        }

        synchronized void start() {
            if (running) return;
            running = true;
            try {
                thread = new HandlerThread("XrHandTracker");
                thread.start();
                handler = new Handler(thread.getLooper());
                openCamera();
            } catch (Throwable ignored) {
                stop();
            }
        }

        synchronized void stop() {
            running = false;
            try { if (captureSession != null) captureSession.close(); } catch (Throwable ignored) {}
            captureSession = null;
            try { if (cameraDevice != null) cameraDevice.close(); } catch (Throwable ignored) {}
            cameraDevice = null;
            try { if (imageReader != null) imageReader.close(); } catch (Throwable ignored) {}
            imageReader = null;
            if (mp != null) {
                try { mp.close(); } catch (Throwable ignored) {}
                mp = null;
                mpTried = false;
            }
            if (thread != null) {
                try { thread.quitSafely(); } catch (Throwable ignored) {}
                thread = null;
                handler = null;
            }
        }

        @SuppressWarnings("MissingPermission")
        private void openCamera() {
            try {
                CameraManager cm = (CameraManager) appContext.getSystemService(Context.CAMERA_SERVICE);
                if (cm == null) { stop(); return; }
                String chosenId = null;
                Size chosenSize = new Size(320, 240);

                // Prefer rear camera (user sees their hands in front of the phone/VR viewer)
                for (int pass = 0; pass < 2 && chosenId == null; pass++) {
                    int wantedFacing = (pass == 0)
                        ? CameraCharacteristics.LENS_FACING_BACK
                        : CameraCharacteristics.LENS_FACING_FRONT;
                    for (String id : cm.getCameraIdList()) {
                        CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                        Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                        if (facing == null || facing != wantedFacing) continue;
                        StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                        if (map == null) continue;
                        Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
                        if (sizes == null || sizes.length == 0) continue;
                        chosenId = id;
                        isFrontCamera = (wantedFacing == CameraCharacteristics.LENS_FACING_FRONT);
                        Integer orient = cc.get(CameraCharacteristics.SENSOR_ORIENTATION);
                        sensorOrientation = (orient != null) ? orient : 90;
                        mpWanted = isMediaPipeAvailable();
                        chosenSize = pickBestSmallSize(sizes, mpWanted ? 640 * 480 : 320 * 240);
                        break;
                    }
                }
                if (chosenId == null) { stop(); return; }

                imageReader = ImageReader.newInstance(
                    chosenSize.getWidth(), chosenSize.getHeight(), ImageFormat.YUV_420_888, 2
                );
                imageReader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                    @Override
                    public void onImageAvailable(ImageReader reader) {
                        Image img = null;
                        try {
                            img = reader.acquireLatestImage();
                            if (img != null && running) {
                                processFrame(img);
                            }
                        } catch (Throwable ignored) {
                        } finally {
                            if (img != null) {
                                try { img.close(); } catch (Throwable ignored) {}
                            }
                        }
                    }
                }, handler);

                cm.openCamera(chosenId, new CameraDevice.StateCallback() {
                    @Override
                    public void onOpened(CameraDevice camera) {
                        if (!running) {
                            try { camera.close(); } catch (Throwable ignored) {}
                            return;
                        }
                        cameraDevice = camera;
                        createSession();
                    }

                    @Override
                    public void onDisconnected(CameraDevice camera) {
                        stop();
                    }

                    @Override
                    public void onError(CameraDevice camera, int error) {
                        stop();
                    }
                }, handler);
            } catch (Throwable ignored) {
                stop();
            }
        }

        private void createSession() {
            try {
                if (cameraDevice == null || imageReader == null) return;
                final Surface surf = imageReader.getSurface();
                cameraDevice.createCaptureSession(
                    Collections.singletonList(surf),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession session) {
                            if (!running || cameraDevice == null) return;
                            captureSession = session;
                            try {
                                CaptureRequest.Builder req = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                req.addTarget(surf);
                                req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                                req.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                                session.setRepeatingRequest(req.build(), null, handler);
                            } catch (Throwable ignored) {}
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession session) {
                            stop();
                        }
                    },
                    handler
                );
            } catch (Throwable ignored) {
                stop();
            }
        }

        private static boolean isMediaPipeAvailable() {
            try {
                Class.forName("com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker");
                return true;
            } catch (Throwable t) {
                return false;
            }
        }

        private static Size pickBestSmallSize(Size[] sizes, int targetArea) {
            Size best = sizes[0];
            int bestScore = Integer.MAX_VALUE;
            for (Size s : sizes) {
                int w = s.getWidth();
                int h = s.getHeight();
                if (w < 160 || h < 120) continue;
                int area = w * h;
                int score = Math.abs(area - targetArea);
                if (score < bestScore) {
                    bestScore = score;
                    best = s;
                }
            }
            return best;
        }

        private void processFrame(Image img) {
            // If user just touched the screen, yield briefly to touchscreen controller input
            if (SystemClock.uptimeMillis() - sLastTouchTimeMs < 1400L) return;

            Image.Plane[] planes = img.getPlanes();
            if (planes == null || planes.length < 3) return;
            int w = img.getWidth();
            int h = img.getHeight();
            if (w <= 0 || h <= 0) return;

            if (mpWanted && !mpTried) {
                mpTried = true;
                try { mp = HandLandmarkEngine.tryCreate(appContext); } catch (Throwable ignored) { mp = null; }
            }
            if (mp != null) {
                try {
                    processFrameMediaPipe(img, planes, w, h);
                    return;
                } catch (Throwable ignored) {
                    // fall through to the colour tracker for this frame
                }
            }

            ByteBuffer yBuf = planes[0].getBuffer();
            ByteBuffer uBuf = planes[1].getBuffer();
            ByteBuffer vBuf = planes[2].getBuffer();
            int yRowStride = planes[0].getRowStride();
            int yPixStride = planes[0].getPixelStride();
            int uRowStride = planes[1].getRowStride();
            int uPixStride = planes[1].getPixelStride();
            int vRowStride = planes[2].getRowStride();
            int vPixStride = planes[2].getPixelStride();
            int yCap = yBuf.capacity();
            int uCap = uBuf.capacity();
            int vCap = vBuf.capacity();

            // 1. Subsample YUV_420_888 onto 80x60 grid & classify skin-tone pixels
            for (int gy = 0; gy < GRID_H; gy++) {
                int py = (gy * h) / GRID_H;
                int cy = py >> 1;
                int yRow = py * yRowStride;
                int uRow = cy * uRowStride;
                int vRow = cy * vRowStride;
                int rowOff = gy * GRID_W;
                for (int gx = 0; gx < GRID_W; gx++) {
                    int px = (gx * w) / GRID_W;
                    int cx = px >> 1;
                    int yi = yRow + px * yPixStride;
                    int ui = uRow + cx * uPixStride;
                    int vi = vRow + cx * vPixStride;
                    byte isSkin = 0;
                    if (yi < yCap && ui < uCap && vi < vCap) {
                        int yVal = yBuf.get(yi) & 0xFF;
                        int cb = uBuf.get(ui) & 0xFF;
                        int cr = vBuf.get(vi) & 0xFF;
                        if (yVal >= 40 && yVal <= 245 &&
                            cb >= 76 && cb <= 130 &&
                            cr >= 132 && cr <= 182 &&
                            (cr - cb) >= 14) {
                            isSkin = 1;
                        }
                    }
                    mask[rowOff + gx] = isSkin;
                }
            }

            // 2. Fast 3x3 majority filter to remove isolated noise specks
            for (int gy = 1; gy < GRID_H - 1; gy++) {
                int row = gy * GRID_W;
                for (int gx = 1; gx < GRID_W - 1; gx++) {
                    int idx = row + gx;
                    int sum = mask[idx - GRID_W - 1] + mask[idx - GRID_W] + mask[idx - GRID_W + 1]
                        + mask[idx - 1] + mask[idx] + mask[idx + 1]
                        + mask[idx + GRID_W - 1] + mask[idx + GRID_W] + mask[idx + GRID_W + 1];
                    cleanMask[idx] = (sum >= 5) ? (byte) 1 : (byte) 0;
                }
            }

            // 3. Connected-components BFS to find up to 2 largest hand blobs
            for (int i = 0; i < GRID_N; i++) visited[i] = 0;
            int b1Area = 0; float b1Cx = 0f, b1Cy = 0f, b1Fill = 0f;
            int b2Area = 0; float b2Cx = 0f, b2Cy = 0f, b2Fill = 0f;

            for (int sy = 1; sy < GRID_H - 1; sy++) {
                for (int sx = 1; sx < GRID_W - 1; sx++) {
                    int start = sy * GRID_W + sx;
                    if (cleanMask[start] == 0 || visited[start] != 0) continue;

                    int head = 0, tail = 0;
                    queue[tail++] = start;
                    visited[start] = 1;

                    int area = 0;
                    int sumX = 0, sumY = 0;
                    int minX = sx, maxX = sx, minY = sy, maxY = sy;

                    while (head < tail) {
                        int cur = queue[head++];
                        int cx = cur % GRID_W;
                        int cy = cur / GRID_W;
                        area++;
                        sumX += cx;
                        sumY += cy;
                        if (cx < minX) minX = cx;
                        if (cx > maxX) maxX = cx;
                        if (cy < minY) minY = cy;
                        if (cy > maxY) maxY = cy;

                        if (cx > 1) {
                            int n = cur - 1;
                            if (cleanMask[n] != 0 && visited[n] == 0) { visited[n] = 1; queue[tail++] = n; }
                        }
                        if (cx < GRID_W - 2) {
                            int n = cur + 1;
                            if (cleanMask[n] != 0 && visited[n] == 0) { visited[n] = 1; queue[tail++] = n; }
                        }
                        if (cy > 1) {
                            int n = cur - GRID_W;
                            if (cleanMask[n] != 0 && visited[n] == 0) { visited[n] = 1; queue[tail++] = n; }
                        }
                        if (cy < GRID_H - 2) {
                            int n = cur + GRID_W;
                            if (cleanMask[n] != 0 && visited[n] == 0) { visited[n] = 1; queue[tail++] = n; }
                        }
                    }

                    // Filter out tiny noise (< 35px) and giant warm-colored background walls (> 2100px)
                    if (area < 35 || area > 2100) continue;
                    int bw = Math.max(1, maxX - minX + 1);
                    int bh = Math.max(1, maxY - minY + 1);
                    float fill = (float) area / (float) (bw * bh);
                    float normX = ((float) sumX / (float) area) / (float) GRID_W;
                    float normY = ((float) sumY / (float) area) / (float) GRID_H;

                    if (area > b1Area) {
                        b2Area = b1Area; b2Cx = b1Cx; b2Cy = b1Cy; b2Fill = b1Fill;
                        b1Area = area; b1Cx = normX; b1Cy = normY; b1Fill = fill;
                    } else if (area > b2Area) {
                        b2Area = area; b2Cx = normX; b2Cy = normY; b2Fill = fill;
                    }
                }
            }

            // Convert raw sensor normalized (0..1) into screen-space (-1..+1) X right, Y up
            boolean foundL = false, foundR = false;
            float rawLX = 0f, rawLY = 0f, rawLZ = 0f, fillL = 0.5f;
            float rawRX = 0f, rawRY = 0f, rawRZ = 0f, fillR = 0.5f;

            if (b1Area > 0 && b2Area > 0) {
                float u1 = mapX(b1Cx, b1Cy);
                float v1 = mapY(b1Cx, b1Cy);
                float z1 = mapZ(b1Area);
                float u2 = mapX(b2Cx, b2Cy);
                float v2 = mapY(b2Cx, b2Cy);
                float z2 = mapZ(b2Area);

                // Leftmost blob = Left Hand Controller, Rightmost blob = Right Hand Controller
                if (u1 <= u2) {
                    foundL = true; rawLX = u1; rawLY = v1; rawLZ = z1; fillL = b1Fill;
                    foundR = true; rawRX = u2; rawRY = v2; rawRZ = z2; fillR = b2Fill;
                } else {
                    foundL = true; rawLX = u2; rawLY = v2; rawLZ = z2; fillL = b2Fill;
                    foundR = true; rawRX = u1; rawRY = v1; rawRZ = z1; fillR = b1Fill;
                }
            } else if (b1Area > 0) {
                float u1 = mapX(b1Cx, b1Cy);
                float v1 = mapY(b1Cx, b1Cy);
                float z1 = mapZ(b1Area);

                boolean assignRight;
                if (hasLeft && !hasRight && Math.abs(u1 - smLX) < 0.45f) {
                    assignRight = false;
                } else if (hasRight && !hasLeft && Math.abs(u1 - smRX) < 0.45f) {
                    assignRight = true;
                } else {
                    assignRight = (u1 >= 0f);
                }
                if (assignRight) {
                    foundR = true; rawRX = u1; rawRY = v1; rawRZ = z1; fillR = b1Fill;
                } else {
                    foundL = true; rawLX = u1; rawLY = v1; rawLZ = z1; fillL = b1Fill;
                }
            }

            // 4. Smooth EMA pose + adaptive Pinch (= Trigger Click) & Grip detection
            final float alpha = 0.36f;
            if (foundL) {
                missL = 0;
                if (!hasLeft) {
                    smLX = rawLX; smLY = rawLY; smLZ = rawLZ;
                    baseFillL = Math.min(0.56f, Math.max(0.36f, fillL));
                    hasLeft = true;
                } else {
                    smLX += (rawLX - smLX) * alpha;
                    smLY += (rawLY - smLY) * alpha;
                    smLZ += (rawLZ - smLZ) * alpha;
                }
                if (fillL < baseFillL) {
                    baseFillL += (fillL - baseFillL) * 0.12f;
                } else if (!pinchL) {
                    baseFillL += (fillL - baseFillL) * 0.015f;
                }
                float deltaL = fillL - baseFillL;
                pinchL = pinchL ? (deltaL > 0.045f || fillL > 0.64f) : (deltaL > 0.085f || fillL > 0.68f);
                gripL = (deltaL > 0.14f || fillL > 0.76f);
            } else {
                missL++;
                if (missL > 6) {
                    pinchL = false;
                    gripL = false;
                    if (missL > 20) hasLeft = false;
                }
            }

            if (foundR) {
                missR = 0;
                if (!hasRight) {
                    smRX = rawRX; smRY = rawRY; smRZ = rawRZ;
                    baseFillR = Math.min(0.56f, Math.max(0.36f, fillR));
                    hasRight = true;
                } else {
                    smRX += (rawRX - smRX) * alpha;
                    smRY += (rawRY - smRY) * alpha;
                    smRZ += (rawRZ - smRZ) * alpha;
                }
                if (fillR < baseFillR) {
                    baseFillR += (fillR - baseFillR) * 0.12f;
                } else if (!pinchR) {
                    baseFillR += (fillR - baseFillR) * 0.015f;
                }
                float deltaR = fillR - baseFillR;
                pinchR = pinchR ? (deltaR > 0.045f || fillR > 0.64f) : (deltaR > 0.085f || fillR > 0.68f);
                gripR = (deltaR > 0.14f || fillR > 0.76f);
            } else {
                missR++;
                if (missR > 6) {
                    pinchR = false;
                    gripR = false;
                    if (missR > 20) hasRight = false;
                }
            }

            if (foundL || foundR || missL <= 8 || missR <= 8) {
                pushControllerState(
                    foundL, smLX, smLY, smLZ, pinchL, gripL,
                    foundR, smRX, smRY, smRZ, pinchR, gripR,
                    0f, 0f
                );
            }
        }

        private int displayRotation() {
            try {
                WindowManager wm = (WindowManager) appContext.getSystemService(Context.WINDOW_SERVICE);
                return wm.getDefaultDisplay().getRotation();
            } catch (Throwable t) {
                return Surface.ROTATION_90;
            }
        }

        private static float dist(HandLandmarkEngine.Hand hd, int a, int b, float w, float h) {
            float dx = (hd.x[a] - hd.x[b]) * w;
            float dy = (hd.y[a] - hd.y[b]) * h;
            return (float) Math.sqrt(dx * dx + dy * dy);
        }

        /** YUV_420_888 -> upright ARGB bitmap (landscape: sensor image is upright, or 180deg for reverse landscape). */
        private Bitmap yuvToBitmap(Image.Plane[] planes, int w, int h, boolean rotate180) {
            if (mpBitmap == null || mpBitmap.getWidth() != w || mpBitmap.getHeight() != h) {
                mpBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                mpPixels = new int[w * h];
            }
            ByteBuffer yBuf = planes[0].getBuffer();
            ByteBuffer uBuf = planes[1].getBuffer();
            ByteBuffer vBuf = planes[2].getBuffer();
            int yRs = planes[0].getRowStride(), yPs = planes[0].getPixelStride();
            int uRs = planes[1].getRowStride(), uPs = planes[1].getPixelStride();
            int vRs = planes[2].getRowStride(), vPs = planes[2].getPixelStride();
            int yCap = yBuf.capacity(), uCap = uBuf.capacity(), vCap = vBuf.capacity();
            for (int y = 0; y < h; y++) {
                int yRow = y * yRs;
                int uRow = (y >> 1) * uRs;
                int vRow = (y >> 1) * vRs;
                int dstRow = (rotate180 ? (h - 1 - y) : y) * w;
                for (int x = 0; x < w; x++) {
                    int yi = yRow + x * yPs;
                    int ui = uRow + (x >> 1) * uPs;
                    int vi = vRow + (x >> 1) * vPs;
                    int yy = 0, cb = 128, cr = 128;
                    if (yi < yCap) yy = yBuf.get(yi) & 0xFF;
                    if (ui < uCap) cb = (uBuf.get(ui) & 0xFF) - 128;
                    if (vi < vCap) cr = (vBuf.get(vi) & 0xFF) - 128;
                    int r = yy + ((91881 * cr) >> 16);
                    int g = yy - ((22554 * cb + 46802 * cr) >> 16);
                    int b = yy + ((116130 * cb) >> 16);
                    r = r < 0 ? 0 : (r > 255 ? 255 : r);
                    g = g < 0 ? 0 : (g > 255 ? 255 : g);
                    b = b < 0 ? 0 : (b > 255 ? 255 : b);
                    int dx = rotate180 ? (w - 1 - x) : x;
                    mpPixels[dstRow + dx] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }
            mpBitmap.setPixels(mpPixels, 0, w, 0, 0, w, h);
            return mpBitmap;
        }

        /**
         * Real hand tracking: 21 landmarks per hand from MediaPipe.
         *  - Controller position = palm centre (wrist + 4 knuckles), depth from apparent hand size.
         *  - Pinch (thumb tip touching index tip) = Trigger Click, with hysteresis so it does not flicker.
         *  - Grip = fist, or thumb touching the middle finger.
         */
        private void processFrameMediaPipe(Image img, Image.Plane[] planes, int w, int h) {
            boolean rotate180 = (displayRotation() == Surface.ROTATION_270);
            Bitmap bmp = yuvToBitmap(planes, w, h, rotate180);
            java.util.List<HandLandmarkEngine.Hand> hands = mp.detect(bmp);

            boolean foundL = false, foundR = false;
            float lx = 0, ly = 0, lz = 0, rx = 0, ry = 0, rz = 0;
            float lPinchRatio = 1f, rPinchRatio = 1f, lMidRatio = 1f, rMidRatio = 1f, lFist = 2f, rFist = 2f;

            // Decide which detected hand is Left / Right.
            int n = Math.min(2, hands.size());
            int leftIdx = -1, rightIdx = -1;
            float[] cx = new float[2];
            for (int i = 0; i < n; i++) {
                HandLandmarkEngine.Hand hd = hands.get(i);
                float px = (hd.x[0] + hd.x[5] + hd.x[9] + hd.x[13] + hd.x[17]) / 5f;
                cx[i] = isFrontCamera ? 1f - px : px; // image-space x as seen by the wearer
            }
            if (n == 2) {
                if (cx[0] <= cx[1]) { leftIdx = 0; rightIdx = 1; } else { leftIdx = 1; rightIdx = 0; }
            } else if (n == 1) {
                // MediaPipe assumes a mirrored image; ours is not, so its label is swapped.
                String label = hands.get(0).label;
                boolean labelSaysRight = "Left".equalsIgnoreCase(label);
                boolean useLabel = !label.isEmpty() && hands.get(0).score >= 0.6f;
                boolean isRight;
                if (hasLeft && !hasRight && Math.abs((cx[0] * 2f - 1f) - smLX) < 0.45f) isRight = false;
                else if (hasRight && !hasLeft && Math.abs((cx[0] * 2f - 1f) - smRX) < 0.45f) isRight = true;
                else isRight = useLabel ? labelSaysRight : (cx[0] >= 0.5f);
                if (isRight) rightIdx = 0; else leftIdx = 0;
            }

            for (int side = 0; side < 2; side++) {
                int idx = (side == 0) ? leftIdx : rightIdx;
                if (idx < 0) continue;
                HandLandmarkEngine.Hand hd = hands.get(idx);
                float palmX = (hd.x[0] + hd.x[5] + hd.x[9] + hd.x[13] + hd.x[17]) / 5f;
                float palmY = (hd.y[0] + hd.y[5] + hd.y[9] + hd.y[13] + hd.y[17]) / 5f;
                if (isFrontCamera) palmX = 1f - palmX;
                float sx = Math.max(-1f, Math.min(1f, palmX * 2f - 1f));
                float sy = Math.max(-1f, Math.min(1f, 1f - palmY * 2f));
                float size = Math.max(1f, dist(hd, 0, 9, w, h)); // wrist -> middle knuckle
                float sz = Math.max(-1f, Math.min(1f, (size / (float) h - 0.17f) * 5f));
                float pinch = dist(hd, 4, 8, w, h) / size;   // thumb tip <-> index tip
                float mid = dist(hd, 4, 12, w, h) / size;    // thumb tip <-> middle tip
                float fist = (dist(hd, 8, 0, w, h) + dist(hd, 12, 0, w, h)
                    + dist(hd, 16, 0, w, h) + dist(hd, 20, 0, w, h)) / (4f * size);
                if (side == 0) {
                    foundL = true; lx = sx; ly = sy; lz = sz; lPinchRatio = pinch; lMidRatio = mid; lFist = fist;
                } else {
                    foundR = true; rx = sx; ry = sy; rz = sz; rPinchRatio = pinch; rMidRatio = mid; rFist = fist;
                }
            }

            final float alpha = 0.55f;
            if (foundL) {
                missL = 0;
                if (!hasLeft) { smLX = lx; smLY = ly; smLZ = lz; hasLeft = true; }
                else { smLX += (lx - smLX) * alpha; smLY += (ly - smLY) * alpha; smLZ += (lz - smLZ) * alpha; }
                // Hysteresis: close below 0.30, release above 0.45 (ratio of thumb-index gap to hand size)
                pinchStateL = pinchStateL ? (lPinchRatio < 0.45f) : (lPinchRatio < 0.30f);
                boolean midPinch = lMidRatio < 0.32f && lPinchRatio > 0.5f;
                gripStateL = gripStateL ? (lFist < 1.40f || midPinch) : (lFist < 1.25f || midPinch);
                pinchL = pinchStateL && !gripStateL;
                gripL = gripStateL;
            } else {
                missL++;
                if (missL > 5) { pinchL = false; gripL = false; pinchStateL = false; gripStateL = false; if (missL > 20) hasLeft = false; }
            }
            if (foundR) {
                missR = 0;
                if (!hasRight) { smRX = rx; smRY = ry; smRZ = rz; hasRight = true; }
                else { smRX += (rx - smRX) * alpha; smRY += (ry - smRY) * alpha; smRZ += (rz - smRZ) * alpha; }
                pinchStateR = pinchStateR ? (rPinchRatio < 0.45f) : (rPinchRatio < 0.30f);
                boolean midPinch = rMidRatio < 0.32f && rPinchRatio > 0.5f;
                gripStateR = gripStateR ? (rFist < 1.40f || midPinch) : (rFist < 1.25f || midPinch);
                pinchR = pinchStateR && !gripStateR;
                gripR = gripStateR;
            } else {
                missR++;
                if (missR > 5) { pinchR = false; gripR = false; pinchStateR = false; gripStateR = false; if (missR > 20) hasRight = false; }
            }

            if (foundL || foundR || missL <= 8 || missR <= 8) {
                pushControllerState(
                    foundL, smLX, smLY, smLZ, pinchL, gripL,
                    foundR, smRX, smRY, smRZ, pinchR, gripR,
                    0f, 0f
                );
            }
        }

        private float mapX(float cx, float cy) {
            // Landscape-left camera sensor mapping (standard VR phone orientation)
            float u = (sensorOrientation == 270) ? (1.0f - cx) : cx;
            if (isFrontCamera) u = 1.0f - u;
            return Math.max(-1.0f, Math.min(1.0f, (u * 2.0f) - 1.0f));
        }

        private float mapY(float cx, float cy) {
            float v = (sensorOrientation == 270) ? cy : (1.0f - cy);
            return Math.max(-1.0f, Math.min(1.0f, (v * 2.0f) - 1.0f));
        }

        private static float mapZ(int area) {
            float frac = (float) Math.sqrt((double) area / (double) GRID_N);
            // Larger hand silhouette = closer to face (+z), smaller = reaching forward (-z)
            float z = (frac - 0.28f) * 3.0f;
            return Math.max(-1.0f, Math.min(1.0f, z));
        }
    }
}
