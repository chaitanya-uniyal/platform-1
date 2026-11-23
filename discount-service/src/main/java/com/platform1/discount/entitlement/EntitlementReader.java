package com.platform1.discount.entitlement;

import java.util.Optional;

/** Read side of the entitlement store. Empty means the user has never been seen (treated as new). */
public interface EntitlementReader {
    Optional<Entitlement> find(String userId);
}
