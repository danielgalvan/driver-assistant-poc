package com.driverassistant.lifecycle;

import com.driverassistant.parser.OfferContextEvidence;
import com.driverassistant.parser.AccessibilityNode;
import com.driverassistant.parser.OfferParser;

import org.junit.Test;

import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Synthetic, anonymized regression cases based on the 2026-11-30 capture shape. */
public final class UberPageContextTrackerTest {
    private static final long GAP = UberPageContextTracker.DEFAULT_WINDOW_CONTINUITY_MILLIS;
    private final OfferParser parser = new OfferParser();

    @Test public void homeThenUnknownAllowsValidOfferAndShowsWhyOldGateFailed() {
        UberPageContextTracker tracker = homeThenUnknown();
        UberPageContextTracker.AuthorizationDecision decision = tracker.authorize(validEvidence(), 1_200, 11);

        assertFalse("legacy `page == HOME` gate rejected UNKNOWN", tracker.observed() == UberPageContextDetector.Page.HOME);
        assertTrue(decision.allowed());
        assertEquals("home_context_inherited_with_uber_window_continuity", decision.reason());
    }

    @Test public void homeThenUnknownAllowsParserAcceptedPartialOffer() {
        UberPageContextTracker tracker = homeThenUnknown();
        assertTrue(tracker.authorize(partialEvidence(), 1_300, 11).allowed());
    }

    @Test public void prolongedUnknownIsAllowedWhileUberWindowContinuityIsObserved() {
        UberPageContextTracker tracker = homeThenUnknown();
        for (long time = 8_000; time <= 80_000; time += 8_000) {
            tracker.observeUberWindows(List.of(11), time);
            tracker.observePage(UberPageContextDetector.Page.UNKNOWN, 11, time);
        }
        assertTrue(tracker.authorize(partialEvidence(), 80_500, 11).allowed());
        assertEquals(79_500, tracker.authorize(partialEvidence(), 80_500, 11).lastConfirmedAgeMillis());
    }

    @Test public void homeThenOtherBlocksAndInvalidatesInheritedHome() {
        UberPageContextTracker tracker = homeThenUnknown();
        tracker.observePage(UberPageContextDetector.Page.OTHER, 11, 1_300);
        assertFalse(tracker.authorize(validEvidence(), 1_400, 11).allowed());
        assertEquals(UberPageContextDetector.Page.OTHER, tracker.effective(1_400));
    }

    @Test public void otherThenUnknownRemainsBlocked() {
        UberPageContextTracker tracker = new UberPageContextTracker();
        tracker.observeUberWindows(List.of(11), 1_000);
        tracker.observePage(UberPageContextDetector.Page.OTHER, 11, 1_000);
        tracker.observePage(UberPageContextDetector.Page.UNKNOWN, 11, 1_100);
        assertFalse(tracker.authorize(strongEvidence(), 1_200, 11).allowed());
    }

    @Test public void otherThenExplicitHomeAllowsValidOffer() {
        UberPageContextTracker tracker = new UberPageContextTracker();
        tracker.observeUberWindows(List.of(11), 1_000);
        tracker.observePage(UberPageContextDetector.Page.OTHER, 11, 1_000);
        tracker.observePage(UberPageContextDetector.Page.HOME, 11, 1_100);
        assertTrue(tracker.authorize(validEvidence(), 1_200, 11).allowed());
    }

    @Test public void unknownInitialAllowsOnlyStrongIndependentOfferEvidence() {
        UberPageContextTracker tracker = unknownWithUberWindow();
        UberPageContextTracker.AuthorizationDecision decision = tracker.authorize(strongEvidence(), 1_100, 11);
        assertTrue(decision.allowed());
        assertEquals("strong_independent_offer_evidence", decision.reason());
    }

    @Test public void unknownInitialRejectsInsufficientEvidence() {
        UberPageContextTracker tracker = unknownWithUberWindow();
        assertFalse(tracker.authorize(partialEvidence(), 1_100, 11).allowed());
        assertEquals("unknown_context_evidence_insufficient",
                tracker.authorize(partialEvidence(), 1_100, 11).reason());
    }

    @Test public void unknownMapDynamicCandidateIsRejectedByParserAndTracker() {
        var result = parseResult("Mapa", "+R$ 10,00", "Bônus por região");
        assertFalse(result.accepted());
        assertFalse(unknownWithUberWindow().authorize(result.contextEvidence(), 1_100, 11).allowed());
    }

    @Test public void unknownMissionsAndAccumulatedEarningsAreNotOfferEvidence() {
        var result = parseResult("Missões", "Ganhos acumulados R$ 150,00", "UberX");
        assertFalse(result.accepted());
        assertFalse(unknownWithUberWindow().authorize(result.contextEvidence(), 1_100, 11).allowed());
    }

    @Test public void internalUberWindowIdChangeDoesNotBreakHomeContinuity() {
        UberPageContextTracker tracker = homeThenUnknown();
        var observation = tracker.observeUberWindows(List.of(22), 1_300);
        tracker.observePage(UberPageContextDetector.Page.UNKNOWN, 22, 1_300);
        assertTrue(observation.internalWindowChanged());
        assertTrue(tracker.authorize(validEvidence(), 1_400, 22).allowed());
    }

