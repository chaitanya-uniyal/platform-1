package com.platform1.discount.migration;

/** One toolkit command (seed, and later backfill, parity...). Each is a Spring bean, chosen by {@link #name()}. */
public interface ToolkitCommand {

    /** Exit codes shared by every command. */
    int OK = 0;
    int USAGE = 2;
    int REFUSED = 3;
    int FAILED = 1;

    /** The first command-line argument that selects this command. */
    String name();

    /** One line for the usage message. */
    String description();

    /** Runs the command and returns its exit code. Unexpected exceptions are mapped to {@link #FAILED} by the runner. */
    int run();
}
