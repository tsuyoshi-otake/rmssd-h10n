package dev.otake.rmssdh10n;

import java.util.List;

/**
 * The user-confirmed release of an H10 recording that cannot be recovered because its
 * recovery metadata is missing, and that therefore blocks the single slot (#35). Removing it
 * destroys the only device copy, so the order is fixed: identify the confirmed recording,
 * stop it if it is running, fetch it, keep its raw RR durably, and only then remove it. Any
 * doubt or failure ends the release with the device copy still there.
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
        /** What the user confirmed is not (or no longer) what the slot holds. */
        NOT_THE_CONFIRMED_RECORDING(null),
        /** Whether a recording is running could not be read. */
        STATUS_FAILED("release_status_failed"),
        STOP_FAILED("release_stop_failed"),
        LIST_FAILED("release_list_failed"),
        FETCH_FAILED("release_fetch_failed"),
        /** The RR is kept, but the H10 did not confirm the removal. */
        REMOVE_FAILED("release_remove_failed"),
        /** An error no step reports by value. */
        UNEXPECTED_FAILURE("release_device_failed"),
        STORAGE_FAILED("release_storage_failed"),
        LINK_LOST(null);

        /** Why the release failed, as the connection reason shown while it is offered again;
         *  null when there is nothing to retry. */
        final String failureReason;

        Outcome(String failureReason) { this.failureReason = failureReason; }
    }

    /** The id that may be offered for release, or null: one of ours that no profile's metadata
     *  names. A tracked one is still recoverable with its time, so it is never offered. */
    static String releasable(String identifier, String ownedPrefix, boolean tracked) {
        return !tracked && identifier != null && identifier.startsWith(ownedPrefix) ? identifier : null;
    }

    static <E> Outcome run(String confirmedId, String ownedPrefix, Slot<E> slot, Vault vault) {
        if (confirmedId == null || !confirmedId.startsWith(ownedPrefix))
            return Outcome.NOT_THE_CONFIRMED_RECORDING;
        if (!slot.linkCurrent()) return Outcome.LINK_LOST;

        RecordingOwnership.Probe active = slot.activeRecording();
        if (active.kind == RecordingOwnership.Kind.UNKNOWN) return Outcome.STATUS_FAILED;
        if (active.kind == RecordingOwnership.Kind.FOREIGN) return Outcome.NOT_THE_CONFIRMED_RECORDING;
        if (active.kind == RecordingOwnership.Kind.OURS) {
            if (!confirmedId.equals(active.identifier)) return Outcome.NOT_THE_CONFIRMED_RECORDING;
            // A running recording is not listable until it is finalized.
            if (!slot.linkCurrent()) return Outcome.LINK_LOST;
            if (!slot.stop()) return Outcome.STOP_FAILED;
        }

        if (!slot.linkCurrent()) return Outcome.LINK_LOST;
        List<E> entries = slot.list();
        if (entries == null) return Outcome.LIST_FAILED;
        E target = null;
        for (E entry : entries) {
            if (confirmedId.equals(slot.identifier(entry))) { target = entry; break; }
        }
        if (target == null) return Outcome.NOT_THE_CONFIRMED_RECORDING;

        if (!slot.linkCurrent()) return Outcome.LINK_LOST;
        double[] rr = slot.fetch(target);
        if (rr == null) return Outcome.FETCH_FAILED;
        try { vault.preserve(confirmedId, rr); }
        catch (RuntimeException storageFailure) { return Outcome.STORAGE_FAILED; }

        if (!slot.linkCurrent()) return Outcome.LINK_LOST;
        return slot.remove(target) ? Outcome.RELEASED : Outcome.REMOVE_FAILED;
    }
}