    @Test public void leavingUberLongerThanContinuityWindowInvalidatesInheritedHome() {
        UberPageContextTracker tracker = homeThenUnknown();
        assertTrue(tracker.expireContinuityIfNeeded(1_100 + GAP + 1));
        tracker.observeUberWindows(List.of(22), 1_100 + GAP + 2);
        assertFalse(tracker.authorize(partialEvidence(), 1_100 + GAP + 3, 22).allowed());
        assertEquals("uber_window_continuity_gap", tracker.authorize(partialEvidence(), 1_100 + GAP + 3, 22)
                .invalidationReason());
    }

    @Test public void returningToUberRequiresFreshHomeConfirmationAfterContinuityBreak() {
        UberPageContextTracker tracker = homeThenUnknown();
        tracker.expireContinuityIfNeeded(1_100 + GAP + 1);
        tracker.observeUberWindows(List.of(22), 1_100 + GAP + 2);
        tracker.observePage(UberPageContextDetector.Page.UNKNOWN, 22, 1_100 + GAP + 3);
        assertFalse(tracker.authorize(partialEvidence(), 1_100 + GAP + 4, 22).allowed());
        tracker.observePage(UberPageContextDetector.Page.HOME, 22, 1_100 + GAP + 5);
        assertTrue(tracker.authorize(partialEvidence(), 1_100 + GAP + 6, 22).allowed());
    }

    @Test public void consecutiveOffersRemainAuthorizedWithoutAVisibleGap() {
        UberPageContextTracker tracker = homeThenUnknown();
        assertTrue(tracker.authorize(validEvidence(), 1_200, 11).allowed());
        assertTrue(tracker.authorize(validEvidence(), 1_300, 11).allowed());
    }

    @Test public void validOfferDoesNotRequirePassengerRating() {
        OfferContextEvidence noRating = new OfferContextEvidence(true, true, false,
                Set.of("offered_amount", "category", "pickup_distance", "trip_time"));
        assertTrue(unknownWithUberWindow().authorize(noRating, 1_100, 11).allowed());
    }

    @Test public void temporaryScreenshotFailureDoesNotInvalidateAccessibilityContext() {
        UberPageContextTracker tracker = homeThenUnknown();
        tracker.observeUberWindows(List.of(11), 2_000); // Capture source can fail; Uber window remains present.
        assertTrue(tracker.authorize(partialEvidence(), 2_100, 11).allowed());
    }

    @Test public void anonymizedThirtyNovemberOfferShapeReproducesUnknownContextRegression() {
        var result = parseResult("Priority", "R$ 15,08", "Selecionar",
                "5 min (0,6 km) até embarque", "25 min (8,2 km) viagem");
        assertTrue("synthetic sanitized capture fixture should parse", result.accepted());
        assertTrue(result.contextEvidence().isStrongIndependentOffer());

        UberPageContextTracker tracker = homeThenUnknown();
        var decision = tracker.authorize(result.contextEvidence(), 1_250, 11);
        assertTrue(decision.allowed());
        assertEquals(UberPageContextDetector.Page.UNKNOWN, decision.observed());
        assertEquals(UberPageContextDetector.Page.HOME, decision.lastConfirmed());
        assertEquals(UberPageContextDetector.Page.HOME, decision.effective());
    }

    private UberPageContextTracker homeThenUnknown() {
        UberPageContextTracker tracker = new UberPageContextTracker();
        tracker.observeUberWindows(List.of(11), 1_000);
        tracker.observePage(UberPageContextDetector.Page.HOME, 11, 1_000);
        tracker.observeUberWindows(List.of(11), 1_100);
        tracker.observePage(UberPageContextDetector.Page.UNKNOWN, 11, 1_100);
        return tracker;
    }

    private UberPageContextTracker unknownWithUberWindow() {
        UberPageContextTracker tracker = new UberPageContextTracker();
        tracker.observeUberWindows(List.of(11), 1_000);
        tracker.observePage(UberPageContextDetector.Page.UNKNOWN, 11, 1_000);
        return tracker;
    }

    private static OfferContextEvidence validEvidence() { return strongEvidence(); }

    private static OfferContextEvidence strongEvidence() {
        return new OfferContextEvidence(true, true, true,
                Set.of("offered_amount", "category", "pickup_distance", "pickup_time",
                        "trip_distance", "trip_time"));
    }

    private static OfferContextEvidence partialEvidence() {
        return new OfferContextEvidence(true, true, false,
                Set.of("offered_amount", "category", "trip_distance"));
    }

    private com.driverassistant.parser.OfferParseResult parseResult(String... texts) {
        java.util.ArrayList<AccessibilityNode> nodes = new java.util.ArrayList<>();
        for (int i = 0; i < texts.length; i++) nodes.add(AccessibilityNode.textOnly(texts[i], i));
        return parser.parseNodes(nodes);
    }
}
