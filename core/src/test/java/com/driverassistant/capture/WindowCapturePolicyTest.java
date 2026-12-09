package com.driverassistant.capture;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public final class WindowCapturePolicyTest {
    private static final String UBER = WindowCapturePolicy.UBER_DRIVER_PACKAGE;

    @Test public void disabledMonitoringRejectsCaptureEvenForUberWindow() {
        assertEquals("monitoring_disabled", reason(false, UBER, true, true, true, UBER, false, false, 34));
    }

    @Test public void oldDisplayScreenshotApisAreUnavailable() {
        assertEquals("window_screenshot_api_unavailable", reason(true, UBER, true, true, true,
                UBER, false, false, 33));
    }

    @Test public void externalTargetWindowIsRejected() {
        assertEquals("target_window_not_uber", reason(true, "com.example.other", true, true, true,
                "com.example.other", false, false, 34));
    }

    @Test public void missingUberWindowIsRejectedEvenIfUberWasPreviouslyActive() {
        assertEquals("uber_window_not_visible", reason(true, UBER, false, true, true,
                UBER, false, false, 34));
    }

    @Test public void foregroundBankWindowCannotAuthorizeBackgroundUberWindow() {
        assertEquals("uber_not_foreground", reason(true, UBER, true, false, false,
                "com.example.bank", false, true, 34));
    }

    @Test public void overlayAloneCannotAuthorizeUberWindowScreenshot() {
        assertEquals("uber_not_foreground", reason(true, UBER, true, false, false,
                "com.example.overlay", true, false, 34));
    }

    @Test public void uberForegroundEvidenceAllowsScreenshotBeneathExternalOverlay() {
        assertNull(reason(true, UBER, true, true, false, "com.example.overlay", true, false, 34));
    }

    @Test public void activeUberRootAuthorizesVisibleTargetWindow() {
        assertNull(reason(true, UBER, true, false, false, UBER, false, false, 34));
    }

    @Test public void externalApplicationBlocksCaptureEvenIfAnOverlayIsAlsoPresent() {
        assertEquals("uber_not_foreground", reason(true, UBER, true, false, false,
                "com.example.bank", true, true, 34));
    }

    private static String reason(boolean monitoring, String targetPackage, boolean visible,
                                 boolean active, boolean focused, String activePackage,
                                 boolean overlayActive, boolean foreignAppActive, int api) {
        return WindowCapturePolicy.rejectionReason(api, monitoring, targetPackage, visible,
                active, focused, activePackage, overlayActive, foreignAppActive);
    }
}
