package com.platform1.discount.api;

/**
 * Identifier format accepted at the edge. A whitelist, not a blacklist: control characters such as U+0000 would
 * otherwise pass @NotBlank and make PostgreSQL fail with a 500 (review wf_7226a8fd-3fc), and odd characters end up in
 * Redis keys and logs.
 */
final class Ids {
    static final String PATTERN = "[A-Za-z0-9._:-]{1,64}";
    static final String MESSAGE = "must be 1-64 characters of A-Z a-z 0-9 . _ : -";
    private static final int MAX_LENGTH = 64;

    private Ids() {}

    /** Same as matching {@link #PATTERN}, without a regex (used per item, 40 times a request; IdsTest pins it). */
    static boolean isValid(String id) {
        int n = id.length();
        if (n < 1 || n > MAX_LENGTH) {
            return false;
        }
        for (int i = 0; i < n; i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == ':' || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
