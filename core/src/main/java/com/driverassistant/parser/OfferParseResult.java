package com.driverassistant.parser;

import com.driverassistant.domain.TripOffer;

import java.util.Collections;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;

/** Parsing outcome with privacy-safe field diagnostics. */
public final class OfferParseResult {
    private final TripOffer offer;
    private final String rejectionReason;
    private final Set<String> foundFields;
    private final Set<String> unavailableFields;
    private final List<String> diagnosticTrace;
    private final OfferContextEvidence contextEvidence;

    public OfferParseResult(TripOffer offer, String rejectionReason,
                            Set<String> foundFields, Set<String> unavailableFields) {
        this(offer, rejectionReason, foundFields, unavailableFields, List.of());
    }

    public OfferParseResult(TripOffer offer, String rejectionReason,
                            Set<String> foundFields, Set<String> unavailableFields,
                            List<String> diagnosticTrace) {
        this(offer, rejectionReason, foundFields, unavailableFields, diagnosticTrace,
                OfferContextEvidence.none());
    }

    public OfferParseResult(TripOffer offer, String rejectionReason,
                            Set<String> foundFields, Set<String> unavailableFields,
                            List<String> diagnosticTrace, OfferContextEvidence contextEvidence) {
        this.offer = offer;
        this.rejectionReason = rejectionReason;
        this.foundFields = Collections.unmodifiableSet(new LinkedHashSet<>(foundFields));
        this.unavailableFields = Collections.unmodifiableSet(new LinkedHashSet<>(unavailableFields));
        this.diagnosticTrace = List.copyOf(diagnosticTrace == null ? List.of() : diagnosticTrace);
        this.contextEvidence = contextEvidence == null ? OfferContextEvidence.none() : contextEvidence;
    }

    public TripOffer offer() { return offer; }
    public String rejectionReason() { return rejectionReason; }
    public Set<String> foundFields() { return foundFields; }
    public Set<String> unavailableFields() { return unavailableFields; }
    public List<String> diagnosticTrace() { return diagnosticTrace; }
    public OfferContextEvidence contextEvidence() { return contextEvidence; }
    public boolean accepted() { return offer != null; }
}
