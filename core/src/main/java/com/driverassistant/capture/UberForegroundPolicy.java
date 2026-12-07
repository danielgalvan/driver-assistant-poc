package com.driverassistant.capture;

/** Foreground authorization that tolerates an accessibility overlay while rejecting another app. */
public final class UberForegroundPolicy {
    private UberForegroundPolicy() { }

    public static boolean isAuthorized(boolean uberWindowVisible, boolean activeRootIsUber,
                                       boolean uberWindowActive, boolean uberWindowFocused,
                                       boolean externalOverlayActive, boolean foreignApplicationActive) {
        if (!uberWindowVisible || foreignApplicationActive) return false;
        return activeRootIsUber || uberWindowActive || uberWindowFocused || externalOverlayActive;
    }
}
