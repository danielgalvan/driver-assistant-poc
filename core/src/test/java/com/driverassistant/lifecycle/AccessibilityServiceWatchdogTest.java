package com.driverassistant.lifecycle;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class AccessibilityServiceWatchdogTest {
    private static final long NOW = 100_000;

    @Test public void distinguishesDisabledAndEnabledButDisconnected() {
        assertEquals(AccessibilityServiceWatchdog.State.DISABLED,
                evaluate(observation(false, false, true, true), NOW).state());
        assertEquals(AccessibilityServiceWatchdog.State.DISCONNECTED,
                evaluate(observation(true, false, true, true), NOW).state());
    }

    @Test public void reportsInitializationBeforeTheFirstHeartbeat() {
        var observation = new AccessibilityServiceWatchdog.Observation(true, true,
                true, false, true, true, NOW, 0,
                true, false, 0, 0, false, 0, false, 0, 0, 0, false, false);
        assertEquals(AccessibilityServiceWatchdog.State.INITIALIZING,
                evaluate(observation, NOW).state());
        assertEquals(AccessibilityServiceWatchdog.State.STALLED,
                evaluate(observation, NOW + AccessibilityServiceWatchdog.INITIALIZATION_TIMEOUT_MILLIS + 1).state());
    }

    @Test public void reportsOperationalWithoutUberForegroundOrOffers() {
        // Foreground and offer availability are intentionally not part of the health inputs.
        assertEquals(AccessibilityServiceWatchdog.State.OPERATIONAL,
                evaluate(observation(true, true, true, true), NOW).state());
    }

    @Test public void doesNotTreatLongPeriodsWithoutUberEventsAsFailure() {
        long later = NOW + 6 * 60 * 60 * 1000L;
        var noUberEventsOrOffers = new AccessibilityServiceWatchdog.Observation(true, true,
                false, false, true, true, NOW - 5_000, later - 1_000,
                true, false, 0, later - 500, false, 0, false, 0,
                0, 0, false, false);
        assertEquals(AccessibilityServiceWatchdog.State.OPERATIONAL,
                evaluate(noUberEventsOrOffers, later).state());
    }

    @Test public void reportsConnectedPausedServiceAsStalled() {
        var value = observation(true, true, true, true);
        value = copy(value, false, true, value.pollEnabled(), false, 0, value.pollCompletedAt(),
                false, 0, false, 0, 0, 0, false, false);
        assertEquals(AccessibilityServiceWatchdog.State.STALLED, evaluate(value, NOW).state());
    }

    @Test public void toleratesBriefPollingDelayButFlagsExpiredPoll() {
        var base = observation(true, true, true, true);
        var briefInFlight = copy(base, false, false, true, true, NOW - 1_000,
                base.pollCompletedAt(), false, 0, false, 0, 0, 0, false, false);
        var expiredInFlight = copy(base, false, false, true, true,
                NOW - AccessibilityServiceWatchdog.FOREGROUND_POLL_TIMEOUT_MILLIS - 1,
                base.pollCompletedAt(), false, 0, false, 0, 0, 0, false, false);
        assertEquals(AccessibilityServiceWatchdog.State.OPERATIONAL,
                evaluate(briefInFlight, NOW).state());
        assertEquals(AccessibilityServiceWatchdog.State.STALLED,
                evaluate(expiredInFlight, NOW).state());
    }

    @Test public void flagsAnalysisThreadAndHeartbeatStalls() {
        var base = observation(true, true, true, true);
        var dead = new AccessibilityServiceWatchdog.Observation(true, true,
                false, false, true, false, NOW - 5_000, NOW - 1_000,
                true, false, 0, NOW - 500, false, 0, false, 0, 0, 0, false, false);
        assertEquals(AccessibilityServiceWatchdog.Component.ANALYSIS_THREAD,
                evaluate(dead, NOW).component());
        var stale = copy(base, false, false, base.pollEnabled(), false, 0, base.pollCompletedAt(),
                false, 0, false, 0, 0, 0, false, false, NOW - 30_000);
        assertEquals(AccessibilityServiceWatchdog.Component.ANALYSIS_HEARTBEAT,
                evaluate(stale, NOW).component());
    }

    @Test public void detectsExpiredScreenshotAndOcrOperations() {
        var base = observation(true, true, true, true);
        var screenshot = copy(base, false, false, base.pollEnabled(), false, 0, base.pollCompletedAt(),
                true, NOW - AccessibilityServiceWatchdog.VISUAL_OPERATION_TIMEOUT_MILLIS - 1,
                false, 0, 0, 0, false, false);
        var ocr = copy(base, false, false, base.pollEnabled(), false, 0, base.pollCompletedAt(),
                false, 0, true, NOW - AccessibilityServiceWatchdog.VISUAL_OPERATION_TIMEOUT_MILLIS - 1,
                0, 0, false, false);
        assertEquals(AccessibilityServiceWatchdog.Component.SCREENSHOT,
                evaluate(screenshot, NOW).component());
        assertEquals(AccessibilityServiceWatchdog.Component.OCR, evaluate(ocr, NOW).component());
    }

    @Test public void detectsOldQueuedSnapshot() {
        var base = observation(true, true, true, true);
        var queued = copy(base, false, false, base.pollEnabled(), false, 0, base.pollCompletedAt(),
                false, 0, false, 0, 2,
                AccessibilityServiceWatchdog.QUEUE_AGE_TIMEOUT_MILLIS + 1, false, false);
        assertEquals(AccessibilityServiceWatchdog.Component.SNAPSHOT_QUEUE,
                evaluate(queued, NOW).component());
    }

    @Test public void recoveryIsSingleFlightAndBacksOff() {
        var watchdog = new AccessibilityServiceWatchdog();
        assertEquals(AccessibilityServiceWatchdog.RecoveryAction.STARTED, watchdog.beginRecovery(NOW).action());
        assertEquals(AccessibilityServiceWatchdog.RecoveryAction.ALREADY_RUNNING,
                watchdog.beginRecovery(NOW).action());
        var firstFailure = watchdog.recoveryFailed(NOW);
        assertEquals(2_000, firstFailure.retryAfterMillis());
        assertEquals(AccessibilityServiceWatchdog.RecoveryAction.WAIT,
                watchdog.beginRecovery(NOW + 1_000).action());
        assertEquals(2, watchdog.beginRecovery(NOW + 2_000).attempt());
    }

    @Test public void recoveryNeedsObservedSuccessAndStopsAfterThreeFailures() {
        var watchdog = new AccessibilityServiceWatchdog();
        for (int attempt = 1; attempt <= AccessibilityServiceWatchdog.MAX_RECOVERY_ATTEMPTS; attempt++) {
            var started = watchdog.beginRecovery(NOW + attempt * 100_000L);
            assertEquals(AccessibilityServiceWatchdog.RecoveryAction.STARTED, started.action());
            var result = watchdog.recoveryFailed(NOW + attempt * 100_000L);
            if (attempt < AccessibilityServiceWatchdog.MAX_RECOVERY_ATTEMPTS) {
                assertEquals(AccessibilityServiceWatchdog.RecoveryAction.WAIT, result.action());
            } else {
                assertEquals(AccessibilityServiceWatchdog.RecoveryAction.MANUAL_REQUIRED, result.action());
            }
        }
        assertTrue(watchdog.manualRecoveryRequired());
        assertEquals(AccessibilityServiceWatchdog.State.MANUAL_RECOVERY_REQUIRED,
                evaluate(observation(true, true, true, true, false, true), NOW).state());
        watchdog.serviceReconnected();
        assertFalse(watchdog.manualRecoveryRequired());
        assertEquals(AccessibilityServiceWatchdog.RecoveryAction.STARTED, watchdog.beginRecovery(NOW).action());
    }

    @Test public void monitoringCanBeVoluntarilyDisabledWithoutHealthFailure() {
        var base = observation(true, true, false, false);
        assertEquals(AccessibilityServiceWatchdog.State.OPERATIONAL,
                evaluate(base, NOW + 60 * 60 * 1000L).state());
    }

    @Test public void reportsRecoveryInProgressBeforeReadiness() {
        var value = observation(true, true, true, true, true);
        assertEquals(AccessibilityServiceWatchdog.State.RECOVERING, evaluate(value, NOW).state());
    }

    @Test public void readinessRequiresOperationalInternalPipeline() {
        assertEquals(MonitoringReadiness.Blocker.SERVICE_INITIALIZING,
                MonitoringReadiness.evaluate(true, true, AccessibilityServiceWatchdog.State.INITIALIZING,
                        true, true, true, true));
        assertEquals(MonitoringReadiness.Blocker.PROCESSING_INTERRUPTED,
                MonitoringReadiness.evaluate(true, true, AccessibilityServiceWatchdog.State.STALLED,
                        true, true, true, true));
        assertEquals(MonitoringReadiness.Blocker.MANUAL_RECOVERY_REQUIRED,
                MonitoringReadiness.evaluate(true, true,
                        AccessibilityServiceWatchdog.State.MANUAL_RECOVERY_REQUIRED,
                        true, true, true, true));
        assertEquals(MonitoringReadiness.Blocker.READY,
                MonitoringReadiness.evaluate(true, true, AccessibilityServiceWatchdog.State.OPERATIONAL,
                        true, true, true, true));
    }

    @Test public void preparationContinuationSurvivesActivityRecreation() {
        PreparationContinuation continuation = new PreparationContinuation();
        continuation.begin();
        continuation.recordReconnectCheck();
        PreparationContinuation afterSettings = new PreparationContinuation(continuation.snapshot());
        assertTrue(afterSettings.pending());
        assertEquals(1, afterSettings.reconnectAttempts());
        afterSettings.complete();
        afterSettings.awaitHealth();
        PreparationContinuation afterActivityRecreation = new PreparationContinuation(afterSettings.snapshot());
        assertTrue(afterActivityRecreation.awaitingHealth());
        afterActivityRecreation.clearAwaitingHealth();
        assertFalse(afterActivityRecreation.awaitingHealth());
    }

    @Test public void reconnectAndVerifiedRecoveryResetRecoveryWindow() {
        var watchdog = new AccessibilityServiceWatchdog();
        watchdog.beginRecovery(NOW);
        watchdog.recoverySucceeded();
        assertEquals(0, watchdog.attempts());
        assertFalse(watchdog.recoveryInProgress());
        watchdog.beginRecovery(NOW + 1);
        watchdog.serviceReconnected();
        assertEquals(0, watchdog.attempts());
    }

    private static AccessibilityServiceWatchdog.Health evaluate(
            AccessibilityServiceWatchdog.Observation observation, long now) {
        return AccessibilityServiceWatchdog.evaluate(observation, now);
    }

    private static AccessibilityServiceWatchdog.Observation observation(boolean enabled, boolean connected,
                                                                          boolean monitoring, boolean pollEnabled) {
        return observation(enabled, connected, monitoring, pollEnabled, false);
    }

    private static AccessibilityServiceWatchdog.Observation observation(boolean enabled, boolean connected,
                                                                          boolean monitoring, boolean pollEnabled,
                                                                          boolean recovering) {
        return observation(enabled, connected, monitoring, pollEnabled, recovering, false);
    }

    private static AccessibilityServiceWatchdog.Observation observation(boolean enabled, boolean connected,
                                                                          boolean monitoring, boolean pollEnabled,
                                                                          boolean recovering, boolean manual) {
        return new AccessibilityServiceWatchdog.Observation(enabled, connected, false, false, monitoring,
                true, NOW - 5_000, NOW - 1_000, pollEnabled, false, 0, NOW - 500,
                false, 0, false, 0, 0, 0, recovering, manual);
    }

    private static AccessibilityServiceWatchdog.Observation copy(
            AccessibilityServiceWatchdog.Observation original, boolean initializing, boolean paused,
            boolean pollEnabled, boolean pollInFlight, long pollStartedAt, long pollCompletedAt,
            boolean screenshotInFlight, long screenshotStartedAt, boolean ocrInFlight, long ocrStartedAt,
            int queueDepth, long queueAge, boolean recovering, boolean manual) {
        return copy(original, initializing, paused, pollEnabled, pollInFlight, pollStartedAt,
                pollCompletedAt, screenshotInFlight, screenshotStartedAt, ocrInFlight,
                ocrStartedAt, queueDepth, queueAge, recovering, manual, original.analysisHeartbeatAt());
    }

    private static AccessibilityServiceWatchdog.Observation copy(
            AccessibilityServiceWatchdog.Observation original, boolean initializing, boolean paused,
            boolean pollEnabled, boolean pollInFlight, long pollStartedAt, long pollCompletedAt,
            boolean screenshotInFlight, long screenshotStartedAt, boolean ocrInFlight, long ocrStartedAt,
            int queueDepth, long queueAge, boolean recovering, boolean manual, long heartbeatAt) {
        return new AccessibilityServiceWatchdog.Observation(original.accessibilityEnabled(),
                original.serviceConnected(), initializing, paused, original.monitoringEnabled(),
                original.analysisThreadAlive(), original.connectedAt(), heartbeatAt,
                pollEnabled, pollInFlight, pollStartedAt, pollCompletedAt,
                screenshotInFlight, screenshotStartedAt, ocrInFlight, ocrStartedAt,
                queueDepth, queueAge, recovering, manual);
    }
}
