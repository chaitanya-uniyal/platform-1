package com.platform1.discount.cache;

import com.platform1.discount.entitlement.Entitlement;

/** Three-way cache answer. "Known absent" must be distinguishable from "not cached". */
public sealed interface CacheLookup {

    record Hit(Entitlement entitlement) implements CacheLookup {}

    /** Sentinel: we looked in the database recently and the user has no row. */
    record NegativeHit() implements CacheLookup {}

    record Miss() implements CacheLookup {}
}
