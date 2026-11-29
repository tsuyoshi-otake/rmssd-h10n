package dev.otake.rmssdh10n;

import java.util.List;

/**
 * The user-confirmed release of an H10 recording that cannot be recovered because its
 * recovery metadata is missing, and that therefore blocks the single slot (#35). Removing it
 * destroys the only device copy, so the order is fixed: identify the confirmed recording,
 * stop it if it is running, fetch it, keep its raw RR durably, and only then remove it. Any
 * doubt or failure ends the release with the device copy still there. When the H10 does not
 * hand the recording over, the user may instead delete it unread ({@link #discard}): only
 * after a read of it failed on the same link ({@link Offer}), and with the same checks of
 * which recording it is and of the link.
 */
final class HeldRecordingRelease {
    private HeldRecordingRelease() {}

    /** The H10 single recording slot. Calls block and report failure by value. */
    interface Slot<E> {
        /** The link that offered the release is still the live one. */
        boolean linkCurrent();
        RecordingOwnership.Probe activeRecording();
        boolean stop();
        /** null = listing failed. */
        List<E> list();
        String identifier(E entry);
        /** Raw RR in ms; null = fetch failed. */
        double[] fetch(E entry);
        boolean remove(E entry);
    }

    /** Durable keeping of the raw RR. Returning means it is stored; failure throws. */
    interface Vault {
        void preserve(String exId, double[] rrMs);
    }

    enum Outcome {
        RELEASED(null),
        /** Deleted unread, as the user asked; nothing of it is kept. */
        DISCARDED(null),
        /** What the user confirmed is not (or no longer) what the slot holds. */
        NOT_THE_CONFIRMED_RECORDING(null),
        /** Whether a recording is running could not be read. */
        STATUS_FAILED("release_status_failed"),
        STOP_FAILED("release_stop_failed"),
        LIST_FAILED("release_list_failed"),
        FETCH_FAILED("release_fetch_failed"),
        /** The RR is kept, but the H10 did not confirm the removal. */
        REMOVE_FAILED("release_remove_failed"),
        /** Nothing is kept, and the H10 did not confirm the removal. */
        DISCARD_REMOVE_FAILED("discard_remove_failed"),
        /** An error no step reports by value. */
        UNEXPECTED_FAILURE("release_device_failed"),
        STORAGE_FAILED("release_storage_failed"),
        LINK_LOST(null);

        /** Why the release failed, as the connection reason shown while it is offered again;
         *  null when there is nothing to retry. */
        final String failureReason;

        Outcome(String failureReason) { this.failureReason = failureReason; }
    }

    /** A held recording on offer to the user, as seen by one link generation. */
    static final class Offer {
        final int gen;
        final String exId;
        /** A read of it failed on this link, so the user may delete it unread. */
        final boolean unreadable;

        Offer(int gen, String exId) { this(gen, exId, false); }

        private Offer(int gen, String exId, boolean unreadable) {
            this.gen = gen;
            this.exId = exId;
            this.unreadable = unreadable;
        }

        /** The user may delete {@code confirmedId} unread on this offer. */
        boolean offersDiscard(String confirmedId) {
            return unreadable && exId.equals(confirmedId);
        }

        /** The offer put back after {@code failure}. */
        Offer after(Outcome failure) {
            return failure == Outcome.FETCH_FAILED && !unreadable ? new Offer(gen, exId, true) : this;
        }
    }

    /** The id that may be offered for release, or null: one of ours that no profile's metadata
     *  names. A tracked one is still recoverable with its time, so it is never offered. */
    static String releasable(String identifier, String ownedPrefix, boolean tracked) {
        return !tracked && identifier != null && identifier.startsWith(ownedPrefix) ? identifier : null;
    }

    static <E> Outcome run(String confirmedId, String ownedPrefix, Slot<E> slot, Vault vault) {
        Located<E> found = locate(confirmedId, ownedPrefix, slot);
        if (found.abort != null) return found.abort;

        if (!slot.linkCurrent()) return Outcome.LINK_LOST;
        double[] rr = slot.fetch(found.entry);
        if (rr == null) return Outcome.FETCH_FAILED;
        try { vault.preserve(confirmedId, rr); }
        catch (RuntimeException storageFailure) { return Outcome.STORAGE_FAILED; }

        if (!slot.linkCurrent()) return Outcome.LINK_LOST;
        return slot.remove(found.entry) ? Outcome.RELEASED : Outcome.REMOVE_FAILED;
    }

    /** Delete the confirmed recording without reading it. Only for an unreadable {@link Offer}. */
    static <E> Outcome discard(String confirmedId, String ownedPrefix, Slot<E> slot) {
        Located<E> found = locate(confirmedId, ownedPrefix, slot);
        if (found.abort != null) return found.abort;

        if (!slot.linkCurrent()) return Outcome.LINK_LOST;
        return slot.remove(found.entry) ? Outcome.DISCARDED : Outcome.DISCARD_REMOVE_FAILED;
    }

    /** Either the confirmed recording's entry, or why nothing may be done to it. */
    private static final class Located<E> {
        final E entry;
        final Outcome abort;

        Located(E entry, Outcome abort) {
            this.entry = entry;
            this.abort = abort;
        }
    }

    /** Find the confirmed recording, stopping it first if it is the one running. */
    private static <E> Located<E> locate(String confirmedId, String ownedPrefix, Slot<E> slot) {
        if (confirmedId == null || !confirmedId.startsWith(ownedPrefix))
            return new Located<>(null, Outcome.NOT_THE_CONFIRMED_RECORDING);
        if (!slot.linkCurrent()) return new Located<>(null, Outcome.LINK_LOST);

        RecordingOwnership.Probe active = slot.activeRecording();
        if (active.kind == RecordingOwnership.Kind.UNKNOWN)
            return new Located<>(null, Outcome.STATUS_FAILED);
        if (active.kind == RecordingOwnership.Kind.FOREIGN)
            return new Located<>(null, Outcome.NOT_THE_CONFIRMED_RECORDING);
        if (active.kind == RecordingOwnership.Kind.OURS) {
            if (!confirmedId.equals(active.identifier))
                return new Located<>(null, Outcome.NOT_THE_CONFIRMED_RECORDING);
            // A running recording is not listable until it is finalized.
            if (!slot.linkCurrent()) return new Located<>(null, Outcome.LINK_LOST);
            if (!slot.stop()) return new Located<>(null, Outcome.STOP_FAILED);
        }

        if (!slot.linkCurrent()) return new Located<>(null, Outcome.LINK_LOST);
        List<E> entries = slot.list();
        if (entries == null) return new Located<>(null, Outcome.LIST_FAILED);
        for (E entry : entries) {
            if (confirmedId.equals(slot.identifier(entry))) return new Located<>(entry, null);
        }
        return new Located<>(null, Outcome.NOT_THE_CONFIRMED_RECORDING);
    }
}
