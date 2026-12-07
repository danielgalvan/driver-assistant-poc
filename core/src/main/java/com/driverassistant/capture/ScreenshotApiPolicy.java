package com.driverassistant.capture;

/** Runtime API split for isolated AccessibilityService window screenshots. */
public final class ScreenshotApiPolicy {
    private ScreenshotApiPolicy() { }

    public static Mode modeForApi(int apiLevel) {
        return apiLevel >= 34 ? Mode.TARGET_UBER_WINDOW : Mode.UNSUPPORTED;
    }

    public enum Mode { UNSUPPORTED, TARGET_UBER_WINDOW }
}
