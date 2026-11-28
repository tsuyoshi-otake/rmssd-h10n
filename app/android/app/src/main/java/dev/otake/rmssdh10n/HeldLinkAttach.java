package dev.otake.rmssdh10n;

/**
 * Lets the Polar SDK dial an H10 that the phone is already linked to (#37). When the app
 * process is replaced (update, restart), other GATT clients on the phone, such as the system
 * battery service, can keep the link. The H10 does not advertise while linked, and the SDK's
 * {@code connectToDevice} waits for an advertisement unless it already holds a closed,
 * connectable session. This prepares the SDK's session for that address ahead of the ordinary
 * connect: it restores the Polar model from the phone's remembered name (without it the SDK
 * treats the sensor as having no H10 internal recording) and marks it connectable. Call it
 * only while the phone reports the link. {@link HeldLinkDiscovery} then finishes the
 * connection, which the SDK reports without discovering the services.
 */
final class HeldLinkAttach {
    /** The Polar SDK's session for the H10's address. */
    interface Session {
        boolean closed();
        /** The Polar model the SDK knows ("H10"); empty until it has parsed a Polar name. */
        String model();
        /** Takes the model and device ID from a Polar name, as from an advertisement. */
        void adoptName(String name);
        /** Whether the SDK dials it now instead of waiting for an advertisement. */
        boolean connectable();
        /** Records the heart-rate service that a connectable H10 advertisement lists. */
        void markConnectable();
    }

    /** The SDK's session table, for the H10's address. */
    interface Sessions {
        /** The session, or null; creates nothing. */
        Session existing();
        /** The session, created if the SDK has none. */
        Session obtain();
    }

    enum Outcome {
        /** The SDK will dial the H10 now. */
        READY,
        /** A connect or disconnect of that session is in progress; left alone. */
        BUSY,
        /** No Polar name to take the model from; left to the SDK's advertisement wait. */
        NO_NAME
    }

    private HeldLinkAttach() {}

    static Outcome prepare(Sessions sessions, String phoneName) {
        Session s = sessions.existing();
        if (s == null) {
            // A new session is connectable before it has a model: create one only if it will
            // get one, so the sensor is never dialled with H10 recording switched off.
            if (!isPolarName(phoneName)) return Outcome.NO_NAME;
            s = sessions.obtain();
        }
        if (!s.closed()) return Outcome.BUSY;
        if (s.model().isEmpty()) {
            if (!isPolarName(phoneName)) return Outcome.NO_NAME;
            s.adoptName(phoneName);
            if (s.model().isEmpty()) return Outcome.NO_NAME;
        }
        if (!s.connectable()) s.markConnectable();
        return Outcome.READY;
    }

    /** "Polar <model> <device ID>", a form the SDK takes a model from. */
    static boolean isPolarName(String name) {
        if (name == null) return false;
        String n = name.trim();
        return n.startsWith("Polar ") && n.split(" ").length > 2;
    }
}
