package com.driverassistant.config;

import com.driverassistant.domain.ClassificationStrategy;

import java.util.ArrayList;
import java.util.List;

/** Limites configuráveis. Os valores padrão são parâmetros iniciais da POC. */
public final class ThresholdConfig {
    public static final double DEFAULT_PICKUP_DISTANCE_GREEN_UP_TO = 3.0;
    public static final double DEFAULT_PICKUP_DISTANCE_RED_ABOVE = 5.0;
    public static final boolean DEFAULT_PICKUP_DISTANCE_ENABLED = true;

    private final double perKmRedBelow;
    private final double perKmGreenFrom;
    private final double perHourRedBelow;
    private final double perHourGreenFrom;
    private final double ratingRedBelow;
    private final double ratingGreenFrom;
    private final boolean perKmEnabled;
    private final boolean perHourEnabled;
    private final boolean ratingEnabled;
    private final double pickupDistanceGreenUpTo;
    private final double pickupDistanceRedAbove;
    private final boolean pickupDistanceEnabled;
    private final ClassificationStrategy strategy;

    public ThresholdConfig(double perKmRedBelow, double perKmGreenFrom,
                           double perHourRedBelow, double perHourGreenFrom,
                           double ratingRedBelow, double ratingGreenFrom,
                           boolean perKmEnabled, boolean perHourEnabled,
                           boolean ratingEnabled, ClassificationStrategy strategy) {
        this(perKmRedBelow, perKmGreenFrom, perHourRedBelow, perHourGreenFrom,
                ratingRedBelow, ratingGreenFrom, perKmEnabled, perHourEnabled, ratingEnabled,
                strategy, DEFAULT_PICKUP_DISTANCE_GREEN_UP_TO, DEFAULT_PICKUP_DISTANCE_RED_ABOVE,
                DEFAULT_PICKUP_DISTANCE_ENABLED);
    }

    public ThresholdConfig(double perKmRedBelow, double perKmGreenFrom,
                           double perHourRedBelow, double perHourGreenFrom,
                           double ratingRedBelow, double ratingGreenFrom,
                           boolean perKmEnabled, boolean perHourEnabled,
                           boolean ratingEnabled, ClassificationStrategy strategy,
                           double pickupDistanceGreenUpTo, double pickupDistanceRedAbove,
                           boolean pickupDistanceEnabled) {
        this.perKmRedBelow = perKmRedBelow;
        this.perKmGreenFrom = perKmGreenFrom;
        this.perHourRedBelow = perHourRedBelow;
        this.perHourGreenFrom = perHourGreenFrom;
        this.ratingRedBelow = ratingRedBelow;
        this.ratingGreenFrom = ratingGreenFrom;
        this.perKmEnabled = perKmEnabled;
        this.perHourEnabled = perHourEnabled;
        this.ratingEnabled = ratingEnabled;
        this.pickupDistanceGreenUpTo = pickupDistanceGreenUpTo;
        this.pickupDistanceRedAbove = pickupDistanceRedAbove;
        this.pickupDistanceEnabled = pickupDistanceEnabled;
        this.strategy = strategy == null ? ClassificationStrategy.WORST_ENABLED : strategy;
    }

    public static ThresholdConfig defaults() {
        return new ThresholdConfig(1.40, 1.80, 30.00, 40.00, 4.30, 4.90,
                true, true, true, ClassificationStrategy.WORST_ENABLED,
                DEFAULT_PICKUP_DISTANCE_GREEN_UP_TO, DEFAULT_PICKUP_DISTANCE_RED_ABOVE,
                DEFAULT_PICKUP_DISTANCE_ENABLED);
    }

    public List<String> validationErrors() {
        List<String> errors = new ArrayList<>();
        validatePair("ganho por km", perKmRedBelow, perKmGreenFrom, errors);
        validatePair("ganho por hora", perHourRedBelow, perHourGreenFrom, errors);
        validatePair("nota do passageiro", ratingRedBelow, ratingGreenFrom, errors);
        if (ratingRedBelow > 5 || ratingGreenFrom > 5) {
            errors.add("nota do passageiro: os limites devem estar entre 0 e 5.");
        }
        if (!Double.isFinite(pickupDistanceGreenUpTo) || !Double.isFinite(pickupDistanceRedAbove)
                || pickupDistanceGreenUpTo < 0 || pickupDistanceRedAbove < 0) {
            errors.add("distância até o passageiro: informe limites numéricos não negativos.");
        } else if (pickupDistanceRedAbove < pickupDistanceGreenUpTo) {
            errors.add("distância até o passageiro: o limite vermelho deve ser maior ou igual ao verde.");
        }
        return errors;
    }

    private static void validatePair(String name, double red, double green, List<String> errors) {
        if (!Double.isFinite(red) || !Double.isFinite(green) || red < 0 || green < 0) {
            errors.add(name + ": informe limites numéricos não negativos.");
        } else if (green < red) {
            errors.add(name + ": o limite verde deve ser maior ou igual ao limite vermelho.");
        }
    }

    public boolean isValid() { return validationErrors().isEmpty(); }
    public double perKmRedBelow() { return perKmRedBelow; }
    public double perKmGreenFrom() { return perKmGreenFrom; }
    public double perHourRedBelow() { return perHourRedBelow; }
    public double perHourGreenFrom() { return perHourGreenFrom; }
    public double ratingRedBelow() { return ratingRedBelow; }
    public double ratingGreenFrom() { return ratingGreenFrom; }
    public boolean perKmEnabled() { return perKmEnabled; }
    public boolean perHourEnabled() { return perHourEnabled; }
    public boolean ratingEnabled() { return ratingEnabled; }
    public double pickupDistanceGreenUpTo() { return pickupDistanceGreenUpTo; }
    public double pickupDistanceRedAbove() { return pickupDistanceRedAbove; }
    public boolean pickupDistanceEnabled() { return pickupDistanceEnabled; }
    public ClassificationStrategy strategy() { return strategy; }
}
