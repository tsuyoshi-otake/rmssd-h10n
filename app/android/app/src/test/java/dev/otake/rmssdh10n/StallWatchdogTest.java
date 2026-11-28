package dev.otake.rmssdh10n;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import dev.otake.rmssdh10n.StallWatchdog.Action;

/** #37: a silent link keeps being retried, quickly at first and then spaced out. */
public class StallWatchdogTest {
    private static final long TICK = 1000;
    private static final long T0 = 1_000_000_000L;   // when the silent connection began

    /** One-second engine ticks over a silent link; returns the seconds after T0 of each
     *  forced reconnect. With {@code reconnectMs > 0} every force drops the link for that
     *  long, and the new connection (silent too) restarts the silence. */
    private static List<Long> forceTimes(StallWatchdog dog, long durationMs, long reconnectMs) {
        List<Long> forces = new ArrayList<>();
        long connectedSince = T0;
        for (long now = T0; now <= T0 + durationMs; now += TICK) {
            if (now < connectedSince) continue;   // reconnecting: the watchdog does not run
            if (dog.silent(now, connectedSince) == Action.FORCE) {
                forces.add((now - T0) / 1000);
                if (reconnectMs > 0) connectedSince = now + reconnectMs;
            }
        }
        return forces;
    }

    private static List<Long> gaps(List<Long> times) {
        List<Long> out = new ArrayList<>();
        for (int i = 1; i < times.size(); i++) out.add(times.get(i) - times.get(i - 1));
        return out;
    }

    @Test public void aNudgeComesFirstAndActionsAreSpaced() {
        StallWatchdog dog = new StallWatchdog(() -> 0);
        assertEquals(Action.NONE, dog.silent(T0 + 35_000, T0));
        assertEquals(Action.NUDGE, dog.silent(T0 + 35_001, T0));
        assertEquals(Action.NONE, dog.silent(T0 + 80_001, T0));   // 45 s not yet exceeded
        assertEquals(Action.FORCE, dog.silent(T0 + 80_002, T0));
        assertEquals(1, dog.forces());
    }

    @Test public void threeQuickForcesThenFiveTenAndEveryTwentyMinutes() {
        StallWatchdog dog = new StallWatchdog(() -> 0);
        List<Long> forces = forceTimes(dog, 100 * 60_000L, 0);
        assertEquals(List.of(82L, 128L, 174L, 474L, 1074L, 2274L, 3474L, 4674L, 5874L), forces);
    }

    @Test public void theSpacingHoldsWhenEachForceReconnects() {
        List<Long> forces = forceTimes(new StallWatchdog(() -> 0), 3 * 3600_000L, 8_000);
        List<Long> gaps = gaps(forces);
        assertEquals(List.of(92L, 92L, 300L, 600L, 1200L, 1200L), gaps.subList(0, 6));
        for (long gap : gaps.subList(4, gaps.size())) assertEquals(1200L, gap);
    }

    /** The jitter only delays, by at most a quarter of the gap. */
    @Test public void jitterDelaysEachSpacedForceByUpToAQuarter() {
        List<Long> gaps = gaps(forceTimes(new StallWatchdog(() -> 0.999999), 2 * 3600_000L, 0));
        assertEquals(List.of(46L, 46L, 375L, 750L, 1500L, 1500L), gaps.subList(0, 6));
    }

    @Test public void aDayOfSilenceNeverStopsRetrying() {
        List<Long> forces = forceTimes(new StallWatchdog(() -> 0.5), 24 * 3600_000L, 8_000);
        assertTrue("forces: " + forces.size(), forces.size() > 60);
        long last = forces.get(forces.size() - 1);
        assertTrue("last force at " + last, 24 * 3600 - last <= 1500);
    }

    @Test public void deliveringStartsANewEpisode() {
        StallWatchdog dog = new StallWatchdog(() -> 0);
        forceTimes(dog, 20 * 60_000L, 0);
        assertTrue(dog.forces() > StallWatchdog.QUICK_FORCES);
        dog.delivering();
        assertEquals(0, dog.forces());
        long silentAgain = T0 + 60 * 60_000L;
        assertEquals(Action.NUDGE, dog.silent(silentAgain + 36_000, silentAgain));
        assertEquals(Action.FORCE, dog.silent(silentAgain + 82_000, silentAgain));
        assertEquals(1, dog.forces());
    }

    @Test public void aUserReconnectIsNotDoubledAndRestartsTheEpisode() {
        StallWatchdog dog = new StallWatchdog(() -> 0);
        forceTimes(dog, 20 * 60_000L, 0);
        long asked = T0 + 20 * 60_000L;
        dog.rearm(asked);
        assertEquals(0, dog.forces());
        assertEquals(Action.NONE, dog.silent(asked + 45_000, T0));
        assertEquals(Action.FORCE, dog.silent(asked + 45_001, T0));
    }
}
