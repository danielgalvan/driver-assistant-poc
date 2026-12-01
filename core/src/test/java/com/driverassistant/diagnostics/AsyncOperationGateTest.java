package com.driverassistant.diagnostics;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class AsyncOperationGateTest {
    @Test public void permitsOnlyOneScreenshotOrOcrRequestAtATime() {
        AsyncOperationGate gate = new AsyncOperationGate();
        long request = gate.begin(100);
        assertTrue(request > 0);
        assertEquals(0, gate.begin(200));
        assertTrue(gate.inFlight());
        assertTrue(gate.complete(request));
        assertFalse(gate.inFlight());
    }

    @Test public void expiredScreenshotReleasesFlightAndRejectsItsLateCallback() {
        AsyncOperationGate gate = new AsyncOperationGate();
        long staleRequest = gate.begin(100);
        assertEquals(200, gate.ageMillis(300));
        assertTrue(gate.expire(1_101, 1_000));
        assertFalse(gate.inFlight());
        long freshRequest = gate.begin(1_102);
        assertTrue(freshRequest > staleRequest);
        assertFalse(gate.complete(staleRequest));
        assertTrue(gate.isCurrent(freshRequest));
        assertTrue(gate.complete(freshRequest));
    }

    @Test public void cancellationInvalidatesCallbacksAndAllowsANewOperation() {
        AsyncOperationGate gate = new AsyncOperationGate();
        long cancelled = gate.begin(100);
        assertTrue(gate.cancel());
        long current = gate.begin(200);
        assertFalse(gate.isCurrent(cancelled));
        assertTrue(gate.isCurrent(current));
        assertFalse(gate.expire(1_000, 1_000));
    }

    @Test public void doesNotExpireAnOperationBeforeItsDeadline() {
        AsyncOperationGate gate = new AsyncOperationGate();
        long request = gate.begin(100);
        assertFalse(gate.expire(1_100, 1_000));
        assertTrue(gate.isCurrent(request));
    }
}
