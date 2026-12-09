package com.driverassistant.capture;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityService.ScreenshotResult;
import android.annotation.SuppressLint;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import com.driverassistant.diagnostics.AsyncOperationGate;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/** Official AccessibilityService screenshot source. It never reads text from foreign windows. */
public final class ScreenshotOfferCaptureSource implements OfferCaptureSource, AutoCloseable {
    private static final long MIN_INTERVAL_MILLIS = 700;
    private final AccessibilityService service;
    private final String uberPackage;
    private final Executor callbackExecutor;
    private final BooleanSupplier captureAuthorized;
    private final AsyncOperationGate operationGate = new AsyncOperationGate();
    private volatile long lastRequestAt;
    private volatile boolean closed;

    public ScreenshotOfferCaptureSource(AccessibilityService service, String uberPackage, Executor callbackExecutor,
                                        BooleanSupplier captureAuthorized) {
        this.service = service;
        this.uberPackage = uberPackage;
        this.callbackExecutor = callbackExecutor;
        this.captureAuthorized = captureAuthorized;
    }

    @Override public String sourceId() { return "screenshot_ocr"; }

    // Screenshot API references are reached only after policy confirms API 34+ window capture.
    @SuppressLint("NewApi")
    public void capture(int windowId, String trigger, Callback callback) {
        long requestedAt = SystemClock.elapsedRealtime();
        if (closed) { dispatch(callback, Capture.failure("source_closed", 0, windowId)); return; }
        ScreenshotApiPolicy.Mode apiMode = ScreenshotApiPolicy.modeForApi(Build.VERSION.SDK_INT);
        if (apiMode == ScreenshotApiPolicy.Mode.UNSUPPORTED) {
            dispatch(callback, Capture.failure("window_screenshot_api_unavailable", 0, windowId));
            return;
        }
        if (!captureAuthorized.getAsBoolean()) {
            dispatch(callback, Capture.failure("monitoring_disabled", 0, windowId));
            return;
        }
        long previous = lastRequestAt;
        if (previous != 0 && requestedAt - previous < MIN_INTERVAL_MILLIS) {
            dispatch(callback, Capture.failure("rate_limited", 0, windowId));
            return;
        }
        long requestId = operationGate.begin(requestedAt);
        if (requestId == 0) {
            dispatch(callback, Capture.failure("capture_already_in_flight", 0, windowId));
            return;
        }
        lastRequestAt = requestedAt;
        long captureStarted = SystemClock.elapsedRealtime();
        WindowContext context = inspectWindow(windowId);
        if (context.reason != null) {
            finish(requestId, callback, Capture.failure(context.reason, elapsed(captureStarted), windowId));
            return;
        }
        try {
            AccessibilityService.TakeScreenshotCallback resultCallback = new AccessibilityService.TakeScreenshotCallback() {
                @Override public void onSuccess(ScreenshotResult result) {
                    callbackExecutor.execute(() -> handleSuccess(result, context, trigger,
                            requestId, captureStarted, windowId, callback));
                }

                @Override public void onFailure(int errorCode) {
                    callbackExecutor.execute(() -> finish(requestId, callback, Capture.failure(
                            screenshotError(errorCode), elapsed(captureStarted), windowId)));
                }
            };
            if (!captureAuthorized.getAsBoolean() || !operationGate.isCurrent(requestId)) {
                finish(requestId, callback, Capture.failure("capture_invalidated", elapsed(captureStarted),
                        windowId));
                return;
            }
            service.takeScreenshotOfWindow(windowId, callbackExecutor, resultCallback);
        } catch (RuntimeException exception) {
            finish(requestId, callback, Capture.failure(exception.getClass().getSimpleName(), elapsed(captureStarted),
                    windowId));
        }
    }

