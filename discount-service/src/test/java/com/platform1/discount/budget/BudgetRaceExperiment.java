package com.platform1.discount.budget;

import com.platform1.discount.support.TestcontainersConfig;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * EXPERIMENT, not part of the default build (name does not match *IT/*Test). Run explicitly:
 *   mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=BudgetRaceExperiment
 * It does NOT assert: it measures. Data is SYNTHETIC. Results are printed with an "EXPERIMENT" prefix and appended
 * to target/experiments/budget-race.csv.
 *
 * Scenario: campaign budget 100.00, 400 concurrent attempts of 1.00 from distinct users, 32 threads, 5 runs per
 * ledger. Correct behaviour: exactly 100 accepted and 0.00 remaining.
 */
@SpringBootTest
@Import(TestcontainersConfig.class)
class BudgetRaceExperiment {

    private static final int RUNS = 5, ATTEMPTS = 400, THREADS = 32;
    private static final BigDecimal BUDGET = new BigDecimal("100.00"), AMOUNT = new BigDecimal("1.00");

    @Autowired JdbcClient jdbc;
    @Autowired List<BudgetLedger> productionLedgers;

    @Test
    void raceForTheLastUnits() throws Exception {
        Campaigns campaigns = new Campaigns(jdbc);
        List<BudgetLedger> ledgers = new ArrayList<>();
        ledgers.add(new NaiveReadThenWriteLedger(jdbc));
        ledgers.addAll(productionLedgers);
        for (BudgetLedger ledger : ledgers) {
            for (int run = 1; run <= RUNS; run++) {
                String c = campaigns.create(BUDGET.toPlainString(), "1000.00");
                RaceHarness.Outcome o = RaceHarness.race(ledger, c, i -> "u" + i, AMOUNT, ATTEMPTS, THREADS);
                BigDecimal spentByAcceptance = AMOUNT.multiply(BigDecimal.valueOf(o.accepted()));
                BigDecimal overspend = spentByAcceptance.subtract(BUDGET).max(BigDecimal.ZERO);
                BigDecimal remaining = ledgerRemaining(ledger, campaigns, c);
                String line = String.join(",", Instant.now().toString(), ledger.name(), String.valueOf(run),
                        String.valueOf(ATTEMPTS), String.valueOf(THREADS), String.valueOf(o.accepted()),
                        String.valueOf(o.rejected()), String.valueOf(o.errors()), overspend.toPlainString(),
                        remaining.toPlainString(), String.valueOf(o.elapsedNanos() / 1_000_000));
                System.out.println("EXPERIMENT budget-race " + line);
                append(line);
            }
        }
    }

    /** Hook for ledgers whose remaining budget does not live in PostgreSQL (Option B overrides this in S12). */
    BigDecimal ledgerRemaining(BudgetLedger ledger, Campaigns campaigns, String campaignId) {
        return campaigns.remaining(campaignId);
    }

    private static void append(String line) throws IOException {
        Path out = Path.of("target/experiments/budget-race.csv");
        Files.createDirectories(out.getParent());
        if (!Files.exists(out)) {
            Files.writeString(out, "ts,ledger,run,attempts,threads,accepted,rejected,errors,overspend,remaining,elapsed_ms\n");
        }
        Files.writeString(out, line + "\n", StandardOpenOption.APPEND);
    }
}
