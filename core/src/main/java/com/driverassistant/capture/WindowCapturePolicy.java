package com.driverassistant.capture;

/** Pure authorization checks for visual capture of Uber-owned windows. */
public final class WindowCapturePolicy {
    public static final String UBER_DRIVER_PACKAGE = "com.ubercab.driver";

    private WindowCapturePolicy() { }

    /** Returns null only when an API 34+ Uber window is visibly in the authorized foreground context. */
    public static String rejectionReason(int apiLevel, boolean monitoringEnabled,
                                         String targetWindowPackage, boolean targetWindowVisible,
                                         boolean targetWindowActive, boolean targetWindowFocused,
                                         String activeRootPackage, boolean externalOverlayActive,
                                         boolean foreignApplicationActive) {
        if (!monitoringEnabled) return "monitoring_disabled";
        if (ScreenshotApiPolicy.modeForApi(apiLevel) != ScreenshotApiPolicy.Mode.TARGET_UBER_WINDOW) {
            return "window_screenshot_api_unavailable";
        }
        if (!UBER_DRIVER_PACKAGE.equals(targetWindowPackage)) return "target_window_not_uber";
        if (!targetWindowVisible) return "uber_window_not_visible";
        if (foreignApplicationActive) return "uber_not_foreground";
        boolean uberOwnsForeground = UBER_DRIVER_PACKAGE.equals(activeRootPackage)
                || targetWindowActive || targetWindowFocused || externalOverlayActive;
        return uberOwnsForeground ? null : "uber_not_foreground";
    }
}
