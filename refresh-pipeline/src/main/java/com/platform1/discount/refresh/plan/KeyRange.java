package com.platform1.discount.refresh.plan;

/**
 * The users a cycle covers: {@code from <= user_id < to}, null = unbounded (I3a Phase 8: the plan's "small slice of
 * users" before everyone). {@link #ALL} is the whole key space, which also covers users who appear after planning.
 * Bounds are compared by the database in its collation, never in Java; Java only checks they are not blank.
 */
public record KeyRange(String from, String to) {

    public static final KeyRange ALL = new KeyRange(null, null);

    public KeyRange {
        from = blankToNull(from);
        to = blankToNull(to);
    }

    private static String blankToNull(String key) {
        return key == null || key.isBlank() ? null : key;
    }

    public boolean isAll() {
        return from == null && to == null;
    }

    /** SQL conditions on {@code user_id} for these bounds (bind {@link #from} then {@link #to}, the non-null ones). */
    public String where() {
        String lower = from != null ? "user_id >= ?" : null;
        String upper = to != null ? "user_id < ?" : null;
        return lower == null && upper == null ? ""
                : " WHERE " + (lower == null ? upper : upper == null ? lower : lower + " AND " + upper);
    }

    @Override
    public String toString() {
        return "[" + (from == null ? "-inf" : from) + ", " + (to == null ? "+inf" : to) + ")";
    }
}