    // This callback is supplied only by the guarded API 30+ screenshot calls above.
    @SuppressLint("NewApi")
    private void handleSuccess(ScreenshotResult result, WindowContext before, String trigger, long requestId,
                               long startedAt, int windowId, Callback callback) {
        Bitmap hardwareBitmap = null;
        Bitmap softwareBitmap = null;
        HardwareBuffer buffer = null;
        try {
            buffer = result.getHardwareBuffer();
            if (closed || !operationGate.isCurrent(requestId)) {
                finish(requestId, callback, Capture.failure("capture_invalidated", elapsed(startedAt), windowId));
                return;
            }
            WindowContext after = inspectWindow(windowId);
            if (after.reason != null) {
                finish(requestId, callback, Capture.failure("context_changed_" + after.reason, elapsed(startedAt), windowId));
                return;
            }
            ColorSpace colorSpace = result.getColorSpace();
            if (colorSpace == null) colorSpace = ColorSpace.get(ColorSpace.Named.SRGB);
            hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, colorSpace);
            if (hardwareBitmap == null) {
                finish(requestId, callback, Capture.failure("hardware_buffer_unavailable", elapsed(startedAt), windowId));
                return;
            }
            softwareBitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false);
            if (softwareBitmap == null) {
                finish(requestId, callback, Capture.failure("software_copy_unavailable", elapsed(startedAt), windowId));
                return;
            }
            Bitmap isolated = softwareBitmap;
            softwareBitmap = null;
            Capture capture = Capture.success(isolated, elapsed(startedAt), windowId,
                    trigger == null ? "window_change" : trigger, before.foreignWindowCount);
            finish(requestId, callback, capture);
        } catch (RuntimeException exception) {
            finish(requestId, callback, Capture.failure(exception.getClass().getSimpleName(), elapsed(startedAt),
                    windowId));
        } finally {
            if (softwareBitmap != null && !softwareBitmap.isRecycled()) softwareBitmap.recycle();
            if (hardwareBitmap != null && !hardwareBitmap.isRecycled()) hardwareBitmap.recycle();
            if (buffer != null) buffer.close();
        }
    }

    private WindowContext inspectWindow(int requestedWindowId) {
        boolean uberFound = false;
        Rect targetBounds = new Rect();
        boolean targetActive = false;
        boolean targetFocused = false;
        boolean externalOverlayActive = false;
        boolean foreignApplicationActive = false;
        int foreignWindows = 0;
        try {
            List<AccessibilityWindowInfo> windows = service.getWindows();
            if (windows == null) return WindowContext.rejected("window_list_unavailable");
            try {
                for (AccessibilityWindowInfo window : windows) {
                    if (window == null) continue;
                    AccessibilityNodeInfo root = null;
                    String packageName = null;
                    try {
                        root = window.getRoot();
                        if (root != null && root.getPackageName() != null) packageName = root.getPackageName().toString();
                    } finally {
                        if (root != null) root.recycle();
                    }
                    if (uberPackage.equals(packageName) && window.getId() == requestedWindowId) {
                        uberFound = true;
                        Rect bounds = new Rect();
                        window.getBoundsInScreen(bounds);
                        targetBounds.set(bounds);
                        targetActive = window.isActive();
                        targetFocused = window.isFocused();
                    } else if (!uberPackage.equals(packageName)) {
                        foreignWindows++;
                        boolean active = window.isActive() || window.isFocused();
                        if (active && window.getType() == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                            externalOverlayActive = true;
                        }
                        if (active && window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                            foreignApplicationActive = true;
                        }
                    }
                }
            } finally {
                for (AccessibilityWindowInfo window : windows) if (window != null) window.recycle();
            }
        } catch (RuntimeException exception) {
            return WindowContext.rejected("window_inspection_" + exception.getClass().getSimpleName());
        }
        String activePackage = activeRootPackage();
        String targetPackage = uberFound ? uberPackage : "unknown";
        String rejection = WindowCapturePolicy.rejectionReason(Build.VERSION.SDK_INT,
                captureAuthorized.getAsBoolean(), targetPackage, uberFound && !targetBounds.isEmpty(),
                targetActive, targetFocused, activePackage, externalOverlayActive, foreignApplicationActive);
        return rejection == null ? new WindowContext(null, foreignWindows)
                : WindowContext.rejected(rejection);
    }

    private String activeRootPackage() {
        AccessibilityNodeInfo root = null;
        try {
            root = service.getRootInActiveWindow();
            return root == null || root.getPackageName() == null ? null : root.getPackageName().toString();
        } catch (RuntimeException ignored) {
            return null;
        } finally {
            if (root != null) root.recycle();
        }
    }

    private void finish(long requestId, Callback callback, Capture capture) {
        if (!operationGate.complete(requestId)) {
            if (capture != null && capture.bitmap != null && !capture.bitmap.isRecycled()) capture.bitmap.recycle();
            return;
        }
        dispatch(callback, capture);
    }

    private void dispatch(Callback callback, Capture capture) {
        if (callback == null) { if (capture.bitmap != null) capture.bitmap.recycle(); return; }
        callbackExecutor.execute(() -> callback.onComplete(capture));
    }

    private static long elapsed(long startedAt) { return Math.max(0, SystemClock.elapsedRealtime() - startedAt); }

    private static String screenshotError(int code) {
        if (Build.VERSION.SDK_INT >= 30) {
            if (code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) return "android_screenshot_rate_limited";
            if (code == AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS) return "no_accessibility_screenshot_capability";
            if (code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR) return "android_screenshot_internal_error";
        }
        if (Build.VERSION.SDK_INT >= 34) {
            if (code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW) return "invalid_window";
            if (code == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) return "secure_window";
        }
        return "android_screenshot_error_" + code;
    }

    public void cancelPending() {
        operationGate.cancel();
    }

    /** Releases a capture whose platform callback did not arrive before the watchdog deadline. */
    public boolean expirePending(long nowElapsed, long timeoutMillis) {
        return operationGate.expire(nowElapsed, timeoutMillis);
    }

    public boolean isInFlight() { return operationGate.inFlight(); }
    public long inFlightStartedAt() { return operationGate.startedAtMillis(); }

    /** Rechecks package ownership and foreground safety after the OCR task has completed. */
    public boolean stillValid(int windowId) {
        return inspectWindow(windowId).reason == null;
    }

    @Override public void close() {
        closed = true;
        cancelPending();
    }

    public interface Callback { void onComplete(Capture capture); }

    public static final class Capture {
        public final Bitmap bitmap;
        public final String failureReason;
        public final long captureMillis;
        public final int windowId;
        public final String trigger;
        public final int foreignWindowCount;

        private Capture(Bitmap bitmap, String failureReason, long captureMillis, int windowId,
                        String trigger, int foreignWindowCount) {
            this.bitmap = bitmap; this.failureReason = failureReason; this.captureMillis = captureMillis;
            this.windowId = windowId;
            this.trigger = trigger; this.foreignWindowCount = foreignWindowCount;
        }
        static Capture success(Bitmap bitmap, long millis, int id, String trigger, int foreignCount) {
            return new Capture(bitmap, null, millis, id, trigger, foreignCount);
        }
        static Capture failure(String reason, long millis, int id) {
            return new Capture(null, reason, millis, id, null, 0);
        }
        public boolean succeeded() { return bitmap != null && failureReason == null; }
    }

    private static final class WindowContext {
        final String reason;
        final int foreignWindowCount;
        WindowContext(String reason, int foreignCount) {
            this.reason = reason; foreignWindowCount = foreignCount;
        }
        static WindowContext rejected(String reason) { return new WindowContext(reason, 0); }
    }
}
