package dev.otake.rmssdh10n;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.Test;

import dev.otake.rmssdh10n.HeldRecordingRelease.Outcome;
import dev.otake.rmssdh10n.RecordingOwnership.Kind;

/** #35: the device copy is removed only after the confirmed recording's RR is kept. */
public class HeldRecordingReleaseTest {
    private static final String MINE = "rmssd-100";
    private static final String PREFIX = "rmssd-";

    /** An H10 slot plus vault that records every call; entries are their identifiers. */
    private static final class Fake implements HeldRecordingRelease.Slot<String>, HeldRecordingRelease.Vault {
        final List<String> calls = new ArrayList<>();
        RecordingOwnership.Probe active = new RecordingOwnership.Probe(Kind.INACTIVE, null);
        List<String> entries = Arrays.asList(MINE);
        double[] rr = { 800, 810, 790 };
        boolean stopOk = true, removeOk = true, preserveThrows;
        String dropLinkAfter;       // the link is lost as soon as this call has run
        private boolean linkUp = true;

        private void called(String name) {
            calls.add(name);
            if (name.equals(dropLinkAfter)) linkUp = false;
        }

        @Override public boolean linkCurrent() { return linkUp; }
        @Override public RecordingOwnership.Probe activeRecording() { called("active"); return active; }
        @Override public boolean stop() { called("stop"); return stopOk; }
        @Override public List<String> list() { called("list"); return entries; }
        @Override public String identifier(String entry) { return entry; }
        @Override public double[] fetch(String entry) { called("fetch"); return rr; }
        @Override public boolean remove(String entry) { called("remove"); return removeOk; }
        @Override public void preserve(String exId, double[] rrMs) {
            called("preserve");
            if (preserveThrows) throw new IllegalStateException("disk full");
            assertEquals(MINE, exId);
            assertEquals(rr.length, rrMs.length);
        }

        Outcome release() { return HeldRecordingRelease.run(MINE, PREFIX, this, this); }
        Outcome discard() { return HeldRecordingRelease.discard(MINE, PREFIX, this); }
    }

    private static List<String> calls(String... names) { return Arrays.asList(names); }

    /** Another profile's metadata can still recover a recording with its time (a user switch
     *  keeps it), so only one that no metadata names may be offered for destruction. */
    @Test public void onlyAnUntrackedRecordingOfOursIsOffered() {
        assertEquals(MINE, HeldRecordingRelease.releasable(MINE, PREFIX, false));
        assertNull(HeldRecordingRelease.releasable(MINE, PREFIX, true));
        assertNull(HeldRecordingRelease.releasable("polar-beat-1", PREFIX, false));
        assertNull(HeldRecordingRelease.releasable(null, PREFIX, false));
    }

    @Test public void stoppedRecordingIsFetchedKeptThenRemoved() {
        Fake h10 = new Fake();
        assertEquals(Outcome.RELEASED, h10.release());
        assertEquals(calls("active", "list", "fetch", "preserve", "remove"), h10.calls);
    }

    @Test public void runningRecordingIsStoppedBeforeListing() {
        Fake h10 = new Fake();
        h10.active = new RecordingOwnership.Probe(Kind.OURS, MINE);
        assertEquals(Outcome.RELEASED, h10.release());
        assertEquals(calls("active", "stop", "list", "fetch", "preserve", "remove"), h10.calls);
    }

    @Test public void anIdWithoutOurPrefixTouchesNothing() {
        for (String id : new String[]{ null, "", "polar-beat-1", "xrmssd-100" }) {
            Fake h10 = new Fake();
            h10.entries = Arrays.asList(id);
            assertEquals(Outcome.NOT_THE_CONFIRMED_RECORDING,
                    HeldRecordingRelease.run(id, PREFIX, h10, h10));
            assertEquals(calls(), h10.calls);
        }
    }

    @Test public void anotherRunningRecordingIsNeverStopped() {
        RecordingOwnership.Probe[] others = {
                new RecordingOwnership.Probe(Kind.OURS, "rmssd-999"),
                new RecordingOwnership.Probe(Kind.FOREIGN, "polar-beat-1") };
        for (RecordingOwnership.Probe other : others) {
            Fake h10 = new Fake();
            h10.active = other;
            assertEquals(Outcome.NOT_THE_CONFIRMED_RECORDING, h10.release());
            assertEquals(calls("active"), h10.calls);
        }
    }

