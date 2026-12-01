package com.driverassistant.parser;

import java.util.LinkedHashSet;
import java.util.Set;

/** Privacy-safe structural evidence used when the Uber tab labels are temporarily unavailable. */
public record OfferContextEvidence(boolean parserAccepted, boolean explicitOfferCue,
                                   boolean structuredOfferCard, Set<String> foundFields) {
    public OfferContextEvidence {
        foundFields = Set.copyOf(foundFields == null ? Set.of() : foundFields);
    }

    public static OfferContextEvidence none() {
        return new OfferContextEvidence(false, false, false, Set.of());
    }

    public static OfferContextEvidence fromAcceptedParse(boolean explicitOfferCue,
                                                         boolean structuredOfferCard,
                                                         Set<String> foundFields) {
        return new OfferContextEvidence(true, explicitOfferCue, structuredOfferCard, foundFields);
    }

    public OfferContextEvidence merge(OfferContextEvidence other) {
        if (other == null) return this;
        Set<String> fields = new LinkedHashSet<>(foundFields);
        fields.addAll(other.foundFields);
        return new OfferContextEvidence(parserAccepted || other.parserAccepted,
                explicitOfferCue || other.explicitOfferCue,
                structuredOfferCard || other.structuredOfferCard, fields);
    }

    /** Strong enough to bootstrap authorization when no Home tab was confirmed in this session. */
    public boolean isStrongIndependentOffer() {
        int routeFields = 0;
        for (String field : Set.of("pickup_distance", "pickup_time", "trip_distance", "trip_time")) {
            if (foundFields.contains(field)) routeFields++;
        }
        return parserAccepted && (explicitOfferCue || structuredOfferCard)
                && foundFields.contains("offered_amount") && foundFields.contains("category")
                && routeFields >= 2;
    }

    public int routeFieldCount() {
        int count = 0;
        for (String field : Set.of("pickup_distance", "pickup_time", "trip_distance", "trip_time")) {
            if (foundFields.contains(field)) count++;
        }
        return count;
    }
}
