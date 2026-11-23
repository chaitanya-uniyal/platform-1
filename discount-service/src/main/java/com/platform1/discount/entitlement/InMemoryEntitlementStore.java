package com.platform1.discount.entitlement;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/** TEMPORARY (Phase 2): replaced by PostgreSQL + Redis cache-aside in Phase 3. */
@Component
public class InMemoryEntitlementStore implements EntitlementReader {

    private final Map<String, Entitlement> data = new ConcurrentHashMap<>();

    @Override
    public Optional<Entitlement> find(String userId) {
        return Optional.ofNullable(data.get(userId));
    }

    public void put(Entitlement entitlement) {
        data.put(entitlement.userId(), entitlement);
    }
}
