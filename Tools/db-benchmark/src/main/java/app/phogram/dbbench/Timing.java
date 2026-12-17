package app.phogram.dbbench;

import java.util.Arrays;

/** How long something took, over several runs. */
final class Timing {

    /** Called once per run, with the run's number from 0. */
    interface Work {
        void run(int index) throws Exception;
    }

    private final long[] sorted;

    private Timing(long[] nanos) {
        Arrays.sort(nanos);
        sorted = nanos;
    }

    static Timing of(int runs, Work work) throws Exception {
        long[] nanos = new long[runs];
        for (int i = 0; i < runs; i++) {
            long start = System.nanoTime();
            work.run(i);
            nanos[i] = System.nanoTime() - start;
        }
        return new Timing(nanos);
    }

    double median() {
        return millis(sorted[sorted.length / 2]);
    }

    /** Nineteen runs in twenty were no slower than this. */
    double high() {
        return millis(sorted[(sorted.length - 1) * 95 / 100]);
    }

    static double millis(long nanos) {
        return nanos / 1_000_000.0;
    }
}
