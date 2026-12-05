package com.platform1.discount.refresh.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.migration.entitlement.CountableOrders;
import com.platform1.discount.migration.entitlement.RepeatTiers;
import com.platform1.discount.migration.seed.PopulationParameters;
import com.platform1.discount.migration.seed.SyntheticPopulation;
import com.platform1.discount.migration.seed.SyntheticUser;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class OrderHistoryModelTest {

    private static final Instant AS_OF = Instant.parse("2026-11-30T00:00:00Z");
    private static final SyntheticPopulation POPULATION =
            new SyntheticPopulation(new PopulationParameters(20_000, 1.0, 4.0, 0.10, 730, 20261130L, AS_OF));

    /** The property the pipeline relies on: the history implies exactly the entitlement the toolkit seeded. */
    @Test
    void everyUsersHistoryImpliesTheSeededEntitlement() {
        long totalOrders = 0;
        for (SyntheticUser u : POPULATION) {
            List<SyntheticOrder> orders = OrderHistoryModel.orders(u).toList();
            long countable = orders.stream().filter(o -> CountableOrders.counts(o.status(), true)).count();
            long version = orders.stream().mapToLong(SyntheticOrder::stateVersion).max().orElseThrow();

            assertThat(orders).hasSize((int) u.ordersPlaced());
            assertThat(orders.stream().filter(o -> o.status().equals("CANCELLED")).count()).isEqualTo(u.cancelled());
            assertThat(countable == 0).isEqualTo(u.firstOrderEligible());
            assertThat(RepeatTiers.forCountableOrders(countable)).isEqualTo(u.repeatTier());
            assertThat(version).isEqualTo(u.version());
            totalOrders += orders.size();
        }
        // The model's mean is 4 orders per user (stochastic rounding keeps totals right, within noise).
        assertThat(totalOrders / (double) POPULATION.size()).isBetween(3.9, 4.1);
    }

    @Test
    void sequencesAreContiguousVersionsRiseAndTimesStayInsideTheUsersActivity() {
        for (int rank : new int[] {1, 2, 3, 100, 5_000, 20_000}) {
            SyntheticUser u = POPULATION.user(rank);
            List<SyntheticOrder> orders = OrderHistoryModel.orders(u).toList();
            long previousVersion = 0;
            Instant previousTime = u.registeredAt();
            for (int i = 0; i < orders.size(); i++) {
                SyntheticOrder o = orders.get(i);
                assertThat(o.userId()).isEqualTo(u.userId());
                assertThat(o.orderSeq()).isEqualTo(i + 1);
                // +1 for a placement, +2 when the order was also cancelled
                assertThat(o.stateVersion() - previousVersion).isEqualTo(o.status().equals("CANCELLED") ? 2 : 1);
                assertThat(o.placedAt()).isAfterOrEqualTo(previousTime).isBeforeOrEqualTo(u.updatedAt());
                previousVersion = o.stateVersion();
                previousTime = o.placedAt();
            }
            assertThat(orders.get(orders.size() - 1).placedAt()).isEqualTo(u.updatedAt());
        }
    }

    @Test
    void theHeaviestUserHasTensOfThousandsOfOrdersAndTheHistoryIsDeterministic() {
        SyntheticUser top = POPULATION.user(1);
        assertThat(top.ordersPlaced()).isGreaterThan(5_000);   // (4 - 1) * 20,000 / H(20,000) = about 5,600
        assertThat(OrderHistoryModel.orders(top).toList()).isEqualTo(OrderHistoryModel.orders(top).toList());
    }

    @Test
    void oneOrderCancelledLeavesTheUserEligible() {
        SyntheticUser u = new SyntheticUser(7, "usr-7", 1, 1, 2, AS_OF.minusSeconds(60), AS_OF);
        assertThat(OrderHistoryModel.orders(u).toList()).containsExactly(
                new SyntheticOrder("usr-7", 1, "CANCELLED", AS_OF, 2));
    }

    @Test
    void noCancellationMeansEveryOrderIsPlaced() {
        SyntheticUser u = new SyntheticUser(7, "usr-7", 3, 0, 3, AS_OF.minusSeconds(3), AS_OF);
        assertThat(OrderHistoryModel.orders(u).map(SyntheticOrder::status)).containsOnly("PLACED");
        assertThat(OrderHistoryModel.orders(u).map(SyntheticOrder::placedAt)).containsExactly(
                AS_OF.minusSeconds(2), AS_OF.minusSeconds(1), AS_OF);
    }

    @Test
    void moreOrdersThanAnIntCanNumberAreRefused() {
        SyntheticUser u = new SyntheticUser(1, "usr-1", Integer.MAX_VALUE + 1L, 0, 1, AS_OF, AS_OF);
        assertThatThrownBy(() -> OrderHistoryModel.orders(u)).isInstanceOf(IllegalArgumentException.class);
    }
}
