// RAL-1.6 WITH RAL-ECO-MC-1.0
package dev.epiphy.verification;

import com.sun.management.ThreadMXBean;
import java.util.function.LongSupplier;

/**
 * One loop for warmup and measurement. Keep reporting and calibration outside all windows.
 * Limitations: thread-local heap allocation only, in the active window configuration.
 */
public final class ClockAllocation {
    private static final int CALLS = 20_000;
    private static final int WARMUP = 20;
    private static final int MEASURED = 6;
    private static volatile Object sentinel;
    private static volatile long sink;

    public static void verify(ThreadMXBean bean, LongSupplier clock) {
        long tid = Thread.currentThread().getId();
        long start = bean.getThreadAllocatedBytes(tid);
        sentinel = new byte[128];
        long calibration = bean.getThreadAllocatedBytes(tid) - start;
        if (start < 0 || calibration < 128) throw new AssertionError("No response to allocation control");

        long[] bytes = new long[WARMUP + MEASURED];
        for (int round = 0; round < bytes.length; round++) {
            long value = 0;
            long before = bean.getThreadAllocatedBytes(tid);
            for (int i = 0; i < CALLS; i++) value ^= clock.getAsLong();
            long after = bean.getThreadAllocatedBytes(tid);
            sink = value;
            if (before < 0 || after < before) throw new AssertionError("Invalid thread allocation counters");
            bytes[round] = after - before;
        }
        System.out.println("Clock bytes per " + CALLS + " samples (" + WARMUP + " warmup, " +
            MEASURED + " measured): " + java.util.Arrays.toString(bytes));
        for (int i = WARMUP; i < bytes.length; i++)
            if (bytes[i] != 0) throw new AssertionError("Clock window " + i + " allocated " + bytes[i] + " bytes");
    }
}
