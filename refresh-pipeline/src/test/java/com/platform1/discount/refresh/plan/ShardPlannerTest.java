package com.platform1.discount.refresh.plan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.migration.seed.PopulationParameters;
import com.platform1.discount.migration.seed.SyntheticPopulation;
import com.platform1.discount.migration.seed.SyntheticUser;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;

class ShardPlannerTest {

    /** 1 µs per user, 1 µs per order, 5 µs per range: easy arithmetic. */
    private static final CostModel MODEL = new CostModel(1, 5, 1, 1);

    @Test
    void equalUsersCutsEveryTargetUsersAndCoversTheWholeKeySpace() {
        List<ShardSpec> shards = plan(users(1, 1, 1, 1, 1, 1, 1, 1, 1, 1), PlanStrategy.EQUAL_USERS, 3);

        assertThat(shards).extracting(ShardSpec::users).containsExactly(3L, 3L, 3L, 1L);
        assertContiguousCover(shards, 10, 10);
        assertThat(shards.get(0).startKey()).isNull();
        assertThat(shards.get(1).startKey()).isEqualTo("u03");
        assertThat(shards.get(3).endKey()).isNull();
    }

    @Test
    void aUserHeavierThanTheTargetGetsAShardOfItsOwnAndNoOtherShardExceedsTheTarget() {
        // user costs (1 + orders): 2, 2, 2, 1001, 2, 2, 2
        List<ShardSpec> shards = plan(users(1, 1, 1, 1000, 1, 1, 1), PlanStrategy.COST, 5);

        assertThat(shards).extracting(ShardSpec::users).containsExactly(2L, 1L, 1L, 2L, 1L);
        assertThat(shards.get(2).orders()).isEqualTo(1000);
        assertThat(shards.get(2).startKey()).isEqualTo("u03");
        assertThat(shards.get(2).endKey()).isEqualTo("u04");
        assertContiguousCover(shards, 7, 1006);
    }

    @Test
    void theEstimateOfAShardIncludesThePerRangeCost() {
        List<ShardSpec> shards = plan(users(4, 4), PlanStrategy.COST, 100);
        assertThat(shards).hasSize(1);
        assertThat(shards.get(0).estCostMicros()).isEqualTo(5 + 2 * 1 + 8 * 1);
    }

    @Test
    void noUsersIsOneShardCoveringEverything() {
        List<ShardSpec> shards = plan(List.of(), PlanStrategy.COST, 10);
        assertThat(shards).containsExactly(new ShardSpec(1, null, null, 0, 0, 5));
    }

    @Test
    void randomCostsNeverPutAShardOverTheTargetUnlessItHoldsOneUser() {
        SplittableRandom random = new SplittableRandom(7);
        for (int round = 0; round < 200; round++) {
            long[] orders = random.longs(random.nextInt(1, 300), 0, random.nextInt(1, 2_000)).toArray();
            double target = random.nextDouble(10, 5_000);
            List<ShardSpec> shards = plan(users(orders), PlanStrategy.COST, target);
            long totalOrders = 0;
            for (long o : orders) {
                totalOrders += o;
            }
            assertContiguousCover(shards, orders.length, totalOrders);
            for (ShardSpec s : shards) {
                double weight = s.users() * MODEL.perUserMicros() + s.orders() * MODEL.perOrderMicros();
                if (s.users() > 1) {
                    assertThat(weight).as("round %d shard %d", round, s.shardNo()).isLessThanOrEqualTo(target);
                }
            }
        }
    }

