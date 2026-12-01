package com.driverassistant.lifecycle;

/** Describes whether the local monitoring flow is ready to run on the device. */
public final class MonitoringReadiness {
    private MonitoringReadiness() { }

    public enum Blocker {
        READY,
        ACCESSIBILITY_NOT_ENABLED,
        ACCESSIBILITY_NOT_CONNECTED,
        SERVICE_INITIALIZING,
        PROCESSING_INTERRUPTED,
        SERVICE_DEGRADED,
        SERVICE_RECOVERING,
        MANUAL_RECOVERY_REQUIRED,
        MONITORING_DISABLED,
        OVERLAY_DISABLED,
        DIAGNOSTICS_INACTIVE,
        DETAILED_DIAGNOSTICS_DISABLED
    }

    public static Blocker evaluate(boolean accessibilityEnabled, boolean serviceConnected,
                                   boolean monitoringEnabled, boolean overlayEnabled,
                                   boolean diagnosticsActive, boolean detailedDiagnosticsEnabled) {
        return evaluate(accessibilityEnabled, serviceConnected, null, monitoringEnabled, overlayEnabled,
                diagnosticsActive, detailedDiagnosticsEnabled);
    }

    public static Blocker evaluate(boolean accessibilityEnabled, boolean serviceConnected,
                                   AccessibilityServiceWatchdog.State serviceHealth,
                                   boolean monitoringEnabled, boolean overlayEnabled,
                                   boolean diagnosticsActive, boolean detailedDiagnosticsEnabled) {
        if (!accessibilityEnabled) return Blocker.ACCESSIBILITY_NOT_ENABLED;
        if (!serviceConnected) return Blocker.ACCESSIBILITY_NOT_CONNECTED;
        if (serviceHealth != null) {
            switch (serviceHealth) {
                case INITIALIZING -> { return Blocker.SERVICE_INITIALIZING; }
                case STALLED -> { return Blocker.PROCESSING_INTERRUPTED; }
                case DEGRADED -> { return Blocker.SERVICE_DEGRADED; }
                case RECOVERING -> { return Blocker.SERVICE_RECOVERING; }
                case MANUAL_RECOVERY_REQUIRED -> { return Blocker.MANUAL_RECOVERY_REQUIRED; }
                case DISABLED, DISCONNECTED -> { return Blocker.ACCESSIBILITY_NOT_CONNECTED; }
                case OPERATIONAL -> { }
            }
        }
        if (!monitoringEnabled) return Blocker.MONITORING_DISABLED;
        if (!overlayEnabled) return Blocker.OVERLAY_DISABLED;
        if (!diagnosticsActive) return Blocker.DIAGNOSTICS_INACTIVE;
        if (!detailedDiagnosticsEnabled) return Blocker.DETAILED_DIAGNOSTICS_DISABLED;
        return Blocker.READY;
    }
}
