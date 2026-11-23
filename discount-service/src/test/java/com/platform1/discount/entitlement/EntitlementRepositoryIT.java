package com.platform1.discount.entitlement;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.support.TestcontainersConfig;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest
@Import(TestcontainersConfig.class)
class EntitlementRepositoryIT {

    @Autowired EntitlementRepository repo;

    private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.MICROS); // Postgres stores microseconds

    private static String uid() {
        return "u-" + UUID.randomUUID();
    }

    @Test
    void missingUserIsEmpty() {
        assertThat(repo.find(uid())).isEmpty();
    }

    @Test
    void insertThenReadRoundTrips() {
        String u = uid();
        Entitlement e = new Entitlement(u, false, RepeatTier.SILVER, 5, NOW);
        assertThat(repo.upsertIfNewer(e)).isTrue();
        assertThat(repo.find(u)).contains(e);
    }

    @Test
    void newerVersionOverwrites() {
        String u = uid();
        repo.upsertIfNewer(new Entitlement(u, true, RepeatTier.NONE, 1, NOW));
        assertThat(repo.upsertIfNewer(new Entitlement(u, false, RepeatTier.BRONZE, 2, NOW))).isTrue();
        assertThat(repo.find(u).orElseThrow().version()).isEqualTo(2);
    }

    @Test
    void staleAndDuplicateVersionsAreRejectedByTheDatabase() {
        String u = uid();
        repo.upsertIfNewer(new Entitlement(u, false, RepeatTier.BRONZE, 5, NOW));
        assertThat(repo.upsertIfNewer(new Entitlement(u, true, RepeatTier.NONE, 4, NOW))).isFalse(); // stale
        assertThat(repo.upsertIfNewer(new Entitlement(u, true, RepeatTier.NONE, 5, NOW))).isFalse(); // duplicate
        Entitlement stored = repo.find(u).orElseThrow();
        assertThat(stored.version()).isEqualTo(5);
        assertThat(stored.firstOrderEligible()).isFalse();
    }
}
