import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.concurrent.locks.LockSupport;

/**
 * Phase 8 diagnostic: is a stall in the app, or is the CPU itself missing or slower? Sleeps 1 ms in a loop and reports
 * every wake-up that came late. Run one copy pinned to the app's core and one to another core (see probe.sh). If the
 * copy on the app's core sees the same gap as the app, the core (the Docker VM's vCPU, run by macOS) was not running at
 * all; if it does not, the stall is inside the app's container (JVM pauses, its own threads).
 *
 * <p>A late wake-up cannot show a core that runs but runs SLOWER (the vCPU moved to an efficiency core). So once a
 * second the probe also does a fixed amount of integer work and reports the THREAD CPU time it took: waiting for the
 * core (contention with the app) does not count as CPU time, a slower core does.
 *
 * Output, one line each: {@code GAP <epoch ms at wake-up> <late by ms>} for every wake-up later than the threshold,
 * {@code WORK <epoch ms> <cpu us> <wall us>} once a second, and {@code TICK <epoch ms> <max late ms in the last 10 s>
 * <wake-ups>}. Allocates nothing in the loop, so it has no GC of its own. Usage: {@code java StallProbe <threshold ms>
 * <seconds>}.
 */
public final class StallProbe {
    private static final int WORK_ITERATIONS = 2_000_000;
    private static long sink;

    /** A fixed amount of integer work (xorshift); the result goes to a field so the JIT cannot remove it. */
    private static void work() {
        long x = sink | 1;
        for (int i = 0; i < WORK_ITERATIONS; i++) {
            x ^= x << 13;
            x ^= x >>> 7;
            x ^= x << 17;
        }
        sink = x;
    }

    public static void main(String[] args) {
        ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        long workNs = 1_000_000_000L;
        long nextWork = System.nanoTime() + workNs;
        long thresholdNs = Long.parseLong(args[0]) * 1_000_000L;
        long endNs = System.nanoTime() + Long.parseLong(args[1]) * 1_000_000_000L;
        long sleepNs = 1_000_000L;
        long tickNs = 10_000_000_000L;
        long nextTick = System.nanoTime() + tickNs;
        long maxLate = 0;
        long wakeups = 0;
        while (true) {
            long before = System.nanoTime();
            LockSupport.parkNanos(sleepNs);
            long after = System.nanoTime();
            long late = after - before - sleepNs;
            wakeups++;
            if (late > maxLate) {
                maxLate = late;
            }
            if (late > thresholdNs) {
                System.out.println("GAP " + System.currentTimeMillis() + " " + late / 1_000_000L);
            }
            if (after >= nextWork) {
                long cpu0 = mx.getCurrentThreadCpuTime();
                long wall0 = System.nanoTime();
                work();
                long cpu = mx.getCurrentThreadCpuTime() - cpu0;
                long wall = System.nanoTime() - wall0;
                System.out.println("WORK " + System.currentTimeMillis() + " " + cpu / 1_000L + " " + wall / 1_000L);
                nextWork += workNs;
            }
            if (after >= nextTick) {
                System.out.println("TICK " + System.currentTimeMillis() + " " + maxLate / 1_000_000L + " " + wakeups);
                maxLate = 0;
                wakeups = 0;
                nextTick += tickNs;
            }
            if (after >= endNs) {
                return;
            }
        }
    }
}
