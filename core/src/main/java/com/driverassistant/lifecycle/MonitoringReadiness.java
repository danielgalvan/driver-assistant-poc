package com.driverassistant.lifecycle;

/** Describes whether the local monitoring flow is ready to run on the device. */
public final class MonitoringReadiness {
    private MonitoringReadiness() { }

    public enum Blocker {
        READY,
        ACCESSIBILITY_NOT_ENABLED,
        ACCESSIBILITY_NOT_CONNECTED,
        MONITORING_DISABLED,
        OVERLAY_DISABLED,
        DIAGNOSTICS_INACTIVE,
        DETAILED_DIAGNOSTICS_DISABLED
    }

    public static Blocker evaluate(boolean accessibilityEnabled, boolean serviceConnected,
                                   boolean monitoringEnabled, boolean overlayEnabled,
                                   boolean diagnosticsActive, boolean detailedDiagnosticsEnabled) {
        if (!accessibilityEnabled) return Blocker.ACCESSIBILITY_NOT_ENABLED;
        if (!serviceConnected) return Blocker.ACCESSIBILITY_NOT_CONNECTED;
        if (!monitoringEnabled) return Blocker.MONITORING_DISABLED;
        if (!overlayEnabled) return Blocker.OVERLAY_DISABLED;
        if (!diagnosticsActive) return Blocker.DIAGNOSTICS_INACTIVE;
        if (!detailedDiagnosticsEnabled) return Blocker.DETAILED_DIAGNOSTICS_DISABLED;
        return Blocker.READY;
    }
}
