package dev.otake.rmssdh10n;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

import dev.otake.rmssdh10n.StallWatchdog.Action;

/** #40: no RR silence is counted while an H10 record is read. */
public class RecordReadWindowTest {
    private final RecordReadWindow window = new RecordReadWindow();
    private boolean sameLink = true;

    @Test public void silenceOutsideAReadCountsFromWhereItBegan() {
        assertFalse(window.reading());
        assertEquals(1_000, window.silentSince(1_000, 50_000));
    }

    @Test public void noSilenceIsCountedWhileAReadRuns() {
        window.begin(() -> sameLink);
        assertTrue(window.reading());
        assertEquals(50_000, window.silentSince(1_000, 50_000));
    }

    @Test public void silenceAfterAReadCountsFromItsEnd() {
        window.begin(() -> sameLink);
        window.end(60_000);
        assertFalse(window.reading());
        assertEquals(60_000, window.silentSince(1_000, 70_000));
        assertEquals(65_000, window.silentSince(65_000, 70_000));   // RR came back after it
    }

    @Test public void aReadLeftFromADroppedLinkDoesNotHoldBackTheNextOne() {
        window.begin(() -> sameLink);
        sameLink = false;   // the link dropped; its read has not failed yet
        assertFalse(window.reading());
        assertEquals(20_000, window.silentSince(20_000, 90_000));
        window.end(95_000);
        assertEquals(20_000, window.silentSince(20_000, 99_000));
    }

    /** The engine's one-second tick: RR stops at 10 s, a record is read from 12 s to 200 s,
     *  and RR stays silent. Without the window the link would be torn down during the read. */
    @Test public void theWatchdogWaitsForTheReadAndThenCountsFromItsEnd() {
        StallWatchdog dog = new StallWatchdog(() -> 0);
        long lastRr = 10_000;
        List<String> actions = new ArrayList<>();
        for (long now = 11_000; now <= 300_000; now += 1_000) {
            if (now == 12_000) window.begin(() -> sameLink);
            if (now == 200_000) window.end(now);
            Action action = dog.silent(now, window.silentSince(lastRr, now));
            if (action != Action.NONE) actions.add(action + " at " + now / 1000);
        }
        assertEquals(Arrays.asList("NUDGE at 236", "FORCE at 282"), actions);
    }
}
