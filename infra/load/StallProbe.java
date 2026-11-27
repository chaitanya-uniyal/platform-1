import java.util.concurrent.locks.LockSupport;

/**
 * Phase 8 diagnostic: is a stall in the app, or is the CPU itself missing? Sleeps 1 ms in a loop and reports every
 * wake-up that came late. Run one copy pinned to the app's core and one to another core (see probe.sh). If the copy on
 * the app's core sees the same gap as the app, the core (the Docker VM's vCPU, run by macOS) was not running at all; if
 * it does not, the stall is inside the app's container (JVM pauses, its own threads).
 *
 * Output, one line each: {@code GAP <epoch ms at wake-up> <late by ms>} for every wake-up later than the threshold, and
 * {@code TICK <epoch ms> <max late ms in the last 10 s> <wake-ups>}. Allocates nothing in the loop, so it has no GC of its
 * own. Usage: {@code java StallProbe <threshold ms> <seconds>}.
 */
public final class StallProbe {
    public static void main(String[] args) {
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
