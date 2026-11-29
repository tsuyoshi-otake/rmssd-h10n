package dev.otake.rmssdh10n;

import org.junit.Test;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import static org.junit.Assert.*;

public class AccStreamScheduleTest {
    /** The contract of PolarBle.startAcc / disposeAcc: a live subscription is never replaced
     *  by another start, and its samples count only while its generation is the current one. */
    private static final class FakeStream {
        final AccStreamSchedule schedule;
        final List<String> events = new CopyOnWriteArrayList<>();
        private volatile Integer liveGeneration;

        FakeStream(AccStreamSchedule schedule) { this.schedule = schedule; }

        void start() {
            if (liveGeneration != null) return;
            liveGeneration = schedule.generation();
            events.add("start");
        }

        void stop() { liveGeneration = null; events.add("stop"); }

        boolean delivers() {
            Integer live = liveGeneration;
            return live != null && live == schedule.generation();
        }

        String lastEvent() { return events.isEmpty() ? null : events.get(events.size() - 1); }

        boolean awaitDelivery() throws InterruptedException {
            long until = System.currentTimeMillis() + 500;
            while (!delivers() && System.currentTimeMillis() < until) Thread.sleep(5);
            return delivers();
        }
    }

    @Test public void oldBurstEndCannotStopNewContinuousStream() throws Exception {
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        AccStreamSchedule schedule = new AccStreamSchedule(executor);
        FakeStream stream = new FakeStream(schedule);
        try {
            schedule.begin(true, 80, 5_000, () -> true, stream::start, stream::stop);
            assertTrue(stream.awaitDelivery());
            schedule.begin(false, 80, 5_000, () -> true, stream::start, stream::stop);
            Thread.sleep(140);
            assertEquals("cancelled duty timer must not dispose continuous stream",
                    "start", stream.lastEvent());
            assertTrue(stream.delivers());
        } finally { schedule.cancel(); executor.shutdownNow(); }
    }

    /** #36: a second begin while subscribed (a re-subscribe followed by a late feature-ready). */
    @Test public void beginningAgainWhileContinuousKeepsDelivering() {
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        AccStreamSchedule schedule = new AccStreamSchedule(executor);
        FakeStream stream = new FakeStream(schedule);
        try {
            schedule.begin(false, 80, 5_000, () -> true, stream::start, stream::stop);
            assertTrue(stream.delivers());
            schedule.begin(false, 80, 5_000, () -> true, stream::start, stream::stop);
            assertTrue("second begin must not orphan the live subscription", stream.delivers());
        } finally { schedule.cancel(); executor.shutdownNow(); }
    }

    /** #36, power-save: a second begin during a burst. */
    @Test public void beginningAgainDuringABurstKeepsDelivering() throws Exception {
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        AccStreamSchedule schedule = new AccStreamSchedule(executor);
        FakeStream stream = new FakeStream(schedule);
        try {
            schedule.begin(true, 5_000, 30_000, () -> true, stream::start, stream::stop);
            assertTrue(stream.awaitDelivery());
            schedule.begin(true, 5_000, 30_000, () -> true, stream::start, stream::stop);
            assertTrue("second begin must not orphan the live burst", stream.awaitDelivery());
        } finally { schedule.cancel(); executor.shutdownNow(); }
    }
}
