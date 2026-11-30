package com.driverassistant.lifecycle;

import com.driverassistant.parser.OfferContextEvidence;

import java.util.List;

/** Tracks observed, confirmed, and effective Uber tab context independently of Android. */
public final class UberPageContextTracker {
    public static final long DEFAULT_WINDOW_CONTINUITY_MILLIS = 10_000;

    private final long windowContinuityMillis;
    private UberPageContextDetector.Page observed = UberPageContextDetector.Page.UNKNOWN;
    private UberPageContextDetector.Page lastConfirmed = UberPageContextDetector.Page.UNKNOWN;
    private long observedAt = -1;
    private long lastConfirmedAt = -1;
    private long lastUberWindowSeenAt = -1;
    private int observedWindowId = -1;
    private List<Integer> lastUberWindowIds = List.of();
    private boolean continuityBroken;
    private String invalidationReason;

    public UberPageContextTracker() {
        this(DEFAULT_WINDOW_CONTINUITY_MILLIS);
    }

    public UberPageContextTracker(long windowContinuityMillis) {
        if (windowContinuityMillis < 1) throw new IllegalArgumentException("continuity must be positive");
        this.windowContinuityMillis = windowContinuityMillis;
    }

    /** Records Uber-owned windows only. A changed internal window ID does not break continuity. */
    public synchronized WindowObservation observeUberWindows(List<Integer> windowIds, long nowMillis) {
        boolean present = windowIds != null && !windowIds.isEmpty();
        if (present && lastUberWindowSeenAt >= 0 && nowMillis < lastUberWindowSeenAt) {
            return new WindowObservation(true, !lastUberWindowIds.equals(windowIds), false,
                    effectiveContext(lastUberWindowSeenAt), invalidationReason);
        }
        boolean windowIdChanged = present && !lastUberWindowIds.isEmpty()
                && !lastUberWindowIds.equals(windowIds);
        boolean invalidated = expireContinuityIfNeeded(nowMillis);
        if (present) {
            if (lastUberWindowSeenAt >= 0 && nowMillis - lastUberWindowSeenAt > windowContinuityMillis) {
                if (!continuityBroken && lastConfirmed == UberPageContextDetector.Page.HOME) {
                    invalidated = true;
                    invalidationReason = "uber_window_continuity_gap";
                }
                continuityBroken = true;
            }
            lastUberWindowSeenAt = nowMillis;
            lastUberWindowIds = List.copyOf(windowIds);
        }
        return new WindowObservation(present, windowIdChanged, invalidated,
                effectiveContext(nowMillis), invalidationReason);
    }

    /** Notes an Uber-origin event without discarding other Uber-owned windows seen by polling. */
    public synchronized WindowObservation observeUberWindow(int windowId, long nowMillis) {
        java.util.ArrayList<Integer> ids = new java.util.ArrayList<>();
        if (hasRecentUberWindow(nowMillis)) ids.addAll(lastUberWindowIds);
        if (!ids.contains(windowId)) ids.add(windowId);
        return observeUberWindows(ids, nowMillis);
    }

    /** An explicit Home selection renews authorization; an explicit other tab invalidates it. */
    public synchronized PageObservation observePage(UberPageContextDetector.Page page,
                                                     int windowId, long nowMillis) {
        if (observedAt >= 0 && nowMillis < observedAt) {
            return new PageObservation(observed, observed, lastConfirmed,
                    effectiveContext(observedAt), false, invalidationReason);
        }
        UberPageContextDetector.Page next = page == null
                ? UberPageContextDetector.Page.UNKNOWN : page;
        UberPageContextDetector.Page previousObserved = observed;
        observed = next;
        observedAt = nowMillis;
        observedWindowId = windowId;
        boolean invalidated = false;
        if (next == UberPageContextDetector.Page.HOME) {
            lastConfirmed = next;
            lastConfirmedAt = nowMillis;
            continuityBroken = false;
            invalidationReason = null;
        } else if (next == UberPageContextDetector.Page.OTHER) {
            invalidated = lastConfirmed == UberPageContextDetector.Page.HOME
                    || lastConfirmed == UberPageContextDetector.Page.UNKNOWN;
            lastConfirmed = next;
            lastConfirmedAt = nowMillis;
            continuityBroken = true;
            invalidationReason = "selected_non_home_tab";
        }
        return new PageObservation(previousObserved, observed, lastConfirmed,
                effectiveContext(nowMillis), invalidated, invalidationReason);
    }

