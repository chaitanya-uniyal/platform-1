package com.platform1.discount.refresh;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.stereotype.Component;

/**
 * Picks the command named by the first non-option argument, runs it once, and keeps its exit code for
 * {@code SpringApplication.exit}. Every log line of the run carries {@code runId} (the correlation ID of a batch job:
 * one ID per invocation, so the lines of one run can be found among many).
 */
@Component
public class CommandRunner implements ApplicationRunner, ExitCodeGenerator {

    private static final Logger log = LoggerFactory.getLogger(CommandRunner.class);

    private final Map<String, PipelineCommand> commands;
    private int exitCode = PipelineCommand.USAGE;

    public CommandRunner(List<PipelineCommand> commands) {
        this.commands = commands.stream().collect(Collectors.toUnmodifiableMap(PipelineCommand::name, Function.identity()));
    }

    @Override
    public void run(ApplicationArguments args) {
        List<String> names = args.getNonOptionArgs();
        if (names.size() != 1 || !commands.containsKey(names.get(0))) {
            log.error("usage: refresh-pipeline <command> [--key=value ...]; got {}; commands: {}", names, usage());
            exitCode = PipelineCommand.USAGE;
            return;
        }
        PipelineCommand command = commands.get(names.get(0));
        MDC.put("runId", UUID.randomUUID().toString());
        try {
            log.info("command {} starting", command.name());
            exitCode = command.run();
            log.info("command {} finished with exit code {}", command.name(), exitCode);
        } catch (RuntimeException e) {
            log.error("command {} failed", command.name(), e);
            exitCode = PipelineCommand.FAILED;
        } finally {
            MDC.remove("runId");
        }
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }

    private String usage() {
        return commands.values().stream()
                .map(c -> c.name() + " (" + c.description() + ")")
                .sorted()
                .collect(Collectors.joining(", "));
    }
}
