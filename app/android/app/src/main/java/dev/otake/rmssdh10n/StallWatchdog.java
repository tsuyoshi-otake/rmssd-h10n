package dev.otake.rmssdh10n;

import java.util.function.DoubleSupplier;

/**
 * Decides what to do about a connected link that delivers no RR. First it re-subscribes the
 * streams (gentle). If RR still does not come, it forces a clean reconnect: three times at the
 * quick spacing, then again 5, 10 and then every 20 minutes after the previous one (each up to
 * 25 % later), so a link that only a new connection can heal keeps being retried without churn
 * (#37). RR flowing, or a reconnect the user asked for, starts a new episode. Used from one
 * thread (the engine tick).
 */
final class StallWatchdog {
    enum Action { NONE, NUDGE, FORCE }

    static final long STREAM_MS = 35_000;   // no RR this long ⇒ first (gentle) nudge
    static final long ACTION_MS = 45_000;   // min spacing between actions
    static final long FORCE_MS = 70_000;    // no RR this long ⇒ a forced reconnect may follow
    static final int QUICK_FORCES = 3;      // forced reconnects at the quick spacing
    private static final long[] SLOW_GAPS_MS = { 5 * 60_000L, 10 * 60_000L, 20 * 60_000L };

    private final DoubleSupplier jitter;    // [0, 1)
    private long lastActionAt;
    private long nextForceAt;               // when the next spaced-out force is due
    private int forces;                     // this episode

    StallWatchdog(DoubleSupplier jitter) { this.jitter = jitter; }

    /** Forced reconnects issued in this episode. */
    int forces() { return forces; }

    /** RR flows: the next silence is a new episode. */
    void delivering() { forces = 0; }

    /** The user asked for a reconnect: a new episode, and none of ours on top of theirs. */
    void rearm(long now) {
        delivering();
        lastActionAt = now;
    }

    /** What to do now for a connected link that has been silent since {@code silentSince}. */
    Action silent(long now, long silentSince) {
        long quiet = now - silentSince;
        if (quiet <= STREAM_MS) return Action.NONE;
        boolean spaced = now - lastActionAt > ACTION_MS;
        boolean forceDue = forces < QUICK_FORCES ? spaced : now >= nextForceAt;
        if (quiet > FORCE_MS && forceDue) {
            lastActionAt = now;
            forces++;
            if (forces >= QUICK_FORCES) {
                long gap = SLOW_GAPS_MS[Math.min(forces - QUICK_FORCES, SLOW_GAPS_MS.length - 1)];
                nextForceAt = now + gap + (long) (gap / 4 * jitter.getAsDouble());
            }
            return Action.FORCE;
        }
        if (!spaced) return Action.NONE;
        lastActionAt = now;
        return Action.NUDGE;
    }
}
