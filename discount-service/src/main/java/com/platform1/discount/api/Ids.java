package com.platform1.discount.api;

/**
 * Identifier format accepted at the edge. A whitelist, not a blacklist: control characters such as U+0000 would
 * otherwise pass @NotBlank and make PostgreSQL fail with a 500 (review wf_7226a8fd-3fc), and odd characters end up in
 * Redis keys and logs.
 */
final class Ids {
    static final String PATTERN = "[A-Za-z0-9._:-]{1,64}";
    static final String MESSAGE = "must be 1-64 characters of A-Z a-z 0-9 . _ : -";

    private Ids() {}
}
