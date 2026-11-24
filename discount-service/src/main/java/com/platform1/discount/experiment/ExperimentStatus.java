package com.platform1.discount.experiment;

/** Matches the CHECK constraint on {@code experiments.status}. Only RUNNING experiments are served. */
public enum ExperimentStatus {
    DRAFT,
    RUNNING,
    STOPPED
}
