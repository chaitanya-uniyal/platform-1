package com.platform1.discount.migration.scylla;

import static org.assertj.core.api.Assertions.assertThat;

import com.platform1.discount.migration.TestScylla;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.Network;
import org.testcontainers.scylladb.ScyllaDBContainer;

/**
 * EXPERIMENT (not part of {@code mvn verify}; it measures and shows, run it by name):
 * {@code mvn -B verify -Dtest=NONE -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=ConsistencyExperiment} from
 * migration-toolkit/. About 3 minutes; needs about 2.5 GB in the Docker VM.
 *
 * <p>A 3-node ScyllaDB cluster, keyspace with replication factor 3, the V1 entitlements table. Each query runs through
 * {@code cqlsh} inside a chosen node, so that node is the coordinator. Hinted handoff is OFF so a missed write stays
 * missed (with hints on, a returning node is usually repaired within seconds: the window shrinks but still exists).
 * Lines starting with RESULT are the evidence (copied to docs/data).
 */
class ConsistencyExperiment {

    static final String KS = "cl_exp";
    static final List<ScyllaDBContainer> NODES = new ArrayList<>();
    static Network network;

    @BeforeAll
    static void startCluster() {
        network = Network.newNetwork();
        for (int i = 1; i <= 3; i++) {
            @SuppressWarnings("resource")
            ScyllaDBContainer node = new ScyllaDBContainer(TestScylla.IMAGE)
                    .withNetwork(network)
                    .withNetworkAliases("node" + i)
                    .withCommand("--developer-mode=1", "--overprovisioned=1", "--smp=1", "--memory=512M",
                            "--max-networking-io-control-blocks=1000", "--seeds=node1",
                            "--hinted-handoff-enabled=false");
            node.start();   // one at a time: a node joins only after the previous one finished bootstrapping
            NODES.add(node);
            result("node" + i + " started at " + Instant.now());
        }
        cql(1, "ALL", "CREATE KEYSPACE " + KS + " WITH replication = {'class': 'NetworkTopologyStrategy', 'datacenter1': 3}");
        CqlMigration v1 = CqlMigrator.load(CqlMigrator.DEFAULT_LOCATION, KS).get(0);
        cql(1, "ALL", v1.statements().get(0));
        result("nodetool status:\n" + nodetool(1, "status"));
    }

    @AfterAll
    static void stopCluster() {
        for (int i = NODES.size(); i >= 1; i--) {
            unpause(i);
            NODES.get(i - 1).stop();
        }
        network.close();
    }

    @Test
    void staleReadsAtOneAndWhatQuorumChanges() {
        String user = "u-stale";
        write(1, "ALL", user, 1);
        result("wrote v1 at ALL through node1; ONE reads: node1=" + readVersion(1, "ONE", user) + " node2="
                + readVersion(2, "ONE", user) + " node3=" + readVersion(3, "ONE", user));

        pause(3);
        awaitDown(1, 3);
        write(1, "ONE", user, 2);
        result("node3 paused and seen DOWN; wrote v2 at ONE through node1");
        unpause(3);
        awaitUp(1, 3);

        long staleOne = readVersion(3, "ONE", user);
        result("node3 back; read at ONE through node3 -> v" + staleOne + (staleOne == 1 ? "  (STALE: node3 missed v2)" : ""));
        long quorum = readVersion(3, "QUORUM", user);
        result("read at QUORUM through node3 -> v" + quorum + "  (2 of 3 replicas: at least one has v2; newest timestamp wins)");
        long afterRepair = readVersion(3, "ONE", user);
        result("read at ONE through node3 again -> v" + afterRepair + (afterRepair == 2 ? "  (the QUORUM read repaired node3)" : ""));

        assertThat(staleOne).isEqualTo(1);
        assertThat(quorum).isEqualTo(2);
        assertThat(afterRepair).isEqualTo(2);
    }

