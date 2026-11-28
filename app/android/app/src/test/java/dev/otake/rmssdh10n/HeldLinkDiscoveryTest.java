package dev.otake.rmssdh10n;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.PriorityQueue;

import org.junit.Test;

/** #37: finishing a connection the SDK reported without discovering the services. */
public class HeldLinkDiscoveryTest {
    private static final class FakeServices implements HeldLinkDiscovery.Services {
        final List<String> calls = new ArrayList<>();
        final List<Long> startedAt = new ArrayList<>();
        final Clock clock;
        boolean discovered;
        /** When a started discovery completes, relative to its start; negative = never. */
        long completesAfterMs = -1;
        boolean throwOnDiscover;

        FakeServices(Clock clock) { this.clock = clock; }

        @Override public boolean discovered() { return discovered; }
        @Override public void discover() {
            calls.add("discover");
            if (throwOnDiscover) throw new IllegalStateException("synthetic SDK failure");
            if (completesAfterMs >= 0) clock.after(completesAfterMs, () -> discovered = true);
        }
        @Override public void startQueuedOperations() {
            calls.add("start");
            startedAt.add(clock.now);
        }
    }

    /** Virtual time: tasks run in due order (ties in scheduling order). */
    private static final class Clock implements HeldLinkDiscovery.Later {
        private static final class Task implements Comparable<Task> {
            final long due; final long seq; final Runnable run;
            Task(long due, long seq, Runnable run) { this.due = due; this.seq = seq; this.run = run; }
            @Override public int compareTo(Task o) {
                return due != o.due ? Long.compare(due, o.due) : Long.compare(seq, o.seq);
            }
        }
        long now;
        private long seq;
        private final PriorityQueue<Task> tasks = new PriorityQueue<>();

        @Override public void after(long delayMs, Runnable task) {
            tasks.add(new Task(now + delayMs, seq++, task));
        }
        void runUntil(long time) {
            while (!tasks.isEmpty() && tasks.peek().due <= time) {
                Task t = tasks.poll();
                now = t.due;
                t.run.run();
            }
            now = time;
        }
        void runAll() { while (!tasks.isEmpty()) runUntil(tasks.peek().due); }
    }

    private final Clock clock = new Clock();
    private final FakeServices services = new FakeServices(clock);
    private final List<String> log = new ArrayList<>();
    private boolean current = true;

    private void check() {
        HeldLinkDiscovery.check(services, () -> current, clock, log::add);
    }

    @Test public void anOrdinaryConnectionIsLeftAlone() {
        services.discovered = true;
        check();
        clock.runAll();
        assertEquals(Collections.emptyList(), services.calls);
        assertEquals(Collections.emptyList(), log);
        assertEquals(HeldLinkDiscovery.CHECK_AFTER_MS, clock.now);
    }

    @Test public void missingServicesAreDiscoveredAndThenTheQueueIsStartedOnce() {
        services.completesAfterMs = 700;   // seen by the second poll
        check();
        clock.runUntil(HeldLinkDiscovery.CHECK_AFTER_MS - 1);
        assertEquals(Collections.emptyList(), services.calls);
        clock.runAll();
        assertEquals(Arrays.asList("discover", "start"), services.calls);
        // One poll after the poll that saw them: the SDK is filling its queue until then.
        assertEquals(Arrays.asList(HeldLinkDiscovery.CHECK_AFTER_MS + 3 * HeldLinkDiscovery.POLL_MS),
                services.startedAt);
    }

    @Test public void theWholeRepairFitsInTheTimeTheSdkWaitsForServices() {
        services.completesAfterMs = 100;
        check();
        clock.runAll();
        assertTrue(clock.now < 10_000);
    }

    @Test public void aSupersededConnectionIsNotTouched() {
        check();
        current = false;
        clock.runAll();
        assertEquals(Collections.emptyList(), services.calls);
    }

    @Test public void aLinkLostDuringDiscoveryEndsTheCheck() {
        services.completesAfterMs = 700;
        check();
        clock.runUntil(HeldLinkDiscovery.CHECK_AFTER_MS + 2 * HeldLinkDiscovery.POLL_MS);
        current = false;
        clock.runAll();
        assertEquals(Collections.singletonList("discover"), services.calls);
    }

    @Test public void aDiscoveryThatNeverFinishesEndsAfterTheSdkTimeout() {
        check();
        clock.runAll();
        assertEquals(Collections.singletonList("discover"), services.calls);
        assertEquals(HeldLinkDiscovery.CHECK_AFTER_MS
                + HeldLinkDiscovery.MAX_POLLS * HeldLinkDiscovery.POLL_MS, clock.now);
        assertTrue(HeldLinkDiscovery.MAX_POLLS * HeldLinkDiscovery.POLL_MS > 10_000);
        assertEquals("service discovery did not finish", log.get(log.size() - 1));
    }

    @Test public void anSdkFailureIsLoggedAndEndsTheCheck() {
        services.throwOnDiscover = true;
        check();
        clock.runAll();
        assertEquals(Collections.singletonList("discover"), services.calls);
        assertEquals("service discovery check failed: IllegalStateException", log.get(log.size() - 1));
    }
}
