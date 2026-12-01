package com.driverassistant.lifecycle;

/** Android-free health assessment and bounded recovery gate for the accessibility pipeline. */
public final class AccessibilityServiceWatchdog {
    public static final long INITIALIZATION_TIMEOUT_MILLIS = 15_000;
    public static final long ANALYSIS_HEARTBEAT_TIMEOUT_MILLIS = 20_000;
    public static final long FOREGROUND_POLL_TIMEOUT_MILLIS = 20_000;
    public static final long FOREGROUND_POLL_STALE_MILLIS = 15_000;
    public static final long VISUAL_OPERATION_TIMEOUT_MILLIS = 20_000;
    public static final long QUEUE_AGE_TIMEOUT_MILLIS = 15_000;
    public static final int MAX_RECOVERY_ATTEMPTS = 3;

    private static final long RETRY_BASE_MILLIS = 2_000;
    private static final long RETRY_MAX_MILLIS = 30_000;

    public enum State {
        DISABLED,
        DISCONNECTED,
        INITIALIZING,
        OPERATIONAL,
        DEGRADED,
        STALLED,
        RECOVERING,
        MANUAL_RECOVERY_REQUIRED
    }

    public enum Component {
        NONE,
        SERVICE,
        INITIALIZATION,
        ANALYSIS_THREAD,
        ANALYSIS_HEARTBEAT,
        FOREGROUND_POLL,
        SCREENSHOT,
        OCR,
        SNAPSHOT_QUEUE
    }

    public enum RecoveryAction { STARTED, ALREADY_RUNNING, WAIT, MANUAL_REQUIRED }

    public record Observation(
            boolean accessibilityEnabled,
            boolean serviceConnected,
            boolean initializing,
            boolean paused,
            boolean monitoringEnabled,
            boolean analysisThreadAlive,
            long connectedAt,
            long analysisHeartbeatAt,
            boolean pollEnabled,
            boolean pollInFlight,
            long pollStartedAt,
            long pollCompletedAt,
            boolean screenshotInFlight,
            long screenshotStartedAt,
            boolean ocrInFlight,
            long ocrStartedAt,
            int queueDepth,
            long oldestQueueAgeMillis,
            boolean recoveryInProgress,
            boolean manualRecoveryRequired) { }

    public record Health(State state, Component component, String reason, long inactiveMillis) {
        public boolean operational() { return state == State.OPERATIONAL; }
    }

    public record Recovery(RecoveryAction action, int attempt, long retryAfterMillis) { }

    private int attempts;
    private long nextAttemptAt;
    private boolean recoveryInProgress;
    private boolean manualRecoveryRequired;

