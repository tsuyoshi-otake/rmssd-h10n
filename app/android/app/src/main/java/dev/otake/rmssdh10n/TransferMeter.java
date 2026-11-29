package dev.otake.rmssdh10n;

import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Progress of one H10 record read, from the size of each PS-FTP packet: a line at most every
 * {@link #PROGRESS_MS} while data arrives, and a last line saying how the read ended, so that a
 * transfer that stopped and one that was only slow can be told apart (#35). Packets arrive on
 * the SDK's callback thread, the end on the reading thread. Pure Java.
 */
final class TransferMeter {
    static final long PROGRESS_MS = 5_000;

    private final LongSupplier clock;
    private final Consumer<String> log;
    private final long startedAt;
    private long lastPacketAt, reportedAt, longestWait, packets, bytes;
    private boolean finished;

    TransferMeter(LongSupplier clock, Consumer<String> log) {
        this.clock = clock;
        this.log = log;
        startedAt = clock.getAsLong();
        lastPacketAt = startedAt;
        reportedAt = startedAt;
    }

    synchronized void packet(long size) {
        if (finished) return;
        long now = clock.getAsLong();
        longestWait = Math.max(longestWait, now - lastPacketAt);
        lastPacketAt = now;
        packets++;
        bytes += size;
        if (now - reportedAt < PROGRESS_MS) return;
        reportedAt = now;
        log.accept("H10 record transfer: " + received(now));
    }

    synchronized void finish(boolean completed) {
        if (finished) return;
        finished = true;
        long now = clock.getAsLong();
        String outcome = "H10 record transfer " + (completed ? "completed: " : "failed: ");
        if (packets == 0) {
            log.accept(outcome + "no packet in " + (now - startedAt) + " ms");
            return;
        }
        long quiet = now - lastPacketAt;
        log.accept(outcome + received(now) + ", longest wait " + Math.max(longestWait, quiet)
                + " ms, last packet " + quiet + " ms before the end");
    }

    private String received(long now) {
        return packets + " packets, " + bytes + " bytes in " + (now - startedAt) + " ms";
    }
}
