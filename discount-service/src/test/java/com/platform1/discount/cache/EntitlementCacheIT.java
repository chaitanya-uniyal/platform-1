package com.platform1.discount.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.platform1.discount.entitlement.Entitlement;
import com.platform1.discount.entitlement.EntitlementReader;
import com.platform1.discount.entitlement.EntitlementRepository;
import com.platform1.discount.entitlement.RepeatTier;
import com.platform1.discount.support.TestcontainersConfig;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest
@Import(TestcontainersConfig.class)
class EntitlementCacheIT {

    @Autowired EntitlementReader reader; // resolves to the @Primary caching reader
    @Autowired CachingEntitlementReader cachingReader;
    @Autowired @MockitoSpyBean EntitlementRepository repo;
    @Autowired StringRedisTemplate redis;
    @Autowired MeterRegistry metrics;

    private static String uid() {
        return "u-" + UUID.randomUUID();
    }

    private static Entitlement ent(String u) {
        return new Entitlement(u, false, RepeatTier.SILVER, 4, Instant.now().truncatedTo(ChronoUnit.MICROS));
    }

    private double count(String result) {
        return metrics.counter("entitlement.cache", "result", result).count();
    }

    @Test
    void missPopulatesRedisAndNextReadIsAHit() {
        String u = uid();
        Entitlement e = ent(u);
        repo.upsertIfNewer(e);
        double hits = count("hit"), misses = count("miss");

        assertThat(reader.find(u)).contains(e);
        assertThat(reader.find(u)).contains(e);

        assertThat(count("miss") - misses).isEqualTo(1.0);
        assertThat(count("hit") - hits).isEqualTo(1.0);
        assertThat(redis.hasKey("ent:v1:" + u)).isTrue();
    }

    @Test
    void peekAnswersLikeFindButNeverFillsTheCache() {
        String u = uid();
        Entitlement e = ent(u);
        repo.upsertIfNewer(e);
        double lookups = metrics.counter("entitlement.lookups").count();

        assertThat(cachingReader.peek(u)).contains(e);                 // from the database...
        assertThat(redis.hasKey("ent:v1:" + u)).isFalse();             // ...and the cache is untouched (shadow path)
        assertThat(cachingReader.peek("u-absent-" + UUID.randomUUID())).isEmpty();
        assertThat(metrics.counter("entitlement.lookups").count()).isEqualTo(lookups);

        reader.find(u);                                                // the served path fills it
        assertThat(cachingReader.peek(u)).contains(e);                 // and peek uses a hit when there is one
    }

    @Test
    void unknownUserIsNegativelyCachedSoTheDatabaseIsNotHitAgain() {
        String u = uid();
        assertThat(reader.find(u)).isEmpty();           // miss -> DB -> sentinel
        repo.upsertIfNewer(ent(u));                     // row appears behind the cache's back

        assertThat(reader.find(u)).isEmpty();           // still the sentinel: proves no DB read
        cachingReader.invalidate(u);
        assertThat(reader.find(u)).isPresent();         // after eviction the real row is visible
    }

    @Test
    void negativeSentinelHasAShortTtlAndRealValuesALongOne() {
        String absent = uid(), present = uid();
        repo.upsertIfNewer(ent(present));
        reader.find(absent);
        reader.find(present);

        Long negTtl = redis.getExpire("ent:v1:" + absent, java.util.concurrent.TimeUnit.SECONDS);
        Long posTtl = redis.getExpire("ent:v1:" + present, java.util.concurrent.TimeUnit.SECONDS);
        assertThat(negTtl).isBetween(20L, 37L);          // 30s +/- 20%
        assertThat(posTtl).isBetween(470L, 725L);        // 600s +/- 20%
    }

    @Test
    void ttlsAreJitteredAcrossKeysWrittenTogether() {
        List<Long> ttls = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            String u = uid();
            repo.upsertIfNewer(ent(u));
            reader.find(u);
            ttls.add(redis.getExpire("ent:v1:" + u, java.util.concurrent.TimeUnit.SECONDS));
        }
        assertThat(ttls.stream().distinct().count()).isGreaterThan(10);
    }

    @Test
    void concurrentColdMissesForOneKeyLoadFromTheDatabaseOnce() throws Exception {
        String u = uid();
        repo.upsertIfNewer(ent(u));
        // Slow the DB read so all threads genuinely overlap on the same cold key.
        doAnswer(inv -> {
            Thread.sleep(300);
            return inv.callRealMethod();
        }).when(repo).find(u);

        int threads = 32;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            results.add(pool.submit(() -> {
                start.await();
                return reader.find(u).isPresent();
            }));
        }
        start.countDown();
        for (Future<Boolean> f : results) {
            assertThat(f.get()).isTrue();
        }
        pool.shutdown();

        verify(repo, times(1)).find(u);   // 32 concurrent misses -> exactly one database query
    }
}