    /** The point of the phase, on a skewed population: equal user counts are far from equal work. */
    @Test
    void onAZipfPopulationCostShardsAreEvenWhereEqualUserShardsAreNot() {
        SyntheticPopulation population = new SyntheticPopulation(new PopulationParameters(
                100_000, 1.0, 4.0, 0.10, 730, 20261130L, Instant.parse("2026-11-30T00:00:00Z")));
        List<UserCost> users = new ArrayList<>();
        long orders = 0;
        for (SyntheticUser u : population) {
            users.add(new UserCost(u.userId(), u.ordersPlaced()));
            orders += u.ordersPlaced();
        }
        CostModel model = new CostModel(1, 0, 20, 5);

        List<ShardSpec> equal = ShardPlanner.plan(users.iterator(), model, PlanStrategy.EQUAL_USERS,
                ShardPlanner.targetFor(PlanStrategy.EQUAL_USERS, model, users.size(), orders, 100));
        List<ShardSpec> cost = ShardPlanner.plan(users.iterator(), model, PlanStrategy.COST,
                ShardPlanner.targetFor(PlanStrategy.COST, model, users.size(), orders, 100));

        PlanSummary equalSpread = PlanSummary.of(equal, ShardSpec::estCostMicros);
        PlanSummary costSpread = PlanSummary.of(cost.stream().filter(s -> s.users() > 1).toList(), ShardSpec::estCostMicros);
        assertThat(equal).hasSize(100);
        assertThat(equalSpread.maxOverMedian()).isGreaterThan(3);      // 4.40 here: the heaviest user's range
        assertThat(costSpread.maxOverMedian()).isLessThan(1.1);         // every multi-user shard close to the target
        // The three heaviest users each outweigh a shard's target and stand alone; the heaviest, usr-000001, is the
        // first key, so its shard is shard 1 (start below every key).
        assertThat(cost.stream().filter(s -> s.users() == 1).map(ShardSpec::orders))
                .hasSize(3).contains(population.user(1).ordersPlaced());
    }

    /** I3a Phase 8: a slice's shards start at its from-key and end at its to-key, not at the unbounded ends. */
    @Test
    void aSlicesShardsStartAtItsStartAndEndAtItsEnd() {
        List<ShardSpec> shards = ShardPlanner.plan(users(1, 1, 1, 1).iterator(), MODEL, PlanStrategy.EQUAL_USERS, 2,
                new KeyRange("u00", "u10"));
        assertThat(shards).extracting(ShardSpec::startKey).containsExactly("u00", "u02");
        assertThat(shards).extracting(ShardSpec::endKey).containsExactly("u02", "u10");
        assertThat(ShardPlanner.plan(users().iterator(), MODEL, PlanStrategy.COST, 2, new KeyRange("u50", "u60")))
                .singleElement().satisfies(s -> assertThat(s.startKey() + s.endKey() + s.users()).isEqualTo("u50u600"));
    }

    @Test
    void targetsAreTheTotalWeightOverTheShardCount() {
        assertThat(ShardPlanner.targetFor(PlanStrategy.EQUAL_USERS, MODEL, 1_000, 9_999, 10)).isEqualTo(100);
        assertThat(ShardPlanner.targetFor(PlanStrategy.COST, MODEL, 1_000, 3_000, 4)).isEqualTo(1_000);
        assertThat(ShardPlanner.targetFor(PlanStrategy.COST, MODEL, 0, 0, 4)).isPositive();
        assertThatThrownBy(() -> ShardPlanner.targetFor(PlanStrategy.COST, MODEL, 1, 1, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> plan(users(1), PlanStrategy.COST, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> plan(users(1), PlanStrategy.COST, Double.POSITIVE_INFINITY))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static List<ShardSpec> plan(List<UserCost> users, PlanStrategy strategy, double target) {
        return ShardPlanner.plan(users.iterator(), MODEL, strategy, target);
    }

    private static List<UserCost> users(long... orders) {
        List<UserCost> users = new ArrayList<>();
        for (int i = 0; i < orders.length; i++) {
            users.add(new UserCost(String.format("u%02d", i), orders[i]));
        }
        return users;
    }

    private static void assertContiguousCover(List<ShardSpec> shards, long users, long orders) {
        assertThat(shards.get(0).startKey()).isNull();
        assertThat(shards.get(shards.size() - 1).endKey()).isNull();
        for (int i = 0; i < shards.size(); i++) {
            assertThat(shards.get(i).shardNo()).isEqualTo(i + 1);
            if (i > 0) {
                assertThat(shards.get(i).startKey()).isEqualTo(shards.get(i - 1).endKey()).isNotNull();
            }
        }
        assertThat(shards.stream().mapToLong(ShardSpec::users).sum()).isEqualTo(users);
        assertThat(shards.stream().mapToLong(ShardSpec::orders).sum()).isEqualTo(orders);
    }
}
