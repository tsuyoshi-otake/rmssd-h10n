package dev.otake.rmssdh10n;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Link priority for one H10 record read (#35): raised from the H10's first PS-FTP packet on, so
 * that no link update runs while the H10 takes the request, and lowered again when the read ends
 * if it was raised. Packets arrive on the SDK's callback thread, where nothing may be thrown;
 * the end comes from the reading thread. Pure Java.
 */
final class RecordReadPriority {
    private final BooleanSupplier raise;
    private final Runnable lower;
    private final Consumer<String> log;
    private boolean raised, ended;

    RecordReadPriority(BooleanSupplier raise, Runnable lower, Consumer<String> log) {
        this.raise = raise;
        this.lower = lower;
        this.log = log;
    }

    synchronized void packet() {
        if (raised || ended) return;
        raised = true;
        String answer;
        try {
            answer = raise.getAsBoolean() ? "requested" : "request refused";
        } catch (RuntimeException e) {
            answer = "failed: " + e.getClass().getSimpleName();
        }
        log.accept("high-priority link for the H10 record read: " + answer);
    }

    synchronized void end() {
        if (ended) return;
        ended = true;
        if (raised) lower.run();
    }
}
