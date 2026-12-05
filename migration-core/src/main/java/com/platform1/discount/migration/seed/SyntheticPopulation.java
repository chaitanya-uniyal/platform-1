package com.platform1.discount.migration.seed;

import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * A deterministic, SYNTHETIC user population with skewed activity, for the Initiative 2 migration (the toolkit's
 * {@code seed}) and the Initiative 3a refresh pipeline (the order histories of the same users). In migration-core since
 * Initiative 3a, Phase 1, so both modules build the same users from the same parameters.
 *
 * <p><b>Skew.</b> Users are ranked k = 1..N by activity, with weight k^-s / H (Zipf, H = sum of k^-s). The same s
 * drives the read traffic (infra/k6 draws rank k with this probability) and the write history here, so the users who
 * read most are also the ones with the longest write history. Every user has placed at least one order (an
 * entitlement row exists only after an order event); the extra orders follow the weight:
 * {@code orders(k) = 1 + floor((meanOrders - 1) * N * k^-s / H + U)}, with U uniform in [0, 1) ("stochastic
 * rounding": the expected value is exactly the real number, so totals add up).
 *
 * <p><b>Keys.</b> The user ID is not the rank: {@code id(k) = ((k - 1) * P mod N) + 1} with P coprime to N (so it is a
 * permutation) and close to N / golden ratio (so consecutive ranks land far apart). Hot users are scattered across the
 * key space, as they are in a real table where the ID is assigned at sign-up. IDs are zero-padded
 * ({@code usr-0000001}), so text order is numeric order.
 *
 * <p><b>Determinism.</b> Every random number is a hash of (seed, rank, purpose), not a draw from a shared generator,
 * so any one user can be recomputed alone (the backfill and parity tests rely on that) and the population does not
 * depend on the order in which it is generated.
 */
public final class SyntheticPopulation implements Iterable<SyntheticUser> {

    public static final String ID_PREFIX = "usr-";

    private static final double INVERSE_GOLDEN_RATIO = 0.6180339887498949;
    private static final long DAY_MS = Duration.ofDays(1).toMillis();
    private static final int U_ORDERS = 1;
    private static final int U_CANCELLED = 2;
    private static final int U_LAST_ACTIVITY = 3;
    private static final int U_REGISTERED = 4;

    private final PopulationParameters p;
    private final double harmonic;
    private final long multiplier;
    private final long inverseMultiplier;
    private final int idDigits;
    private final long historyStartMs;

    public SyntheticPopulation(PopulationParameters parameters) {
        this.p = parameters;
        this.harmonic = harmonic(parameters.users(), parameters.exponent());
        this.multiplier = coprimeMultiplier(parameters.users());
        this.inverseMultiplier = BigInteger.valueOf(multiplier).modInverse(BigInteger.valueOf(parameters.users())).longValue();
        this.idDigits = Integer.toString(parameters.users()).length();
        this.historyStartMs = parameters.asOf().toEpochMilli() - parameters.historyDays() * DAY_MS;
    }

    public PopulationParameters parameters() {
        return p;
    }

    public int size() {
        return p.users();
    }

    /** The share of all activity that comes from the user of this rank: k^-s / H. */
    public double weight(int rank) {
        checkRank(rank);
        return Math.pow(rank, -p.exponent()) / harmonic;
    }

    /** The expected number of orders placed by this rank; {@link SyntheticUser#ordersPlaced()} is this, rounded. */
    public double expectedOrders(int rank) {
        return 1 + (p.meanOrders() - 1) * p.users() * weight(rank);
    }

    public SyntheticUser user(int rank) {
        long orders = 1 + (long) Math.floor(expectedOrders(rank) - 1 + uniform(rank, U_ORDERS));
        long cancelled = (long) Math.floor(orders * p.cancelProbability() + uniform(rank, U_CANCELLED));
        long asOfMs = p.asOf().toEpochMilli();
        // More orders -> more recent last activity: the mean age is the history window divided by the order count.
        long lastMs = asOfMs - (long) (uniform(rank, U_LAST_ACTIVITY) * p.historyDays() * DAY_MS / orders);
        long registeredMs = historyStartMs + (long) (uniform(rank, U_REGISTERED) * (lastMs - historyStartMs));
        return new SyntheticUser(rank, userId(rank), orders, cancelled, orders + cancelled,
                Instant.ofEpochMilli(registeredMs), Instant.ofEpochMilli(lastMs));
    }

    public String userId(int rank) {
        checkRank(rank);
        long idNumber = (rank - 1L) * multiplier % p.users() + 1;
        return ID_PREFIX + "0".repeat(idDigits - Long.toString(idNumber).length()) + idNumber;
    }

    /** The inverse of {@link #userId(int)}. */
    public int rankOf(String userId) {
        if (userId == null || userId.length() != ID_PREFIX.length() + idDigits || !userId.startsWith(ID_PREFIX)) {
            throw new IllegalArgumentException("not a user of this population: " + userId);
        }
        // Digits only: Long.parseLong would also accept "+001", a second spelling of the same key.
        String digits = userId.substring(ID_PREFIX.length());
        if (!digits.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw new IllegalArgumentException("not a user of this population: " + userId);
        }
        long idNumber = Long.parseLong(digits);
        if (idNumber < 1 || idNumber > p.users()) {
            throw new IllegalArgumentException("not a user of this population: " + userId);
        }
        return (int) ((idNumber - 1) * inverseMultiplier % p.users() + 1);
    }

    /** Users in primary-key order (usr-0000001, usr-0000002, ...), the order a table filled at sign-up would have. */
    @Override
    public Iterator<SyntheticUser> iterator() {
        return new Iterator<>() {
            private int nextId = 1;

            @Override
            public boolean hasNext() {
                return nextId <= p.users();
            }

            @Override
            public SyntheticUser next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                int idNumber = nextId++;
                return user((int) ((idNumber - 1L) * inverseMultiplier % p.users() + 1));
            }
        };
    }

    /** Uniform in [0, 1), a pure function of (seed, rank, purpose): SplitMix64's finaliser applied twice. */
    double uniform(int rank, int purpose) {
        long h = mix(p.randomSeed() + rank * 0x9E3779B97F4A7C15L + purpose * 0xD1B54A32D192ED03L);
        return (mix(h) >>> 11) * 0x1.0p-53;
    }

    private static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private void checkRank(int rank) {
        if (rank < 1 || rank > p.users()) {
            throw new IllegalArgumentException("rank must be in 1.." + p.users() + ", was " + rank);
        }
    }

    /** Sum of k^-s for k = 1..n, added smallest first to limit rounding error. */
    static double harmonic(int n, double s) {
        double sum = 0;
        for (int k = n; k >= 1; k--) {
            sum += Math.pow(k, -s);
        }
        return sum;
    }

    /** The smallest P >= round(n / golden ratio) that shares no factor with n, so k -> k * P mod n is a permutation. */
    static long coprimeMultiplier(int n) {
        long candidate = Math.max(1, Math.round(n * INVERSE_GOLDEN_RATIO));
        while (BigInteger.valueOf(candidate).gcd(BigInteger.valueOf(n)).intValue() != 1) {
            candidate++;
        }
        return candidate;
    }
}