    @Test public void unknownOwnershipChangesNothing() {
        Fake h10 = new Fake();
        h10.active = new RecordingOwnership.Probe(Kind.UNKNOWN, null);
        assertEquals(Outcome.STATUS_FAILED, h10.release());
        assertEquals(calls("active"), h10.calls);
    }

    @Test public void aSlotThatNoLongerHoldsTheConfirmedRecordingIsLeftAlone() {
        Fake h10 = new Fake();
        h10.entries = Arrays.asList("rmssd-999", "polar-beat-1");
        assertEquals(Outcome.NOT_THE_CONFIRMED_RECORDING, h10.release());
        assertEquals(calls("active", "list"), h10.calls);
    }

    @Test public void deviceFailuresBeforeRemovalKeepTheDeviceCopy() {
        Fake stop = new Fake();
        stop.active = new RecordingOwnership.Probe(Kind.OURS, MINE);
        stop.stopOk = false;
        assertEquals(Outcome.STOP_FAILED, stop.release());
        assertEquals(calls("active", "stop"), stop.calls);

        Fake list = new Fake();
        list.entries = null;
        assertEquals(Outcome.LIST_FAILED, list.release());
        assertFalse(list.calls.contains("remove"));

        Fake fetch = new Fake();
        fetch.rr = null;
        assertEquals(Outcome.FETCH_FAILED, fetch.release());
        assertEquals(calls("active", "list", "fetch"), fetch.calls);
    }

    /** The screen names the step that failed, so each failure has its own reason and text. */
    @Test public void everyFailureHasItsOwnReasonAndScreenText() throws Exception {
        String screen = new String(Files.readAllBytes(Paths.get("../../www/index.html")),
                StandardCharsets.UTF_8);
        Set<String> reasons = new HashSet<>();
        for (Outcome outcome : Outcome.values()) {
            boolean failure = outcome != Outcome.RELEASED && outcome != Outcome.DISCARDED
                    && outcome != Outcome.LINK_LOST && outcome != Outcome.NOT_THE_CONFIRMED_RECORDING;
            assertEquals(outcome.name(), failure, outcome.failureReason != null);
            if (!failure) continue;
            assertTrue(outcome.name(), reasons.add(outcome.failureReason));
            assertTrue(outcome.failureReason, screen.contains(" " + outcome.failureReason + ": '"));
        }
    }

    @Test public void anUnstoredPayloadIsNeverRemoved() {
        Fake h10 = new Fake();
        h10.preserveThrows = true;
        assertEquals(Outcome.STORAGE_FAILED, h10.release());
        assertEquals(calls("active", "list", "fetch", "preserve"), h10.calls);
    }

    @Test public void aFailedRemovalIsReportedAfterThePayloadWasKept() {
        Fake h10 = new Fake();
        h10.removeOk = false;
        assertEquals(Outcome.REMOVE_FAILED, h10.release());
        assertEquals(calls("active", "list", "fetch", "preserve", "remove"), h10.calls);
    }

    @Test public void losingTheLinkAtAnyStepNeverRemoves() {
        for (String step : new String[]{ "active", "stop", "list", "fetch", "preserve" }) {
            Fake h10 = new Fake();
            h10.active = new RecordingOwnership.Probe(Kind.OURS, MINE);
            h10.dropLinkAfter = step;
            assertEquals("after " + step, Outcome.LINK_LOST, h10.release());
            assertFalse("after " + step, h10.calls.contains("remove"));
            assertEquals("nothing runs on a lost link after " + step, step.equals("fetch")
                    ? "preserve" : step, h10.calls.get(h10.calls.size() - 1));
        }
    }

    /** Same policy as recovery: an empty payload is stored as such before the slot is freed. */
    @Test public void anEmptyRecordingIsStoredBeforeRemoval() {
        Fake h10 = new Fake();
        h10.rr = new double[0];
        assertEquals(Outcome.RELEASED, h10.release());
        assertEquals(calls("active", "list", "fetch", "preserve", "remove"), h10.calls);
    }