    /** Evaluates internal responsiveness. Uber events and offers are deliberately not inputs. */
    public static Health evaluate(Observation observation, long now) {
        if (observation == null) return health(State.DISCONNECTED, Component.SERVICE, "missing_observation", 0);
        if (!observation.accessibilityEnabled()) {
            return health(State.DISABLED, Component.SERVICE, "accessibility_disabled", 0);
        }
        if (!observation.serviceConnected()) {
            return health(observation.manualRecoveryRequired()
                            ? State.MANUAL_RECOVERY_REQUIRED : State.DISCONNECTED,
                    Component.SERVICE, observation.manualRecoveryRequired()
                            ? "manual_reconnect_required" : "service_not_bound", 0);
        }
        if (observation.manualRecoveryRequired()) {
            return health(State.MANUAL_RECOVERY_REQUIRED, Component.SERVICE, "recovery_attempts_exhausted", 0);
        }
        if (observation.recoveryInProgress()) {
            return health(State.RECOVERING, Component.SERVICE, "internal_recovery_in_progress", 0);
        }
        if (!observation.monitoringEnabled()) {
            return health(State.OPERATIONAL, Component.NONE, "service_bound_monitoring_disabled", 0);
        }
        if (observation.initializing()) {
            long age = age(now, observation.connectedAt());
            return age <= INITIALIZATION_TIMEOUT_MILLIS
                    ? health(State.INITIALIZING, Component.INITIALIZATION, "initialization_in_progress", age)
                    : health(State.STALLED, Component.INITIALIZATION, "initialization_timeout", age);
        }
        if (observation.paused()) {
            return health(State.STALLED, Component.SERVICE, "service_paused", 0);
        }
        if (!observation.analysisThreadAlive()) {
            return health(State.STALLED, Component.ANALYSIS_THREAD, "analysis_thread_not_alive", 0);
        }
        if (observation.monitoringEnabled()) {
            if (observation.ocrInFlight()) {
                long age = age(now, observation.ocrStartedAt());
                if (age > VISUAL_OPERATION_TIMEOUT_MILLIS) {
                    return health(State.STALLED, Component.OCR, "ocr_operation_timeout", age);
                }
            }
            if (observation.screenshotInFlight()) {
                long age = age(now, observation.screenshotStartedAt());
                if (age > VISUAL_OPERATION_TIMEOUT_MILLIS) {
                    return health(State.STALLED, Component.SCREENSHOT, "screenshot_operation_timeout", age);
                }
            }
            if (observation.queueDepth() > 0
                    && observation.oldestQueueAgeMillis() > QUEUE_AGE_TIMEOUT_MILLIS) {
                return health(State.STALLED, Component.SNAPSHOT_QUEUE, "snapshot_queue_stalled",
                        observation.oldestQueueAgeMillis());
            }
            if (!observation.pollEnabled()) {
                long age = age(now, observation.connectedAt());
                if (age > INITIALIZATION_TIMEOUT_MILLIS) {
                    return health(State.DEGRADED, Component.FOREGROUND_POLL, "foreground_poll_disabled", age);
                }
            }
            if (observation.pollEnabled()) {
                if (observation.pollInFlight()) {
                    long age = age(now, observation.pollStartedAt());
                    if (age > FOREGROUND_POLL_TIMEOUT_MILLIS) {
                        return health(State.STALLED, Component.FOREGROUND_POLL, "foreground_poll_timeout", age);
                    }
                } else if (observation.pollCompletedAt() > 0) {
                    long age = age(now, observation.pollCompletedAt());
                    if (age > FOREGROUND_POLL_STALE_MILLIS) {
                        return health(State.DEGRADED, Component.FOREGROUND_POLL, "foreground_poll_not_recent", age);
                    }
                } else {
                    long age = age(now, observation.connectedAt());
                    if (age > INITIALIZATION_TIMEOUT_MILLIS) {
                        return health(State.DEGRADED, Component.FOREGROUND_POLL, "first_poll_pending", age);
                    }
                }
            }
        }
        if (observation.analysisHeartbeatAt() <= 0) {
            long age = age(now, observation.connectedAt());
            return age <= INITIALIZATION_TIMEOUT_MILLIS
                    ? health(State.INITIALIZING, Component.ANALYSIS_HEARTBEAT, "first_heartbeat_pending", age)
                    : health(State.STALLED, Component.ANALYSIS_HEARTBEAT, "heartbeat_not_started", age);
        }
        long heartbeatAge = age(now, observation.analysisHeartbeatAt());
        if (heartbeatAge > ANALYSIS_HEARTBEAT_TIMEOUT_MILLIS) {
            return health(State.STALLED, Component.ANALYSIS_HEARTBEAT, "analysis_heartbeat_timeout", heartbeatAge);
        }
        return health(State.OPERATIONAL, Component.NONE, "internal_routines_responding", heartbeatAge);
    }

    public synchronized Recovery beginRecovery(long now) {
        if (manualRecoveryRequired || attempts >= MAX_RECOVERY_ATTEMPTS) {
            manualRecoveryRequired = true;
            return new Recovery(RecoveryAction.MANUAL_REQUIRED, attempts, 0);
        }
        if (recoveryInProgress) return new Recovery(RecoveryAction.ALREADY_RUNNING, attempts, 0);
        if (now < nextAttemptAt) {
            return new Recovery(RecoveryAction.WAIT, attempts, nextAttemptAt - now);
        }
        attempts++;
        recoveryInProgress = true;
        return new Recovery(RecoveryAction.STARTED, attempts, 0);
    }

    /** Completes only after the caller has observed a fresh heartbeat and the affected routine responding. */
    public synchronized void recoverySucceeded() {
        attempts = 0;
        nextAttemptAt = 0;
        recoveryInProgress = false;
        manualRecoveryRequired = false;
    }

    public synchronized Recovery recoveryFailed(long now) {
        recoveryInProgress = false;
        if (attempts >= MAX_RECOVERY_ATTEMPTS) {
            manualRecoveryRequired = true;
            return new Recovery(RecoveryAction.MANUAL_REQUIRED, attempts, 0);
        }
        long delay = Math.min(RETRY_MAX_MILLIS, RETRY_BASE_MILLIS << Math.max(0, attempts - 1));
        nextAttemptAt = now + delay;
        return new Recovery(RecoveryAction.WAIT, attempts, delay);
    }

    /** A system reconnection is the manual recovery boundary and permits a new bounded recovery window. */
    public synchronized void serviceReconnected() { recoverySucceeded(); }

    public synchronized void recoveryCancelled() {
        attempts = 0;
        nextAttemptAt = 0;
        recoveryInProgress = false;
        manualRecoveryRequired = false;
    }

    public synchronized int attempts() { return attempts; }
    public synchronized boolean recoveryInProgress() { return recoveryInProgress; }
    public synchronized boolean manualRecoveryRequired() { return manualRecoveryRequired; }
    public synchronized long nextAttemptAt() { return nextAttemptAt; }

    private static Health health(State state, Component component, String reason, long age) {
        return new Health(state, component, reason, Math.max(0, age));
    }

    private static long age(long now, long timestamp) {
        return timestamp <= 0 ? 0 : Math.max(0, now - timestamp);
    }
}
