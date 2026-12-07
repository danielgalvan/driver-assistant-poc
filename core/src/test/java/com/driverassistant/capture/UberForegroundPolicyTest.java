package com.driverassistant.capture;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class UberForegroundPolicyTest {
    @Test public void appMustHaveAVisibleUberWindow() {
        assertFalse(UberForegroundPolicy.isAuthorized(false, true, true, true, false, false));
    }

    @Test public void uberForegroundIsAuthorized() {
        assertTrue(UberForegroundPolicy.isAuthorized(true, true, false, false, false, false));
        assertTrue(UberForegroundPolicy.isAuthorized(true, false, true, false, false, false));
        assertTrue(UberForegroundPolicy.isAuthorized(true, false, false, true, false, false));
    }

    @Test public void thirdPartyAccessibilityOverlayCanCoexistWithUber() {
        assertTrue(UberForegroundPolicy.isAuthorized(true, true, false, false, true, false));
    }

    @Test public void overlayAloneDoesNotProveUberIsForeground() {
        assertFalse(UberForegroundPolicy.isAuthorized(true, false, false, false, true, false));
    }

    @Test public void anotherForegroundApplicationBlocksEvenWithOverlay() {
        assertFalse(UberForegroundPolicy.isAuthorized(true, false, false, false, true, true));
    }

    @Test public void backgroundUberDoesNotRemainAuthorized() {
        assertFalse(UberForegroundPolicy.isAuthorized(true, false, false, false, false, true));
    }
}
