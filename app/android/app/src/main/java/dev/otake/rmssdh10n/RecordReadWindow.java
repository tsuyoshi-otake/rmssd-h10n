package dev.otake.rmssdh10n;

import java.util.function.BooleanSupplier;

/**
 * The H10 record read in progress, as the stream watchdog sees it (#40). A long read can stop
 * RR, and a forced reconnect then would only throw the read away. So while a read of the
 * current link runs, no silence is counted, and afterwards silence counts from the read's end.
 * A read left over from a dropped link does not hold back the next link's watchdog. A dead
 * link still ends its read: the SDK gives up 90 s after the last packet. Reads are serial (the
 * recording lane), where begin and end are called; queries come from any thread.
 */
final class RecordReadWindow {
    private volatile BooleanSupplier read;   // null: no read; answers whether its link is current
    private volatile long endedAt;

    void begin(BooleanSupplier sameLink) { read = sameLink; }

    void end(long now) {
        if (reading()) endedAt = now;   // before clearing, so a query never misses both
        read = null;
    }

    /** Whether a read of the current link is running. */
    boolean reading() {
        BooleanSupplier sameLink = read;
        return sameLink != null && sameLink.getAsBoolean();
    }

    /** Where RR silence that began at {@code since} may be counted from. */
    long silentSince(long since, long now) {
        return reading() ? now : Math.max(since, endedAt);
    }
}
