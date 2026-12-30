package voxybenchdata;

/** A receipt for completed calls, including repeats, in one isolated client session. */
public final class Counters {
    private static final long[][] buckets = new long[600][6];
    private static long start;

    public static synchronized void start() {
        if (start != 0) throw new AssertionError("Multiple session starts");
        start = System.nanoTime();
    }

    public static synchronized void record(int index, long amount) {
        if (start != 0) buckets[(int)((System.nanoTime() - start) / 1_000_000_000L)][index] += amount;
    }

    public static synchronized void report() {
        long nanos = System.nanoTime() - start;
        start = 0;
        System.out.println("VOXY_DURATION " + nanos);
        for (int second = 0; second <= nanos / 1_000_000_000L; ++second) {
            System.out.println("VOXY_BUCKET " + second + " " + java.util.Arrays.toString(buckets[second]));
        }
    }
}
