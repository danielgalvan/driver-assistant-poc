package com.driverassistant.lifecycle;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public final class MonitoringReadinessTest {
    @Test public void reportsReadyOnlyWhenAllRequiredPartsAreActive() {
        assertEquals(MonitoringReadiness.Blocker.READY,
                MonitoringReadiness.evaluate(true, true, true, true, true, true));
    }

    @Test public void reportsAccessibilityPermissionBeforeOtherMissingParts() {
        assertEquals(MonitoringReadiness.Blocker.ACCESSIBILITY_NOT_ENABLED,
                MonitoringReadiness.evaluate(false, true, true, true, true, true));
    }

    @Test public void detectsEnabledButDisconnectedService() {
        assertEquals(MonitoringReadiness.Blocker.ACCESSIBILITY_NOT_CONNECTED,
                MonitoringReadiness.evaluate(true, false, true, true, true, true));
    }

    @Test public void reportsFirstAppLevelSettingThatNeedsPreparation() {
        assertEquals(MonitoringReadiness.Blocker.MONITORING_DISABLED,
                MonitoringReadiness.evaluate(true, true, false, true, true, true));
        assertEquals(MonitoringReadiness.Blocker.OVERLAY_DISABLED,
                MonitoringReadiness.evaluate(true, true, true, false, true, true));
        assertEquals(MonitoringReadiness.Blocker.DIAGNOSTICS_INACTIVE,
                MonitoringReadiness.evaluate(true, true, true, true, false, true));
        assertEquals(MonitoringReadiness.Blocker.DETAILED_DIAGNOSTICS_DISABLED,
                MonitoringReadiness.evaluate(true, true, true, true, true, false));
    }
}
