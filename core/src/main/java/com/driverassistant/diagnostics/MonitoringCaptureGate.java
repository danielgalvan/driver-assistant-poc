package com.driverassistant.diagnostics;

/**
 * Revocable authorization for content work started during one monitoring session.
 * Tokens from an earlier session remain invalid after monitoring is enabled again.
 */
public final class MonitoringCaptureGate {
    private boolean enabled;
    private long generation;

    public synchronized long setEnabled(boolean value) {
        if (enabled != value) {
            enabled = value;
            generation++;
        }
        return generation;
    }

    /** Returns a generation token, or -1 while content capture is disabled. */
    public synchronized long tokenIfEnabled() {
        return enabled ? generation : -1;
    }

    public synchronized boolean isAuthorized(long token) {
        return enabled && token >= 0 && token == generation;
    }

    public synchronized boolean isEnabled() {
        return enabled;
    }
}
