package com.driverassistant.calculator;

import com.driverassistant.config.ThresholdConfig;
import com.driverassistant.domain.ClassificationResult;
import com.driverassistant.domain.ClassificationStrategy;
import com.driverassistant.domain.Indicator;
import com.driverassistant.domain.RideMetrics;
import com.driverassistant.domain.Signal;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public final class ClassificationServiceTest {
    private final ClassificationService service = new ClassificationService();

    @Test public void appliesRedYellowGreenBoundaries() {
        ThresholdConfig config = ThresholdConfig.defaults();
        assertEquals(Signal.RED, classify(1.39, 40.0, 4.9, config).indicators().get(Indicator.EARNINGS_PER_KM).signal());
        assertEquals(Signal.YELLOW, classify(1.40, 40.0, 4.9, config).indicators().get(Indicator.EARNINGS_PER_KM).signal());
        assertEquals(Signal.YELLOW, classify(1.79, 40.0, 4.9, config).indicators().get(Indicator.EARNINGS_PER_KM).signal());
        assertEquals(Signal.GREEN, classify(1.80, 40.0, 4.9, config).indicators().get(Indicator.EARNINGS_PER_KM).signal());
    }

    @Test public void defaultStrategyUsesWorstEnabledIndicator() {
        ClassificationResult result = classify(2.0, 20.0, 5.0, ThresholdConfig.defaults());
        assertEquals(ClassificationStrategy.WORST_ENABLED, ThresholdConfig.defaults().strategy());
        assertEquals(Signal.RED, result.overallSignal());
    }

    @Test public void financialGreenAllowsKnownYellowIndicators() {
        ThresholdConfig config = config(ClassificationStrategy.FINANCIAL_GREEN,
                true, true, true);
        ClassificationResult result = classify(2.0, 35.0, 4.6, config);
        assertEquals(Signal.GREEN, result.overallSignal());
        assertFalse(result.incomplete());
    }

    @Test public void financialGreenDoesNotIgnoreUnknownEnabledIndicators() {
        ThresholdConfig config = config(ClassificationStrategy.FINANCIAL_GREEN,
                true, true, true);
        ClassificationResult result = service.classify(new RideMetrics(6.0, 30.0, 2.0, 40.0), null, config);
        assertEquals(Signal.UNKNOWN, result.overallSignal());
        assertTrue(result.incomplete());
    }

    @Test public void classifiesHourAndRatingAtExactBoundaries() {
        ThresholdConfig config = ThresholdConfig.defaults();
        ClassificationResult atRed = classify(1.8, 30.0, 4.3, config);
        assertEquals(Signal.YELLOW, atRed.indicators().get(Indicator.EARNINGS_PER_HOUR).signal());
        assertEquals(Signal.YELLOW, atRed.indicators().get(Indicator.PASSENGER_RATING).signal());
        ClassificationResult atGreen = classify(1.8, 40.0, 4.9, config);
        assertEquals(Signal.GREEN, atGreen.indicators().get(Indicator.EARNINGS_PER_HOUR).signal());
        assertEquals(Signal.GREEN, atGreen.indicators().get(Indicator.PASSENGER_RATING).signal());
    }

    @Test public void disabledIndicatorsDoNotAffectOverallClassification() {
        ThresholdConfig config = config(ClassificationStrategy.WORST_ENABLED,
                true, false, false);
        ClassificationResult result = classify(2.0, 5.0, 0.0, config);
        assertEquals(Signal.GREEN, result.overallSignal());
        assertFalse(result.indicators().get(Indicator.EARNINGS_PER_HOUR).enabled());
        assertEquals(Signal.UNKNOWN, result.indicators().get(Indicator.EARNINGS_PER_HOUR).signal());
        assertFalse(result.incomplete());
    }

    @Test public void doesNotConcludeOverallClassificationFromPassengerRatingAlone() {
        ThresholdConfig config = config(ClassificationStrategy.WORST_ENABLED,
                false, false, true);
        ClassificationResult result = service.classify(new RideMetrics(null, null, null, null), 5.0, config);
        assertEquals(Signal.UNKNOWN, result.overallSignal());
        assertTrue(result.incomplete());
        assertEquals(Signal.GREEN, result.indicators().get(Indicator.PASSENGER_RATING).signal());
    }

    @Test public void missingEnabledValuesAreUnknownAndMarkClassificationIncomplete() {
        ClassificationResult result = service.classify(new RideMetrics(null, null, null, null), null,
                ThresholdConfig.defaults());
        assertEquals(Signal.UNKNOWN, result.overallSignal());
        assertTrue(result.incomplete());
    }

    @Test public void individualOnlyStrategyDoesNotCreateOverallSignal() {
        ClassificationResult result = classify(2.0, 40.0, 4.9,
                config(ClassificationStrategy.INDIVIDUAL_ONLY, true, true, true));
        assertTrue(result.individualOnly());
        assertEquals(Signal.UNKNOWN, result.overallSignal());
        assertFalse(result.incomplete());
    }

    @Test public void individualOnlyStrategyMarksUnavailableIndicatorsIncomplete() {
        ClassificationResult result = service.classify(new RideMetrics(6.0, null, 2.0, null), null,
                config(ClassificationStrategy.INDIVIDUAL_ONLY, true, true, true));
        assertTrue(result.individualOnly());
        assertTrue(result.incomplete());
    }

    @Test public void invalidThresholdPairsAreRejected() {
        assertFalse(new ThresholdConfig(-1, 2, 20, 30, 3, 5,
                true, true, true, ClassificationStrategy.WORST_ENABLED).isValid());
        assertFalse(new ThresholdConfig(2, 1, 20, 30, 3, 5,
                true, true, true, ClassificationStrategy.WORST_ENABLED).isValid());
        assertFalse(new ThresholdConfig(1, 2, 20, 30, 3, 5.1,
                true, true, true, ClassificationStrategy.WORST_ENABLED).isValid());
    }

    @Test public void pickupDistanceUsesInverseDefaultBoundaries() {
        ThresholdConfig config = ThresholdConfig.defaults();
        for (double value : new double[]{0.0, 0.8, 2.9, 3.0}) {
            assertEquals(Signal.GREEN, pickup(value, config).indicators()
                    .get(Indicator.PICKUP_DISTANCE).signal());
        }
        for (double value : new double[]{3.01, 4.0, 5.0}) {
            assertEquals(Signal.YELLOW, pickup(value, config).indicators()
                    .get(Indicator.PICKUP_DISTANCE).signal());
        }
        for (double value : new double[]{5.01, 8.0}) {
            assertEquals(Signal.RED, pickup(value, config).indicators()
                    .get(Indicator.PICKUP_DISTANCE).signal());
        }
    }

    @Test public void invalidPickupDistanceIsUnavailable() {
        for (Double value : new Double[]{null, -0.01, Double.NaN,
                Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
            ClassificationResult result = pickup(value, ThresholdConfig.defaults());
            assertEquals(Signal.UNKNOWN, result.indicators().get(Indicator.PICKUP_DISTANCE).signal());
            assertNull(result.indicators().get(Indicator.PICKUP_DISTANCE).value());
            assertTrue(result.incomplete());
        }
    }

    @Test public void customAndEqualPickupLimitsAreDeterministic() {
        ThresholdConfig custom = withPickup(2.0, 4.0, true, ClassificationStrategy.WORST_ENABLED,
                true, true, true);
        assertEquals(Signal.GREEN, pickup(2.0, custom).indicators().get(Indicator.PICKUP_DISTANCE).signal());
        assertEquals(Signal.YELLOW, pickup(2.01, custom).indicators().get(Indicator.PICKUP_DISTANCE).signal());
        assertEquals(Signal.YELLOW, pickup(4.0, custom).indicators().get(Indicator.PICKUP_DISTANCE).signal());
        assertEquals(Signal.RED, pickup(4.01, custom).indicators().get(Indicator.PICKUP_DISTANCE).signal());

        ThresholdConfig equal = withPickup(3.0, 3.0, true, ClassificationStrategy.WORST_ENABLED,
                true, true, true);
        assertEquals(Signal.GREEN, pickup(3.0, equal).indicators().get(Indicator.PICKUP_DISTANCE).signal());
        assertEquals(Signal.RED, pickup(3.001, equal).indicators().get(Indicator.PICKUP_DISTANCE).signal());
    }

    @Test public void invalidPickupLimitPairsAreRejected() {
        assertFalse(withPickup(-1.0, 5.0, true, ClassificationStrategy.WORST_ENABLED,
                true, true, true).isValid());
        assertFalse(withPickup(3.0, Double.NaN, true, ClassificationStrategy.WORST_ENABLED,
                true, true, true).isValid());
        assertFalse(withPickup(5.0, 4.0, true, ClassificationStrategy.WORST_ENABLED,
                true, true, true).isValid());
    }

    @Test public void disabledPickupIndicatorDoesNotAffectOverallOrCompleteness() {
        ThresholdConfig config = withPickup(3.0, 5.0, false, ClassificationStrategy.WORST_ENABLED,
                true, true, true);
        ClassificationResult missing = pickup(null, config);
        assertFalse(missing.indicators().get(Indicator.PICKUP_DISTANCE).enabled());
        assertEquals(Signal.UNKNOWN, missing.indicators().get(Indicator.PICKUP_DISTANCE).signal());
        assertEquals(Signal.GREEN, missing.overallSignal());
        assertFalse(missing.incomplete());

        ClassificationResult farPickup = pickup(20.0, config);
        assertEquals(Signal.GREEN, farPickup.overallSignal());
        assertFalse(farPickup.incomplete());
    }

    @Test public void worstEnabledStrategyIncludesPickupDistance() {
        ThresholdConfig config = withPickup(3.0, 5.0, true, ClassificationStrategy.WORST_ENABLED,
                true, true, true);
        assertEquals(Signal.GREEN, pickup(3.0, config).overallSignal());
        assertEquals(Signal.YELLOW, pickup(4.0, config).overallSignal());
        assertEquals(Signal.RED, pickup(6.0, config).overallSignal());
        assertEquals(Signal.UNKNOWN, pickup(null, config).overallSignal());
    }

    @Test public void financialGreenIgnoresGreenAndYellowPickupButRedStillWins() {
        ThresholdConfig config = withPickup(3.0, 5.0, true, ClassificationStrategy.FINANCIAL_GREEN,
                true, true, true);
        assertEquals(Signal.GREEN, pickup(2.0, config).overallSignal());
        assertEquals(Signal.GREEN, pickup(4.0, config).overallSignal());
        assertEquals(Signal.RED, pickup(6.0, config).overallSignal());
        assertEquals(Signal.UNKNOWN, pickup(null, config).overallSignal());
    }

    @Test public void individualOnlyReportsPickupWithoutCreatingOverallSignal() {
        ThresholdConfig config = withPickup(3.0, 5.0, true, ClassificationStrategy.INDIVIDUAL_ONLY,
                true, true, true);
        ClassificationResult result = pickup(2.0, config);
        assertTrue(result.individualOnly());
        assertEquals(Signal.GREEN, result.indicators().get(Indicator.PICKUP_DISTANCE).signal());
        assertEquals(Signal.UNKNOWN, result.overallSignal());
    }

    @Test public void pickupAloneDoesNotCreateOverallFinancialConclusion() {
        ThresholdConfig config = withPickup(3.0, 5.0, true, ClassificationStrategy.WORST_ENABLED,
                false, false, false);
        ClassificationResult result = pickup(2.0, config);
        assertEquals(Signal.GREEN, result.indicators().get(Indicator.PICKUP_DISTANCE).signal());
        assertEquals(Signal.UNKNOWN, result.overallSignal());
        assertTrue(result.incomplete());
    }

    @Test public void pickupIndicatorIsNotFinancial() {
        assertFalse(Indicator.PICKUP_DISTANCE.isFinancial());
    }

    private ClassificationResult classify(double perKm, double perHour, double rating, ThresholdConfig config) {
        return service.classify(new RideMetrics(10.0, 60.0, perKm, perHour), rating, 2.0, config);
    }

    private ClassificationResult pickup(Double pickupKm, ThresholdConfig config) {
        return service.classify(new RideMetrics(10.0, 60.0, 2.0, 40.0), 4.9, pickupKm, config);
    }

    private static ThresholdConfig config(ClassificationStrategy strategy,
                                          boolean perKm, boolean perHour, boolean rating) {
        return new ThresholdConfig(1.4, 1.8, 30, 40, 4.3, 4.9,
                perKm, perHour, rating, strategy);
    }

    private static ThresholdConfig withPickup(double greenUpTo, double redAbove, boolean pickupEnabled,
                                              ClassificationStrategy strategy,
                                              boolean perKm, boolean perHour, boolean rating) {
        return new ThresholdConfig(1.4, 1.8, 30, 40, 4.3, 4.9,
                perKm, perHour, rating, strategy, greenUpTo, redAbove, pickupEnabled);
    }
}
