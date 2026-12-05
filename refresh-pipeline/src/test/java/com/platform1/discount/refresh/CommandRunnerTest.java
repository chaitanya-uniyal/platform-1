package com.platform1.discount.refresh;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.function.IntSupplier;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.DefaultApplicationArguments;

class CommandRunnerTest {

    @Test
    void runsTheNamedCommandAndKeepsItsExitCode() {
        CommandRunner runner = new CommandRunner(List.of(command("seed-orders", () -> PipelineCommand.REFUSED)));

        runner.run(new DefaultApplicationArguments("seed-orders", "--seed.as-of=2026-11-30T00:00:00Z"));

        assertThat(runner.getExitCode()).isEqualTo(PipelineCommand.REFUSED);
    }

    @Test
    void noCommandOrAnUnknownOneOrTwoCommandsIsAUsageError() {
        for (String[] args : List.of(new String[] {}, new String[] {"seed-order"}, new String[] {"seed-orders", "seed-orders"})) {
            CommandRunner runner = new CommandRunner(List.of(command("seed-orders", () -> PipelineCommand.OK)));
            runner.run(new DefaultApplicationArguments(args));
            assertThat(runner.getExitCode()).as(String.join(" ", args)).isEqualTo(PipelineCommand.USAGE);
        }
    }

    @Test
    void anExceptionBecomesExitCodeFailedAndTheRunIdIsCleared() {
        String[] seenRunId = new String[1];
        CommandRunner runner = new CommandRunner(List.of(command("seed-orders", () -> {
            seenRunId[0] = MDC.get("runId");
            throw new IllegalStateException("boom");
        })));

        runner.run(new DefaultApplicationArguments("seed-orders"));

        assertThat(runner.getExitCode()).isEqualTo(PipelineCommand.FAILED);
        assertThat(seenRunId[0]).hasSize(36);
        assertThat(MDC.get("runId")).isNull();
    }

    private static PipelineCommand command(String name, IntSupplier body) {
        return new PipelineCommand() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public String description() {
                return "test";
            }

            @Override
            public int run() {
                return body.getAsInt();
            }
        };
    }
}
