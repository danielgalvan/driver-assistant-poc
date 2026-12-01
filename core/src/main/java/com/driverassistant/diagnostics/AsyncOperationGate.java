package com.driverassistant.diagnostics;

/** Monotonic single-flight token gate that expires work and rejects late callbacks. */
public final class AsyncOperationGate {
    private long nextToken;
    private long activeToken;
    private long startedAtMillis;

    public synchronized long begin(long nowMillis) {
        if (activeToken != 0) return 0;
        activeToken = ++nextToken;
        startedAtMillis = nowMillis;
        return activeToken;
    }

    public synchronized boolean complete(long token) {
        if (token == 0 || token != activeToken) return false;
        activeToken = 0;
        startedAtMillis = 0;
        return true;
    }

    public synchronized boolean isCurrent(long token) { return token != 0 && token == activeToken; }

    public synchronized boolean cancel() {
        if (activeToken == 0) return false;
        activeToken = 0;
        startedAtMillis = 0;
        return true;
    }

    public synchronized boolean expire(long nowMillis, long timeoutMillis) {
        if (activeToken == 0 || startedAtMillis <= 0 || nowMillis - startedAtMillis <= timeoutMillis) return false;
        activeToken = 0;
        startedAtMillis = 0;
        return true;
    }

    public synchronized boolean inFlight() { return activeToken != 0; }
    public synchronized long activeToken() { return activeToken; }
    public synchronized long startedAtMillis() { return startedAtMillis; }
    public synchronized long ageMillis(long nowMillis) {
        return activeToken == 0 || startedAtMillis <= 0 ? 0 : Math.max(0, nowMillis - startedAtMillis);
    }
}
