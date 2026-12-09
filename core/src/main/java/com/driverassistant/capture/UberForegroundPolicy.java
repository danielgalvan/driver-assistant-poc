package com.driverassistant.capture;

/** Foreground authorization. An overlay may coexist, but is never proof that Uber is foreground. */
public final class UberForegroundPolicy {
    private UberForegroundPolicy() { }

    public static boolean isAuthorized(boolean uberWindowVisible, boolean activeRootIsUber,
                                       boolean uberWindowActive, boolean uberWindowFocused,
                                       boolean externalOverlayActive, boolean foreignApplicationActive) {
        if (!uberWindowVisible || foreignApplicationActive) return false;
        return activeRootIsUber || uberWindowActive || uberWindowFocused;
    }
}
