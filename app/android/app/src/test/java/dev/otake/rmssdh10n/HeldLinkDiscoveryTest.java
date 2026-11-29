package dev.otake.rmssdh10n;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.PriorityQueue;

import org.junit.Test;

/** #37: finishing a connection the SDK reported without discovering the services, and (#40)
 *  re-enabling the notifications that such a late discovery loses. */
public class HeldLinkDiscoveryTest {
    private static final class FakeServices implements HeldLinkDiscovery.Services {
        final List<String> calls = new ArrayList<>();
        final List<Long> startedAt = new ArrayList<>();
        final List<Long> repairedAt = new ArrayList<>();
        final Clock clock;
        boolean discovered;
        /** When a started discovery completes, relative to its start; negative = never. */
        long completesAfterMs = -1;
        boolean throwOnDiscover;
        /** GATT operations in the SDK's queue. */
        int queued;
        /** Notifications that the repair would find missing. */
        int missing;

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
        @Override public int queuedOperations() { return queued; }
        @Override public int enableMissingNotifications() {
            calls.add("repair");
            repairedAt.add(clock.now);
            return missing;
        }
        void queuedAt(long time, int operations) {
            clock.after(time - clock.now, () -> queued = operations);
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
        assertEquals(Arrays.asList("discover", "start", "repair"), services.calls);
        // One poll after the poll that saw them: the SDK is filling its queue until then.
        assertEquals(Arrays.asList(HeldLinkDiscovery.CHECK_AFTER_MS + 3 * HeldLinkDiscovery.POLL_MS),
                services.startedAt);
    }

    @Test public void theQueueIsStartedWithinTheTimeTheSdkWaitsForServices() {
        services.completesAfterMs = 100;
        check();
        clock.runAll();
        assertTrue(services.startedAt.get(0) < 10_000);
    }

    @Test public void missedNotificationsAreReEnabledOnceTheQueueStaysEmpty() {
        services.completesAfterMs = 100;
        services.queued = 5;
        services.missing = 1;
        check();
        services.queuedAt(3_900, 0);
        clock.runAll();
        assertEquals(Arrays.asList("discover", "start", "repair"), services.calls);
        // The queue is empty from 3.9 s: seen empty at 4.0 s and still empty at 4.5 s.
        assertEquals(Collections.singletonList(4_500L), services.repairedAt);
        assertEquals("re-enabled notifications the late discovery missed: 1", log.get(log.size() - 1));
        assertEquals(4_500, clock.now);
    }

    @Test public void aQueueSeenEmptyOnlyOnceIsNotYetDrained() {
        services.completesAfterMs = 100;   // started at 2.0 s, then polled every 0.5 s
        services.queued = 2;
        check();
        services.queuedAt(2_400, 0);
        services.queuedAt(2_600, 1);       // the SDK queued another operation
        services.queuedAt(3_100, 0);
        clock.runAll();
        assertEquals(Collections.singletonList(4_000L), services.repairedAt);
    }

    @Test public void aQueueThatNeverDrainsEndsTheCheckWithoutARepair() {
        services.completesAfterMs = 100;
        services.queued = 3;
        check();
        clock.runAll();
        assertEquals(Arrays.asList("discover", "start"), services.calls);
        assertEquals(services.startedAt.get(0)
                + HeldLinkDiscovery.MAX_DRAIN_POLLS * HeldLinkDiscovery.POLL_MS, clock.now);
        assertEquals("the GATT queue did not drain: missed notifications not checked",
                log.get(log.size() - 1));
    }

    @Test public void aLinkLostBeforeTheQueueDrainsIsNotRepaired() {
        services.completesAfterMs = 100;
        services.queued = 3;
        check();
        clock.runUntil(2_600);
        current = false;
        services.queuedAt(2_700, 0);
        clock.runAll();
        assertEquals(Arrays.asList("discover", "start"), services.calls);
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
