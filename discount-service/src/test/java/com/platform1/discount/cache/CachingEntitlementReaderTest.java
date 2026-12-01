package com.platform1.discount.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.EntitlementSource;
import com.platform1.discount.entitlement.RepeatTier;
import com.platform1.discount.entitlement.SourceStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;

/** Failure-path behaviour with the cache mocked; the happy path runs against real Redis in the IT. */
class CachingEntitlementReaderTest {

    private final EntitlementSource source = mock(EntitlementSource.class);
    private final EntitlementCache cache = mock(EntitlementCache.class);
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final CachingEntitlementReader reader = new CachingEntitlementReader(source, cache, metrics);
    private final Entitlement e = new Entitlement("u1", false, RepeatTier.GOLD, 3, Instant.now());

    @BeforeEach
    void everyoneReadsPostgres() {
        when(source.storeFor(any())).thenReturn(SourceStore.POSTGRES);
    }

    @Test
    void redisReadFailureFallsBackToTheDatabaseAndSkipsTheWriteBack() {
        when(cache.get(SourceStore.POSTGRES, "u1")).thenThrow(new RedisConnectionFailureException("down"));
        when(source.load("u1", SourceStore.POSTGRES)).thenReturn(Optional.of(e));

        assertThat(reader.find("u1")).contains(e);
        verify(cache, never()).put(any(), any());
        assertThat(metrics.counter("entitlement.cache", "result", "error").count()).isEqualTo(1.0);
    }

    @Test
    void redisWriteFailureStillReturnsTheDatabaseValue() {
        when(cache.get(SourceStore.POSTGRES, "u1")).thenReturn(new CacheLookup.Miss());
        when(source.load("u1", SourceStore.POSTGRES)).thenReturn(Optional.of(e));
        org.mockito.Mockito.doThrow(new RedisConnectionFailureException("down")).when(cache).put(any(), any());

        assertThat(reader.find("u1")).contains(e);
        // one load (a miss) plus a failed write-back: not two loads
        assertThat(metrics.counter("entitlement.cache", "result", "miss").count()).isEqualTo(1.0);
        assertThat(metrics.counter("entitlement.cache", "result", "write_error").count()).isEqualTo(1.0);
        assertThat(metrics.counter("entitlement.cache", "result", "error").count()).isEqualTo(0.0);
    }

    @Test
    void everyResultSeriesExistsAtZeroBeforeTheFirstLoad() {
        for (String result : new String[] {"hit", "negative_hit", "miss", "error", "write_error", "evict_error"}) {
            assertThat(metrics.find("entitlement.cache").tag("result", result).counter()).isNotNull()
                    .extracting(c -> c.count()).isEqualTo(0.0);
        }
    }

    @Test
    void everyLookupIsCountedAndOnlyDatabaseReadsAreTimed() {
        when(cache.get(SourceStore.POSTGRES, "u1")).thenReturn(new CacheLookup.Hit(e));
        when(cache.get(SourceStore.POSTGRES, "u2")).thenReturn(new CacheLookup.Miss());
        when(source.load("u2", SourceStore.POSTGRES)).thenReturn(Optional.empty());

        reader.find("u1");
        reader.find("u1");
        reader.find("u2");

        assertThat(metrics.counter("entitlement.lookups").count()).isEqualTo(3.0);
        assertThat(metrics.counter("entitlement.cache", "result", "hit").count()).isEqualTo(2.0);
        assertThat(metrics.timer("entitlement.db.load").count()).isEqualTo(1);
    }

    @Test
    void evictionFailureDoesNotPropagate() {
        org.mockito.Mockito.doThrow(new RedisConnectionFailureException("down")).when(cache).evict("u1");
        reader.invalidate("u1"); // must not throw: the TTL bounds staleness
        assertThat(metrics.counter("entitlement.cache", "result", "evict_error").count()).isEqualTo(1.0);
        assertThat(metrics.counter("entitlement.cache", "result", "error").count()).isEqualTo(0.0);
    }
}