    @Test
    void availabilityOneNodeDownThenTwo() {
        String user = "u-avail";
        write(1, "ALL", user, 1);

        pause(3);
        awaitDown(1, 3);
        result("1 of 3 down: QUORUM write -> " + outcome(() -> write(1, "QUORUM", user, 2))
                + "; QUORUM read -> " + outcome(() -> readVersion(1, "QUORUM", user)));

        pause(2);
        awaitDown(1, 2);
        String quorumWrite = outcome(() -> write(1, "QUORUM", user, 3));
        String quorumRead = outcome(() -> readVersion(1, "QUORUM", user));
        String oneWrite = outcome(() -> write(1, "ONE", user, 4));
        String oneRead = outcome(() -> readVersion(1, "ONE", user));
        result("2 of 3 down: QUORUM write -> " + quorumWrite + "; QUORUM read -> " + quorumRead
                + "; ONE write -> " + oneWrite + "; ONE read -> " + oneRead);
        unpause(2);
        unpause(3);
        awaitUp(1, 2);
        awaitUp(1, 3);

        assertThat(quorumWrite).startsWith("FAILED");
        assertThat(quorumRead).startsWith("FAILED");
        assertThat(oneWrite).isEqualTo("ok");
        assertThat(oneRead).isEqualTo("ok");
    }

    // ---- helpers ----

    static void write(int node, String cl, String user, long version) {
        cql(node, cl, "INSERT INTO " + KS + ".entitlements (user_id, first_order_eligible, repeat_tier, version, updated_at) "
                + "VALUES ('" + user + "', false, 'BRONZE', " + version + ", '2026-11-30T00:00:00Z') USING TIMESTAMP " + version);
    }

    static long readVersion(int node, String cl, String user) {
        String out = cql(node, cl, "SELECT version FROM " + KS + ".entitlements WHERE user_id = '" + user + "'");
        Matcher m = Pattern.compile("^\\s+(\\d+)\\s*$", Pattern.MULTILINE).matcher(out);
        if (!m.find()) {
            throw new IllegalStateException("no version in: " + out);
        }
        return Long.parseLong(m.group(1));
    }

    static String cql(int node, String cl, String statement) {
        try {
            ExecResult r = NODES.get(node - 1).execInContainer("cqlsh", "--request-timeout=5", "-e",
                    "CONSISTENCY " + cl + "; " + statement + ";");
            if (r.getExitCode() != 0) {
                throw new IllegalStateException(firstLine(r.getStderr()));
            }
            return r.getStdout();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static String outcome(Runnable r) {
        try {
            r.run();
            return "ok";
        } catch (IllegalStateException e) {
            return "FAILED: " + e.getMessage();
        }
    }

    static String nodetool(int node, String... args) {
        try {
            String[] cmd = new String[args.length + 1];
            cmd[0] = "nodetool";
            System.arraycopy(args, 0, cmd, 1, args.length);
            return NODES.get(node - 1).execInContainer(cmd).getStdout();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static void pause(int node) {
        DockerClientFactory.instance().client().pauseContainerCmd(NODES.get(node - 1).getContainerId()).exec();
    }

    static void unpause(int node) {
        try {
            DockerClientFactory.instance().client().unpauseContainerCmd(NODES.get(node - 1).getContainerId()).exec();
        } catch (RuntimeException alreadyRunning) {
            // not paused
        }
    }

    /** Waits until {@code observer} sees {@code target} as DN (down) in nodetool status, and reports how long it took. */
    static void awaitDown(int observer, int target) {
        awaitState(observer, target, "DN");
    }

    static void awaitUp(int observer, int target) {
        awaitState(observer, target, "UN");
    }

    static void awaitState(int observer, int target, String state) {
        String ip = NODES.get(target - 1).getContainerInfo().getNetworkSettings().getNetworks().values().iterator().next().getIpAddress();
        long start = System.nanoTime();
        while (Duration.ofNanos(System.nanoTime() - start).toSeconds() < 120) {
            for (String line : nodetool(observer, "status").split("\n")) {
                if (line.startsWith(state + " ") && line.contains(" " + ip + " ")) {
                    result("node" + observer + " sees node" + target + " as " + state + " after "
                            + Duration.ofNanos(System.nanoTime() - start).toMillis() + " ms");
                    return;
                }
            }
            sleep(500);
        }
        throw new IllegalStateException("node" + target + " never became " + state + " for node" + observer);
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static String firstLine(String s) {
        String t = s.strip();
        int nl = t.indexOf('\n');
        return nl < 0 ? t : t.substring(t.lastIndexOf('\n') + 1);
    }

    static void result(String line) {
        System.out.println("RESULT " + line);
    }
}
