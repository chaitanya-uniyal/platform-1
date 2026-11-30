package com.platform1.discount.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.function.IntSupplier;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.DefaultApplicationArguments;

class CommandRunnerTest {

    @Test
    void runsTheNamedCommandAndKeepsItsExitCode() {
        CommandRunner runner = new CommandRunner(List.of(command("seed", () -> ToolkitCommand.REFUSED)));

        runner.run(new DefaultApplicationArguments("seed", "--seed.users=10"));

        assertThat(runner.getExitCode()).isEqualTo(ToolkitCommand.REFUSED);
    }

    @Test
    void noCommandOrAnUnknownOneOrTwoCommandsIsAUsageError() {
        for (String[] args : List.of(new String[] {}, new String[] {"backfil"}, new String[] {"seed", "seed"})) {
            CommandRunner runner = new CommandRunner(List.of(command("seed", () -> ToolkitCommand.OK)));
            runner.run(new DefaultApplicationArguments(args));
            assertThat(runner.getExitCode()).as(String.join(" ", args)).isEqualTo(ToolkitCommand.USAGE);
        }
    }

    @Test
    void anExceptionBecomesExitCodeFailedAndTheRunIdIsCleared() {
        String[] seenRunId = new String[1];
        CommandRunner runner = new CommandRunner(List.of(command("seed", () -> {
            seenRunId[0] = MDC.get("runId");
            throw new IllegalStateException("boom");
        })));

        runner.run(new DefaultApplicationArguments("seed"));

        assertThat(runner.getExitCode()).isEqualTo(ToolkitCommand.FAILED);
        assertThat(seenRunId[0]).hasSize(36);
        assertThat(MDC.get("runId")).isNull();
    }

    private static ToolkitCommand command(String name, IntSupplier body) {
        return new ToolkitCommand() {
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
