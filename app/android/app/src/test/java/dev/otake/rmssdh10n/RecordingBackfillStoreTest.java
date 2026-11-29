package dev.otake.rmssdh10n;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import dev.otake.rmssdh10n.hrv.Backfill;

/** Locks the recording lifecycle + gap-replay contract behind a fake DB (no SQLite):
 *  state delegation, dedup/future-skip in buildRows, persist-failure → false (so PolarBle
 *  never removes the un-captured slot), and the implausible-anchor no-op. */
public class RecordingBackfillStoreTest {

    static class FakeDb implements RecordingBackfillStore.Db {
        String startedExId, startedMac, startedOwner; int startedUser, startedSchema; long startedReq;
        long activeAck;
        int fetchTrunc;
        final List<String> states = new ArrayList<>();
        String removedExId;
        Set<Long> existing = new HashSet<>();
        boolean committed; int committedRestored; long committedBlv = -1;
        boolean commitThrows, quarantineThrows, alreadyCommitted, quarantined;
        String quarantineReason;
        final List<String> quarantineIds = new ArrayList<>();
        long quarantineAnchor = -1; int quarantineCount = -1;
        final Set<String> openIds = new HashSet<>();

        @Override public HrvDb.Rec recordingGetOpen(int user, String mac) { return null; }
        @Override public void recordingStarting(String exId, String mac, int user, String owner, int schemaVersion, long startRequestMs) {
            startedExId = exId; startedMac = mac; startedUser = user; startedOwner = owner; startedSchema = schemaVersion; startedReq = startRequestMs;
        }
        @Override public void recordingActive(String exId, long startAckMs, boolean uncertainAnchor) {
            activeAck = startAckMs;
            states.add(uncertainAnchor ? "active_uncertain" : "active");
        }
        @Override public void recordingSetState(String exId, String state) { states.add(state); }
        @Override public void recordingSetFetched(String exId, long rrCount, long durationMs, int truncated) { fetchTrunc = truncated; }
        @Override public void recordingMarkRemoved(String exId) { removedExId = exId; }
        @Override public Set<Long> pointTimesIn(int user, long fromMs, long toMs) { return existing; }
        @Override public long backfillCommit(int user, List<Object[]> points, long fromMs, long toMs,
                                             long anchorStartMs, String exId, int truncated, int baselineVersion) {
            if (commitThrows) throw new RuntimeException("commit boom");
            committed = true; committedRestored = points.size(); committedBlv = baselineVersion;
            return points.size(); // fake "actually inserted" = all attempted (no real dedup here)
        }
        @Override public boolean backfillIsCommitted(int user, String exId, long anchorStartMs) { return alreadyCommitted; }
        @Override public void recordingQuarantine(String exId, long anchorStartMs, double[] rrMs, String reason) {
            if (quarantineThrows) throw new RuntimeException("quarantine boom");
            quarantined = true; quarantineReason = reason;
            quarantineIds.add(exId); quarantineAnchor = anchorStartMs; quarantineCount = rrMs.length;
        }
        @Override public boolean recordingIsDiscarded(String exId) { return false; }
        @Override public boolean recordingIsOpen(String exId) { return openIds.contains(exId); }
    }

    static class FakeHost implements RecordingBackfillStore.Host {
        String mac = "AA:BB"; int user = 2;
        RecordingBackfillStore.BaselineRef base = new RecordingBackfillStore.BaselineRef(40, 60, 7);
        Integer setRestored; Integer backfilledRestored; boolean backfilledCalled;
        @Override public String deviceMac() { return mac; }
        @Override public int user() { return user; }
        @Override public RecordingBackfillStore.BaselineRef baseline() { return base; }
        @Override public void setRestored(int count) { setRestored = count; }
        @Override public void onBackfilled(int restored, long fromMs, long toMs, boolean truncated) {
            backfilledCalled = true; backfilledRestored = restored;
        }
    }

    private static double[] beats(int n, double rrMs) { double[] a = new double[n]; Arrays.fill(a, rrMs); return a; }

    @Test public void buildRowsSkipsExistingAndFutureSeconds() throws Exception {
        long now = 1_700_000_000_000L;
        long t0 = now - 2000, t1 = now - 1000, future = now + 120_000L;
        List<Backfill.Pt> pts = Arrays.asList(
            new Backfill.Pt(t0, 40.0, 60, 14.0, "calm"),
            new Backfill.Pt(t1, 41.0, 61, 14.0, "calm"),
            new Backfill.Pt(future, 42.0, 62, 14.0, "calm"));
        Set<Long> existing = new HashSet<>(Arrays.asList(t1));
        List<Object[]> rows = RecordingBackfillStore.buildRows(pts, existing, now);
        assertEquals(1, rows.size());                       // t1 deduped, future skipped
        assertEquals(t0, (long) (Long) rows.get(0)[0]);
        assertTrue(((String) rows.get(0)[1]).contains("\"sleepPos\":null")); // backfill carries null posture
    }

    @Test public void lifecycleDelegatesInOrderAndPersists() {
        FakeDb db = new FakeDb(); FakeHost host = new FakeHost();
        RecordingBackfillStore store = new RecordingBackfillStore(db, host);
        store.recStarting("rmssd-1", 111L);
        assertEquals("rmssd-1", db.startedExId);
        assertEquals("AA:BB", db.startedMac);
        assertEquals(2, db.startedUser);
        assertEquals(RecordingBackfillStore.OWNER, db.startedOwner);
        assertEquals(RecordingBackfillStore.SCHEMA, db.startedSchema);
        store.recActive("rmssd-1", 222L, false);
        assertEquals(222L, db.activeAck);
        store.recFetching("rmssd-1", 100, 90_000, true);
        assertEquals(1, db.fetchTrunc);

        long now = System.currentTimeMillis();
        PolarBle.RecordingStore.PersistResult result = store.recPersistGap(beats(40, 800), now - 32_000L, "rmssd-1", false);
        assertSame(PolarBle.RecordingStore.PersistResult.COMMITTED, result);
        assertTrue(db.committed);
        assertEquals(7, db.committedBlv);                 // baseline version threaded through to the ledger
        assertTrue(db.states.contains("persisted"));      // success marks the recording persisted
        assertTrue(host.backfilledCalled);
        store.recRemoved("rmssd-1");
        assertEquals("rmssd-1", db.removedExId);
    }

