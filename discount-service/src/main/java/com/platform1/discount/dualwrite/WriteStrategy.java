package com.platform1.discount.dualwrite;

/**
 * Where entitlement writes go during the migration, in the order the migration moves through them (expand and
 * contract). Each step is reversible by setting the previous one.
 *
 * <table>
 *   <tr><th>strategy</th><th>PostgreSQL</th><th>ScyllaDB</th><th>a failure that fails the event</th><th>current state read from</th></tr>
 *   <tr><td>OLD_ONLY</td><td>written</td><td>-</td><td>PostgreSQL</td><td>PostgreSQL</td></tr>
 *   <tr><td>DUAL_OLD_PRIMARY</td><td>written (source of truth)</td><td>after commit, via the outbox</td><td>PostgreSQL only</td><td>PostgreSQL</td></tr>
 *   <tr><td>DUAL_NEW_PRIMARY</td><td>written after ScyllaDB</td><td>written first (source of truth)</td><td>either</td><td>ScyllaDB</td></tr>
 *   <tr><td>NEW_ONLY</td><td>-</td><td>written</td><td>ScyllaDB</td><td>ScyllaDB</td></tr>
 * </table>
 * The dedupe table (processed_events) and known_users stay in PostgreSQL in every strategy.
 */
public enum WriteStrategy {
    OLD_ONLY,
    DUAL_OLD_PRIMARY,
    DUAL_NEW_PRIMARY,
    NEW_ONLY;

    public boolean writesOld() {
        return this != NEW_ONLY;
    }

    public boolean writesNew() {
        return this != OLD_ONLY;
    }

    /** ScyllaDB is the source of truth: its write must succeed, and the current state is read from it. */
    public boolean newIsPrimary() {
        return this == DUAL_NEW_PRIMARY || this == NEW_ONLY;
    }
}
