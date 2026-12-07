package com.driverassistant.lifecycle;

/** Pure final gate for a real offer card immediately before the overlay is drawn. */
public final class OverlayDisplayAuthorizationPolicy {
    private OverlayDisplayAuthorizationPolicy() { }

    public record State(boolean monitoringEnabled, boolean monitoringTokenValid,
                        boolean serviceOperational, boolean foregroundKnown,
                        boolean foregroundAuthorizationFresh, boolean uberForegroundAuthorized,
                        boolean externalApplicationActive, boolean pageContextAuthorized,
                        boolean activeOfferPresent, boolean requestSessionMatches,
                        boolean requestOfferMatches, boolean authorizationRevisionMatches) { }

    /** Returns null only when every current-session condition permits display. */
    public static String rejectionReason(State state) {
        if (state == null) return "authorization_state_unavailable";
        if (!state.monitoringEnabled()) return "monitoring_disabled";
        if (!state.monitoringTokenValid()) return "monitoring_authorization_revoked";
        if (!state.serviceOperational()) return "service_not_operational";
        if (!state.foregroundKnown()) return "uber_foreground_unknown";
        if (!state.foregroundAuthorizationFresh()) return "uber_foreground_authorization_stale";
        if (state.externalApplicationActive() || !state.uberForegroundAuthorized()) {
            return "uber_not_foreground";
        }
        if (!state.pageContextAuthorized()) return "page_context_not_authorized";
        if (!state.activeOfferPresent()) return "active_offer_missing";
        if (!state.requestSessionMatches()) return "offer_session_changed";
        if (!state.requestOfferMatches()) return "offer_identity_changed";
        if (!state.authorizationRevisionMatches()) return "offer_authorization_revoked";
        return null;
    }
}
