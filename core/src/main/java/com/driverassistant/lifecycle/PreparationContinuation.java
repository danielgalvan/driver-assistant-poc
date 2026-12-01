package com.driverassistant.lifecycle;

/** Small restorable state for completing test preparation after the Android settings screen returns. */
public final class PreparationContinuation {
    public record Snapshot(boolean pending, int reconnectAttempts, boolean awaitingHealth) { }

    private boolean pending;
    private int reconnectAttempts;
    private boolean awaitingHealth;

    public PreparationContinuation() { }

    public PreparationContinuation(Snapshot snapshot) {
        if (snapshot != null) {
            pending = snapshot.pending();
            reconnectAttempts = Math.max(0, snapshot.reconnectAttempts());
            awaitingHealth = snapshot.awaitingHealth();
        }
    }

    public void begin() { pending = true; reconnectAttempts = 0; awaitingHealth = false; }
    public void cancel() { pending = false; reconnectAttempts = 0; awaitingHealth = false; }
    public void complete() { cancel(); }
    public void awaitHealth() { awaitingHealth = true; }
    public void clearAwaitingHealth() { awaitingHealth = false; }
    public int recordReconnectCheck() { return ++reconnectAttempts; }
    public boolean pending() { return pending; }
    public boolean awaitingHealth() { return awaitingHealth; }
    public int reconnectAttempts() { return reconnectAttempts; }
    public Snapshot snapshot() { return new Snapshot(pending, reconnectAttempts, awaitingHealth); }
}
