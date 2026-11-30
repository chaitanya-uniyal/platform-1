package com.platform1.discount.migration.seed;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class SyntheticPopulationTest {

    static final Instant AS_OF = Instant.parse("2026-11-30T00:00:00Z");

    static PopulationParameters params(int users) {
        return new PopulationParameters(users, 1.0, 4.0, 0.10, 730, 20261130L, AS_OF);
    }

    @Test
    void userIdsAreAPermutationOfTheKeySpaceAndRankOfInvertsThem() {
        for (int n : new int[] {1, 2, 7, 1000, 1024, 3125}) {
            SyntheticPopulation pop = new SyntheticPopulation(params(n));
            Set<String> ids = new HashSet<>();
            for (int rank = 1; rank <= n; rank++) {
                String id = pop.userId(rank);
                assertThat(ids.add(id)).as("n=%d rank=%d id=%s unique", n, rank, id).isTrue();
                assertThat(pop.rankOf(id)).isEqualTo(rank);
            }
            assertThat(ids).hasSize(n);
        }
    }

    @Test
    void theFullSizePopulationInvertsOnASampleAndHasFixedWidthIds() {
        SyntheticPopulation pop = new SyntheticPopulation(params(5_000_000));
        assertThat(pop.userId(1)).hasSize("usr-".length() + 7).startsWith("usr-");
        SplittableRandom random = new SplittableRandom(1);
        for (int i = 0; i < 20_000; i++) {
            int rank = random.nextInt(1, 5_000_001);
            assertThat(pop.rankOf(pop.userId(rank))).isEqualTo(rank);
        }
        assertThat(pop.rankOf("usr-5000000")).isBetween(1, 5_000_000);
    }

    @Test
    void hotUsersAreScatteredAcrossTheKeySpace() {
        int n = 1_000_000;
        SyntheticPopulation pop = new SyntheticPopulation(params(n));
        List<Integer> hottest = IntStream.rangeClosed(1, 100).mapToObj(r -> idNumber(pop.userId(r))).sorted().toList();

        assertThat(hottest.get(hottest.size() - 1) - hottest.get(0)).isGreaterThan(n * 9 / 10);
        for (int rank = 1; rank < 1000; rank++) {
            assertThat(Math.abs(idNumber(pop.userId(rank + 1)) - idNumber(pop.userId(rank)))).isGreaterThan(1000);
        }
        // Each tenth of the key space holds between 5 and 15 of the 100 hottest users (exactly uniform would be 10).
        for (int decile = 0; decile < 10; decile++) {
            int lo = decile * n / 10;
            int hi = lo + n / 10;
            long inDecile = hottest.stream().filter(id -> id > lo && id <= hi).count();
            assertThat(inDecile).as("decile %d", decile).isBetween(5L, 15L);
        }
    }

    @Test
    void isDeterministicAndDependsOnTheSeed() {
        SyntheticPopulation a = new SyntheticPopulation(params(10_000));
        SyntheticPopulation b = new SyntheticPopulation(params(10_000));
        SyntheticPopulation otherSeed = new SyntheticPopulation(
                new PopulationParameters(10_000, 1.0, 4.0, 0.10, 730, 7L, AS_OF));
        int differ = 0;
        for (int rank = 1; rank <= 10_000; rank++) {
            assertThat(a.user(rank)).isEqualTo(b.user(rank));
            if (!a.user(rank).equals(otherSeed.user(rank))) {
                differ++;
            }
        }
        assertThat(differ).isGreaterThan(9_000);
    }

    @Test
    void everyUserSatisfiesTheEntitlementInvariants() {
        SyntheticPopulation pop = new SyntheticPopulation(params(50_000));
        Instant start = AS_OF.minus(Duration.ofDays(730));
        for (SyntheticUser u : pop) {
            assertThat(u.ordersPlaced()).isGreaterThanOrEqualTo(1);
            assertThat(u.cancelled()).isBetween(0L, u.ordersPlaced());
            assertThat(u.version()).isEqualTo(u.ordersPlaced() + u.cancelled()).isGreaterThanOrEqualTo(1);
            assertThat(u.firstOrderEligible()).isEqualTo(u.countableOrders() == 0);
            assertThat(u.repeatTier()).isEqualTo(Tiers.forCountableOrders(u.countableOrders()));
            assertThat(u.updatedAt()).isBetween(start, AS_OF);
            assertThat(u.registeredAt()).isBetween(start, u.updatedAt());
            assertThat(Math.abs(u.ordersPlaced() - pop.expectedOrders(u.rank()))).isLessThan(1.0);
        }
    }

    @Test
    void totalsAndSkewMatchTheModel() {
        int n = 200_000;
        SyntheticPopulation pop = new SyntheticPopulation(params(n));
        long totalOrders = 0;
        long topPercentOrders = 0;
        double expectedTopPercent = 0;
        long oneOrderUsers = 0;
        long oneOrderCancelled = 0;
        long totalCancelled = 0;
        for (SyntheticUser u : pop) {
            totalOrders += u.ordersPlaced();
            totalCancelled += u.cancelled();
            if (u.rank() <= n / 100) {
                topPercentOrders += u.ordersPlaced();
                expectedTopPercent += pop.expectedOrders(u.rank());
            }
            if (u.ordersPlaced() == 1) {
                oneOrderUsers++;
                oneOrderCancelled += u.cancelled();
            }
        }
        // Stochastic rounding: each user's count is off by less than 1 and unbiased, so the sums are within a few
        // standard deviations (at most sqrt(n)/2 = 224 here) of the exact expectation.
        assertThat((double) totalOrders).isCloseTo(4.0 * n, within(1_500.0));
        assertThat((double) topPercentOrders).isCloseTo(expectedTopPercent, within(200.0));
        assertThat((double) totalCancelled / totalOrders).isCloseTo(0.10, within(0.005));
        assertThat((double) oneOrderCancelled / oneOrderUsers).isCloseTo(0.10, within(0.01));
        // The point of the skew: the most active 1% of users placed far more than 1% of the orders.
        assertThat((double) topPercentOrders / totalOrders).isGreaterThan(0.40);
    }

    @Test
    void weightsFollowZipfAndSumToOne() {
        SyntheticPopulation pop = new SyntheticPopulation(params(10_000));
        double sum = IntStream.rangeClosed(1, 10_000).mapToDouble(pop::weight).sum();
        assertThat(sum).isCloseTo(1.0, within(1e-9));
        assertThat(pop.weight(1) / pop.weight(10)).isCloseTo(10.0, within(1e-9));
        // H_10000 = 9.78760603604438 (the 10,000th harmonic number), so rank 1 carries 1 / H of all activity.
        assertThat(pop.weight(1)).isCloseTo(1 / 9.78760603604438, within(1e-12));
    }

    @Test
    void theHottestUserHasTheLongestHistory() {
        SyntheticPopulation pop = new SyntheticPopulation(params(100_000));
        SyntheticUser hottest = pop.user(1);
        long maxOrders = 0;
        for (SyntheticUser u : pop) {
            maxOrders = Math.max(maxOrders, u.ordersPlaced());
        }
        assertThat(hottest.ordersPlaced()).isEqualTo(maxOrders);
        assertThat(hottest.repeatTier()).isEqualTo("GOLD");
        // The newest activity of a user with ~25,000 orders is at most 730 days / 25,000 = 42 minutes old.
        assertThat(Duration.between(hottest.updatedAt(), AS_OF)).isLessThan(Duration.ofMinutes(43));
    }

    @Test
    void iteratesInPrimaryKeyOrderAndStops() {
        SyntheticPopulation pop = new SyntheticPopulation(params(1_000));
        List<String> ids = new ArrayList<>();
        pop.forEach(u -> ids.add(u.userId()));
        assertThat(ids).hasSize(1_000).isSorted().first().isEqualTo("usr-0001");
        assertThat(ids.get(999)).isEqualTo("usr-1000");
        var it = pop.iterator();
        for (int i = 0; i < 1_000; i++) {
            it.next();
        }
        assertThat(it.hasNext()).isFalse();
        assertThatThrownBy(it::next).isInstanceOf(NoSuchElementException.class);
    }

    @Test
    void rejectsIdsAndRanksOutsideThePopulation() {
        SyntheticPopulation pop = new SyntheticPopulation(params(1_000));
        for (String bad : new String[] {null, "usr-0000", "usr-1001", "usr-01", "lt-00001", "usr-00x1", "usr-+001"}) {
            assertThatThrownBy(() -> pop.rankOf(bad)).as(String.valueOf(bad)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> pop.user(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> pop.userId(1_001)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void parametersAreValidated() {
        assertThatThrownBy(() -> new PopulationParameters(0, 1.0, 4.0, 0.1, 730, 1, AS_OF)).hasMessageContaining("users");
        assertThatThrownBy(() -> new PopulationParameters(10, 0.0, 4.0, 0.1, 730, 1, AS_OF)).hasMessageContaining("exponent");
        assertThatThrownBy(() -> new PopulationParameters(10, Double.NaN, 4.0, 0.1, 730, 1, AS_OF)).hasMessageContaining("exponent");
        assertThatThrownBy(() -> new PopulationParameters(10, Double.POSITIVE_INFINITY, 4.0, 0.1, 730, 1, AS_OF))
                .hasMessageContaining("exponent");
        assertThatThrownBy(() -> new PopulationParameters(10, 1.0, 0.5, 0.1, 730, 1, AS_OF)).hasMessageContaining("meanOrders");
        assertThatThrownBy(() -> new PopulationParameters(10, 1.0, Double.POSITIVE_INFINITY, 0.1, 730, 1, AS_OF))
                .hasMessageContaining("meanOrders");
        assertThatThrownBy(() -> new PopulationParameters(10, 1.0, 4.0, 1.0, 730, 1, AS_OF)).hasMessageContaining("cancel");
        assertThatThrownBy(() -> new PopulationParameters(10, 1.0, 4.0, -0.1, 730, 1, AS_OF)).hasMessageContaining("cancel");
        assertThatThrownBy(() -> new PopulationParameters(10, 1.0, 4.0, 0.1, 0, 1, AS_OF)).hasMessageContaining("historyDays");
        assertThatThrownBy(() -> new PopulationParameters(10, 1.0, 4.0, 0.1, 730, 1, null)).hasMessageContaining("asOf");
    }

    @Test
    void tierThresholdsMatchDiscountService() {
        assertThat(Tiers.forCountableOrders(0)).isEqualTo("NONE");
        assertThat(Tiers.forCountableOrders(1)).isEqualTo("BRONZE");
        assertThat(Tiers.forCountableOrders(2)).isEqualTo("BRONZE");
        assertThat(Tiers.forCountableOrders(3)).isEqualTo("SILVER");
        assertThat(Tiers.forCountableOrders(9)).isEqualTo("SILVER");
        assertThat(Tiers.forCountableOrders(10)).isEqualTo("GOLD");
        assertThatThrownBy(() -> Tiers.forCountableOrders(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void multiplierIsCoprimeAndNearTheGoldenRatio() {
        assertThat(SyntheticPopulation.coprimeMultiplier(5_000_000)).isEqualTo(3_090_171L);
        assertThat(SyntheticPopulation.coprimeMultiplier(1)).isEqualTo(1L);
        assertThat(SyntheticPopulation.coprimeMultiplier(1024) % 2).isEqualTo(1L);
    }

    private static int idNumber(String userId) {
        return Integer.parseInt(userId.substring(4));
    }
}
