package com.driverassistant.lifecycle;

import com.driverassistant.parser.OfferContextEvidence;

import org.junit.Test;

import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public final class OverlayDisplayAuthorizationPolicyTest {
    @Test public void confirmedHomeThenUnknownKeepsTrackerAuthorizationForOffer() {
        UberPageContextTracker tracker = new UberPageContextTracker();
        tracker.observeUberWindows(List.of(4), 100);
        tracker.observePage(UberPageContextDetector.Page.HOME, 4, 100);
        tracker.observePage(UberPageContextDetector.Page.UNKNOWN, 4, 200);
        OfferContextEvidence evidence = new OfferContextEvidence(true, true, true,
                Set.of("offered_amount", "category", "pickup_distance", "trip_time"));

        assertEquals(UberPageContextDetector.Page.UNKNOWN, tracker.observed());
        assertNull(OverlayDisplayAuthorizationPolicy.rejectionReason(
                allowed(tracker.authorize(evidence, 250, 4).allowed())));
    }

    @Test public void initialUnknownStillRequiresStrongIndependentEvidence() {
        UberPageContextTracker tracker = new UberPageContextTracker();
        tracker.observeUberWindows(List.of(4), 100);
        tracker.observePage(UberPageContextDetector.Page.UNKNOWN, 4, 100);
        OfferContextEvidence weak = new OfferContextEvidence(true, true, false,
                Set.of("offered_amount", "category", "trip_distance"));

        assertEquals("page_context_not_authorized", OverlayDisplayAuthorizationPolicy.rejectionReason(
                allowed(tracker.authorize(weak, 150, 4).allowed())));
    }

    @Test public void confirmedOtherTabBlocksEvenWhenOfferParserAccepted() {
        UberPageContextTracker tracker = new UberPageContextTracker();
        tracker.observeUberWindows(List.of(4), 100);
        tracker.observePage(UberPageContextDetector.Page.OTHER, 4, 100);
        OfferContextEvidence strong = new OfferContextEvidence(true, true, true,
                Set.of("offered_amount", "category", "pickup_distance", "trip_time"));

        assertEquals("page_context_not_authorized", OverlayDisplayAuthorizationPolicy.rejectionReason(
                allowed(tracker.authorize(strong, 150, 4).allowed())));
    }

    @Test public void navigationAfterOfferAuthorizationRevokesBeforeDisplay() {
        UberPageContextTracker tracker = new UberPageContextTracker();
        tracker.observeUberWindows(List.of(4), 100);
        tracker.observePage(UberPageContextDetector.Page.HOME, 4, 100);
        OfferContextEvidence evidence = new OfferContextEvidence(true, true, true,
                Set.of("offered_amount", "category", "pickup_distance", "trip_time"));
        assertTrue(tracker.authorize(evidence, 150, 4).allowed());

        tracker.observePage(UberPageContextDetector.Page.OTHER, 4, 200);
        boolean currentPageAuthorized = tracker.authorize(evidence, 250, 4).allowed();

        assertEquals("page_context_not_authorized", OverlayDisplayAuthorizationPolicy.rejectionReason(
                allowed(currentPageAuthorized)));
    }

    @Test public void staleSessionOfferOrAuthorizationCannotBeDisplayed() {
        assertEquals("offer_session_changed", OverlayDisplayAuthorizationPolicy.rejectionReason(
                new OverlayDisplayAuthorizationPolicy.State(true, true, true, true, true, true,
                        false, true, true, false, true, true)));
        assertEquals("offer_identity_changed", OverlayDisplayAuthorizationPolicy.rejectionReason(
                new OverlayDisplayAuthorizationPolicy.State(true, true, true, true, true, true,
                        false, true, true, true, false, true)));
        assertEquals("offer_authorization_revoked", OverlayDisplayAuthorizationPolicy.rejectionReason(
                new OverlayDisplayAuthorizationPolicy.State(true, true, true, true, true, true,
                        false, true, true, true, true, false)));
    }

    @Test public void externalAppAndStaleForegroundSnapshotBlockDisplay() {
        assertEquals("uber_not_foreground", OverlayDisplayAuthorizationPolicy.rejectionReason(
                new OverlayDisplayAuthorizationPolicy.State(true, true, true, true, true, true,
                        true, true, true, true, true, true)));
        assertEquals("uber_foreground_authorization_stale", OverlayDisplayAuthorizationPolicy.rejectionReason(
                new OverlayDisplayAuthorizationPolicy.State(true, true, true, true, false, true,
                        false, true, true, true, true, true)));
    }

    @Test public void monitoringTokenAndServiceMustRemainValidUntilDraw() {
        assertEquals("monitoring_disabled", OverlayDisplayAuthorizationPolicy.rejectionReason(
                new OverlayDisplayAuthorizationPolicy.State(false, true, true, true, true, true,
                        false, true, true, true, true, true)));
        assertEquals("monitoring_authorization_revoked", OverlayDisplayAuthorizationPolicy.rejectionReason(
                new OverlayDisplayAuthorizationPolicy.State(true, false, true, true, true, true,
                        false, true, true, true, true, true)));
        assertEquals("service_not_operational", OverlayDisplayAuthorizationPolicy.rejectionReason(
                new OverlayDisplayAuthorizationPolicy.State(true, true, false, true, true, true,
                        false, true, true, true, true, true)));
    }

    @Test public void missingOfferOrUberForegroundCannotKeepCardVisible() {
        assertEquals("active_offer_missing", OverlayDisplayAuthorizationPolicy.rejectionReason(
                new OverlayDisplayAuthorizationPolicy.State(true, true, true, true, true, true,
                        false, true, false, true, true, true)));
        assertEquals("uber_not_foreground", OverlayDisplayAuthorizationPolicy.rejectionReason(
                new OverlayDisplayAuthorizationPolicy.State(true, true, true, true, true, false,
                        false, true, true, true, true, true)));
    }

    private static OverlayDisplayAuthorizationPolicy.State allowed(boolean pageAllowed) {
        return new OverlayDisplayAuthorizationPolicy.State(true, true, true, true, true, true,
                false, pageAllowed, true, true, true, true);
    }
}