    /** The user may delete unread only what a read failed on; a later link offers it afresh. */
    @Test public void onlyAFailedReadMakesAnOfferDiscardable() {
        HeldRecordingRelease.Offer offer = new HeldRecordingRelease.Offer(7, MINE);
        assertFalse(offer.unreadable);
        for (Outcome failure : Outcome.values()) {
            if (failure.failureReason == null || failure == Outcome.FETCH_FAILED) continue;
            assertFalse(failure.name(), offer.after(failure).unreadable);
        }
        assertFalse(offer.offersDiscard(MINE));
        HeldRecordingRelease.Offer unread = offer.after(Outcome.FETCH_FAILED);
        assertTrue(unread.unreadable);
        assertTrue(unread.offersDiscard(MINE));
        assertFalse(unread.offersDiscard("rmssd-999"));
        assertFalse(unread.offersDiscard(null));
        assertEquals(7, unread.gen);
        assertEquals(MINE, unread.exId);
        for (Outcome failure : Outcome.values()) {
            if (failure.failureReason != null) {
                assertTrue(failure.name(), unread.after(failure).unreadable);
            }
        }
    }

    @Test public void discardRemovesTheConfirmedRecordingWithoutReadingOrKeepingIt() {
        Fake h10 = new Fake();
        assertEquals(Outcome.DISCARDED, h10.discard());
        assertEquals(calls("active", "list", "remove"), h10.calls);
    }

    @Test public void discardStopsARunningConfirmedRecordingFirst() {
        Fake h10 = new Fake();
        h10.active = new RecordingOwnership.Probe(Kind.OURS, MINE);
        assertEquals(Outcome.DISCARDED, h10.discard());
        assertEquals(calls("active", "stop", "list", "remove"), h10.calls);
    }

    @Test public void discardTouchesNothingButTheConfirmedRecording() {
        Fake notOurs = new Fake();
        notOurs.entries = Arrays.asList("polar-beat-1");
        assertEquals(Outcome.NOT_THE_CONFIRMED_RECORDING,
                HeldRecordingRelease.discard("polar-beat-1", PREFIX, notOurs));
        assertEquals(calls(), notOurs.calls);

        RecordingOwnership.Probe[] others = {
                new RecordingOwnership.Probe(Kind.OURS, "rmssd-999"),
                new RecordingOwnership.Probe(Kind.FOREIGN, "polar-beat-1"),
                new RecordingOwnership.Probe(Kind.UNKNOWN, null) };
        for (RecordingOwnership.Probe other : others) {
            Fake h10 = new Fake();
            h10.active = other;
            assertEquals(other.kind == Kind.UNKNOWN ? Outcome.STATUS_FAILED
                    : Outcome.NOT_THE_CONFIRMED_RECORDING, h10.discard());
            assertEquals(calls("active"), h10.calls);
        }

        Fake gone = new Fake();
        gone.entries = Arrays.asList("rmssd-999", "polar-beat-1");
        assertEquals(Outcome.NOT_THE_CONFIRMED_RECORDING, gone.discard());
        assertEquals(calls("active", "list"), gone.calls);
    }

    @Test public void discardReportsTheStepThatFailed() {
        Fake stop = new Fake();
        stop.active = new RecordingOwnership.Probe(Kind.OURS, MINE);
        stop.stopOk = false;
        assertEquals(Outcome.STOP_FAILED, stop.discard());
        assertEquals(calls("active", "stop"), stop.calls);

        Fake list = new Fake();
        list.entries = null;
        assertEquals(Outcome.LIST_FAILED, list.discard());
        assertEquals(calls("active", "list"), list.calls);

        Fake remove = new Fake();
        remove.removeOk = false;
        assertEquals(Outcome.DISCARD_REMOVE_FAILED, remove.discard());
        assertEquals(calls("active", "list", "remove"), remove.calls);
    }

    @Test public void losingTheLinkAtAnyStepNeverDiscards() {
        for (String step : new String[]{ "active", "stop", "list" }) {
            Fake h10 = new Fake();
            h10.active = new RecordingOwnership.Probe(Kind.OURS, MINE);
            h10.dropLinkAfter = step;
            assertEquals("after " + step, Outcome.LINK_LOST, h10.discard());
            assertEquals("nothing runs on a lost link after " + step, step,
                    h10.calls.get(h10.calls.size() - 1));
        }
        Fake gone = new Fake();
        gone.linkUp = false;
        assertEquals(Outcome.LINK_LOST, gone.discard());
        assertEquals(calls(), gone.calls);
    }
}
