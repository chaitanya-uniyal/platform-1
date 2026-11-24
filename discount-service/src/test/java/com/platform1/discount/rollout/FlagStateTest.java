package com.platform1.discount.rollout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.platform1.discount.experiment.Bucketing;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class FlagStateTest {

    private static final Flag FLAG = Flag.PRECOMPUTED_READ_PATH;

    private static long included(int pct, int users) {
        FlagState s = new FlagState(pct, false);
        return IntStream.range(0, users).filter(i -> s.includes("user-" + i, FLAG)).count();
    }

    @Test
    void zeroIncludesNobodyAndHundredIncludesEveryone() {
        assertThat(included(0, 10_000)).isZero();
        assertThat(included(100, 10_000)).isEqualTo(10_000);
    }

    @Test
    void raisingThePercentageOnlyAddsUsers() {
        int[] steps = {1, 5, 25, 50, 100};
        for (int i = 0; i < 20_000; i++) {
            String user = "user-" + i;
            boolean before = false;
            for (int pct : steps) {
                boolean now = new FlagState(pct, false).includes(user, FLAG);
                assertThat(!before || now).as("%s left the rollout at %d%%", user, pct).isTrue();
                before = now;
            }
        }
    }

    @Test
    void theShareFollowsThePercentage() {
        // 100,000 users at 25%: expected 25,000, binomial sd about 137; allow +-5 sd
        assertThat(included(25, 100_000)).isBetween(24_315L, 25_685L);
    }

    @Test
    void usesTheFlagKeyAsSaltSoRolloutIsIndependentOfExperiments() {
        String user = IntStream.range(0, 10_000).mapToObj(i -> "user-" + i)
                .filter(u -> Bucketing.bucket(u, FLAG.key()) != Bucketing.bucket(u, "some-experiment"))
                .findFirst().orElseThrow();
        assertThat(Bucketing.bucket(user, FLAG.key())).isNotEqualTo(Bucketing.bucket(user, "some-experiment"));
    }

    @Test
    void rejectsPercentagesOutOfRange() {
        assertThatThrownBy(() -> new FlagState(101, false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FlagState(-1, false)).isInstanceOf(IllegalArgumentException.class);
    }
}
