package com.platform1.discount.refresh;

/** One refresh-pipeline command. Each is a Spring bean, chosen by {@link #name()}. */
public interface PipelineCommand {

    /** Exit codes shared by every command (the same as migration-toolkit's, so scripts treat both tools alike). */
    int OK = 0;
    int FAILED = 1;
    int USAGE = 2;
    int REFUSED = 3;

    /** The first command-line argument that selects this command. */
    String name();

    /** One line for the usage message. */
    String description();

    /** Runs the command and returns its exit code. Unexpected exceptions are mapped to {@link #FAILED} by the runner. */
    int run();
}