    public synchronized AuthorizationDecision authorize(OfferContextEvidence evidence,
                                                         long nowMillis, int candidateWindowId) {
        OfferContextEvidence actual = evidence == null ? OfferContextEvidence.none() : evidence;
        boolean invalidatedNow = expireContinuityIfNeeded(nowMillis);
        boolean windowContinuous = hasRecentUberWindow(nowMillis) && !continuityBroken;
        UberPageContextDetector.Page effective = effectiveContext(nowMillis);
        String reason;
        boolean allowed = false;
        if (!actual.parserAccepted()) {
            reason = "parser_did_not_accept_candidate";
        } else if (effective == UberPageContextDetector.Page.OTHER) {
            reason = "non_home_tab_confirmed";
        } else if (!hasRecentUberWindow(nowMillis)) {
            reason = "uber_window_not_recently_observed";
        } else if (effective == UberPageContextDetector.Page.HOME && !continuityBroken) {
            allowed = true;
            reason = observed == UberPageContextDetector.Page.HOME
                    ? "home_tab_confirmed" : "home_context_inherited_with_uber_window_continuity";
        } else if (lastConfirmed == UberPageContextDetector.Page.OTHER) {
            reason = "previous_non_home_tab_waiting_for_home_confirmation";
        } else if (actual.isStrongIndependentOffer()) {
            allowed = true;
            reason = "strong_independent_offer_evidence";
        } else {
            reason = lastConfirmed == UberPageContextDetector.Page.HOME
                    ? "home_context_continuity_expired" : "unknown_context_evidence_insufficient";
        }
        return new AuthorizationDecision(allowed, reason, observed, lastConfirmed, effective,
                age(nowMillis, lastConfirmedAt), age(nowMillis, lastUberWindowSeenAt),
                windowContinuous, observedWindowId, candidateWindowId, lastUberWindowIds,
                actual.parserAccepted(), actual.explicitOfferCue(), actual.structuredOfferCard(),
                actual.isStrongIndependentOffer(), actual.foundFields(), actual.routeFieldCount(),
                invalidatedNow ? invalidationReason : null, invalidationReason);
    }

    /** Returns true once when the last Home continuity is invalidated by a prolonged absence. */
    public synchronized boolean expireContinuityIfNeeded(long nowMillis) {
        if (lastUberWindowSeenAt < 0 || nowMillis - lastUberWindowSeenAt <= windowContinuityMillis) return false;
        if (lastConfirmed != UberPageContextDetector.Page.HOME || continuityBroken) return false;
        continuityBroken = true;
        invalidationReason = "uber_window_continuity_gap";
        return true;
    }

    public synchronized void reset(String reason) {
        observed = UberPageContextDetector.Page.UNKNOWN;
        lastConfirmed = UberPageContextDetector.Page.UNKNOWN;
        observedAt = -1;
        lastConfirmedAt = -1;
        lastUberWindowSeenAt = -1;
        observedWindowId = -1;
        lastUberWindowIds = List.of();
        continuityBroken = true;
        invalidationReason = reason == null ? "context_reset" : reason;
    }

    public synchronized UberPageContextDetector.Page observed() { return observed; }

    public synchronized UberPageContextDetector.Page effective(long nowMillis) {
        expireContinuityIfNeeded(nowMillis);
        return effectiveContext(nowMillis);
    }

    private UberPageContextDetector.Page effectiveContext(long nowMillis) {
        if (observed == UberPageContextDetector.Page.OTHER) return UberPageContextDetector.Page.OTHER;
        if (lastConfirmed == UberPageContextDetector.Page.OTHER) return UberPageContextDetector.Page.OTHER;
        if (!hasRecentUberWindow(nowMillis) || continuityBroken) return UberPageContextDetector.Page.UNKNOWN;
        if (observed == UberPageContextDetector.Page.HOME
                || lastConfirmed == UberPageContextDetector.Page.HOME) return UberPageContextDetector.Page.HOME;
        return UberPageContextDetector.Page.UNKNOWN;
    }

    private boolean hasRecentUberWindow(long nowMillis) {
        return lastUberWindowSeenAt >= 0 && nowMillis >= lastUberWindowSeenAt
                && nowMillis - lastUberWindowSeenAt <= windowContinuityMillis;
    }

    private static long age(long nowMillis, long timestamp) {
        return timestamp < 0 || nowMillis < timestamp ? -1 : nowMillis - timestamp;
    }

    public record WindowObservation(boolean uberWindowPresent, boolean internalWindowChanged,
                                    boolean contextInvalidated, UberPageContextDetector.Page effective,
                                    String invalidationReason) { }

    public record PageObservation(UberPageContextDetector.Page previouslyObserved,
                                  UberPageContextDetector.Page observed,
                                  UberPageContextDetector.Page lastConfirmed,
                                  UberPageContextDetector.Page effective,
                                  boolean invalidatedPriorHome, String invalidationReason) { }

    public record AuthorizationDecision(boolean allowed, String reason,
                                        UberPageContextDetector.Page observed,
                                        UberPageContextDetector.Page lastConfirmed,
                                        UberPageContextDetector.Page effective,
                                        long lastConfirmedAgeMillis, long uberWindowAgeMillis,
                                        boolean windowContinuous, int observedWindowId,
                                        int candidateWindowId, List<Integer> uberWindowIds,
                                        boolean parserAccepted, boolean explicitOfferCue,
                                        boolean structuredOfferCard, boolean strongIndependentEvidence,
                                        java.util.Set<String> evidenceFields, int routeFieldCount,
                                        String invalidationThisDecision, String invalidationReason) { }
}