    @Test public void commitFailureQuarantinesRawPayloadBeforeReportingDurable() {
        FakeDb db = new FakeDb(); db.commitThrows = true;
        RecordingBackfillStore store = new RecordingBackfillStore(db, new FakeHost());
        long now = System.currentTimeMillis();
        PolarBle.RecordingStore.PersistResult result = store.recPersistGap(beats(40, 800), now - 32_000L, "rmssd-1", false);
        assertSame(PolarBle.RecordingStore.PersistResult.QUARANTINED, result);
        assertTrue(db.quarantined);
        assertTrue(db.states.contains("persisted"));
    }

    @Test public void commitAndQuarantineFailureIsNotDurable() {
        FakeDb db = new FakeDb(); db.commitThrows = true; db.quarantineThrows = true;
        RecordingBackfillStore store = new RecordingBackfillStore(db, new FakeHost());
        long now = System.currentTimeMillis();
        PolarBle.RecordingStore.PersistResult result = store.recPersistGap(beats(40, 800), now - 32_000L, "rmssd-1", false);
        assertSame(PolarBle.RecordingStore.PersistResult.FAILED, result);
        assertFalse(db.states.contains("persisted"));
    }

    @Test public void implausibleAnchorIsQuarantinedBeforeRemoval() {
        FakeDb db = new FakeDb(); FakeHost host = new FakeHost();
        RecordingBackfillStore store = new RecordingBackfillStore(db, host);
        long now = System.currentTimeMillis();
        PolarBle.RecordingStore.PersistResult result = store.recPersistGap(beats(40, 800), now + 5_000_000_000L, "rmssd-1", false);
        assertSame(PolarBle.RecordingStore.PersistResult.QUARANTINED, result);
        assertFalse(db.committed);
        assertTrue(db.quarantined);
        assertEquals("invalid_anchor", db.quarantineReason);
        assertEquals(Integer.valueOf(0), host.setRestored);
    }

    @Test public void uncertainStartAnchorQuarantinesRawRrWithoutCreatingTimedPoints() {
        FakeDb db = new FakeDb(); FakeHost host = new FakeHost();
        RecordingBackfillStore store = new RecordingBackfillStore(db, host);
        PolarBle.RecordingStore.PersistResult result = store.recPersistUncertainGap(
                beats(40, 800), System.currentTimeMillis() - 32_000L, "rmssd-timeout");
        assertSame(PolarBle.RecordingStore.PersistResult.QUARANTINED, result);
        assertTrue(db.quarantined);
        assertEquals("uncertain_start_anchor", db.quarantineReason);
        assertFalse(db.committed);
        assertTrue(db.states.contains("persisted"));
        assertEquals(Integer.valueOf(0), host.setRestored);
    }

    /** #35: the quarantine insert replaces on its key, so each released payload gets its own. */
    @Test public void releasedPayloadIsKeptUntimedAndNeverReplacesAnEarlierOne() {
        FakeDb db = new FakeDb();
        RecordingBackfillStore store = new RecordingBackfillStore(db, new FakeHost());
        store.recPreserveReleased("rmssd-1", beats(40, 800));
        store.recPreserveReleased("rmssd-1", beats(12, 800));
        assertEquals(2, db.quarantineIds.size());
        for (String key : db.quarantineIds) assertTrue(key, key.startsWith("rmssd-1@released-"));
        assertFalse(db.quarantineIds.get(0).equals(db.quarantineIds.get(1)));
        assertEquals("user_released_unanchored", db.quarantineReason);
        assertEquals(0L, db.quarantineAnchor);
        assertEquals(12, db.quarantineCount);
        assertFalse(db.committed);                          // no timed points from an unknown start
        assertTrue(db.states.isEmpty());                    // no lifecycle row belongs to it
    }

    @Test(expected = RuntimeException.class)
    public void releasedPayloadStorageFailureIsNotSwallowed() {
        FakeDb db = new FakeDb(); db.quarantineThrows = true;
        new RecordingBackfillStore(db, new FakeHost()).recPreserveReleased("rmssd-1", beats(40, 800));
    }

    @Test public void trackedMeansSomeProfileStillHasOpenMetadata() {
        FakeDb db = new FakeDb(); db.openIds.add("rmssd-1");
        RecordingBackfillStore store = new RecordingBackfillStore(db, new FakeHost());
        assertTrue(store.isTracked("rmssd-1"));
        assertFalse(store.isTracked("rmssd-2"));
    }

    @Test public void priorCommitIsDurableWithoutWritingDuplicateLedger() {
        FakeDb db = new FakeDb(); db.alreadyCommitted = true;
        RecordingBackfillStore store = new RecordingBackfillStore(db, new FakeHost());
        PolarBle.RecordingStore.PersistResult result = store.recPersistGap(
                beats(40, 800), System.currentTimeMillis() - 32_000L, "rmssd-1", false);
        assertSame(PolarBle.RecordingStore.PersistResult.ALREADY_COMMITTED, result);
        assertFalse(db.committed);
        assertTrue(db.states.contains("persisted"));
    }
}
