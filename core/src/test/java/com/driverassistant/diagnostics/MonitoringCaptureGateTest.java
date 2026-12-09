package com.driverassistant.diagnostics;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public final class MonitoringCaptureGateTest {
    @Test public void contentCaptureStartsDisabled() {
        MonitoringCaptureGate gate = new MonitoringCaptureGate();

        assertFalse(gate.isEnabled());
        assertFalse(gate.isAuthorized(gate.tokenIfEnabled()));
        assertEquals(-1, gate.tokenIfEnabled());
    }

    @Test public void enabledSessionCanAuthorizeItsOwnWork() {
        MonitoringCaptureGate gate = new MonitoringCaptureGate();
        gate.setEnabled(true);
        long token = gate.tokenIfEnabled();

        assertTrue(gate.isAuthorized(token));
    }

    @Test public void disablingRevokesInFlightScreenshotAndOcrTokens() {
        MonitoringCaptureGate gate = new MonitoringCaptureGate();
        gate.setEnabled(true);
        long screenshotToken = gate.tokenIfEnabled();
        long ocrToken = screenshotToken;

        gate.setEnabled(false);

        assertFalse(gate.isAuthorized(screenshotToken));
        assertFalse(gate.isAuthorized(ocrToken));
        assertEquals(-1, gate.tokenIfEnabled());
    }

    @Test public void oldCallbacksStayInvalidAfterVoluntaryReenable() {
        MonitoringCaptureGate gate = new MonitoringCaptureGate();
        gate.setEnabled(true);
        long oldCallbackToken = gate.tokenIfEnabled();
        gate.setEnabled(false);
        gate.setEnabled(true);

        assertTrue(gate.isAuthorized(gate.tokenIfEnabled()));
        assertFalse(gate.isAuthorized(oldCallbackToken));
    }

    @Test public void settingSameStateDoesNotInvalidateCurrentWork() {
        MonitoringCaptureGate gate = new MonitoringCaptureGate();
        gate.setEnabled(true);
        long token = gate.tokenIfEnabled();

        gate.setEnabled(true);

        assertTrue(gate.isAuthorized(token));
    }
}
