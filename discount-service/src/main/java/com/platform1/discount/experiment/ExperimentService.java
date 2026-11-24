package com.platform1.discount.experiment;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * Decides which variant, if any, a user is in, and records that the user was exposed to it.
 *
 * <p>Callers must record the exposure as soon as the user is assigned, BEFORE doing the work the variant changes
 * ("intent to treat"). If the exposure were recorded only after a successful response, any variant-specific failure
 * would silently remove users from that variant only: the arms would no longer be comparable, and the
 * sample-ratio-mismatch check would be the only thing to notice.
 */
@Service
public class ExperimentService {

    /** The user's experiment and variant for one request. */
    public record Assignment(String experimentId, Variant variant) {}

    private final ExperimentCatalog catalog;
    private final ExposureLogger exposures;
    private final MeterRegistry metrics;

    public ExperimentService(ExperimentCatalog catalog, ExposureLogger exposures, MeterRegistry metrics) {
        this.catalog = catalog;
        this.exposures = exposures;
        this.metrics = metrics;
    }

    /** Pure function of (user, current definition): no I/O on the warm path and no stored assignment. */
    public Optional<Assignment> assign(String userId) {
        return catalog.running().flatMap(e -> e.assign(userId).map(v -> new Assignment(e.experimentId(), v)));
    }

    /**
     * Never blocks or throws (see {@link ExposureLogger#record}). Two counters per variant:
     * {@code experiment.requests} counts evaluate calls (traffic per variant), and {@code experiment.users} counts new
     * (experiment, user) pairs on this instance, which is what a live split check needs: a variant that makes users
     * browse more would skew the request counts without any real sample-ratio mismatch. Across N instances a user can
     * be counted once per instance, equally in every variant. The exposure table remains the record for analysis.
     */
    public void recordExposure(String userId, Assignment assignment, Instant now) {
        String experiment = assignment.experimentId(), variant = assignment.variant().name();
        metrics.counter("experiment.requests", "experiment", experiment, "variant", variant).increment();
        if (exposures.record(new Exposure(userId, experiment, variant, now))) {
            metrics.counter("experiment.users", "experiment", experiment, "variant", variant).increment();
        }
    }
}
