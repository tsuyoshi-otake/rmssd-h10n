package dev.otake.rmssdh10n;

/** Pure four-way classification used before any H10 recording mutation. */
final class RecordingOwnership {
    enum Kind { INACTIVE, OURS, FOREIGN, UNKNOWN }
    private RecordingOwnership() {}

    /** One answer about what the H10 is recording right now, with the name it gave. */
    static final class Probe {
        final Kind kind;
        final String identifier;
        Probe(Kind kind, String identifier) { this.kind = kind; this.identifier = identifier; }
    }

    static Kind classify(Boolean active, String identifier, String ownedPrefix) {
        if (active == null) return Kind.UNKNOWN;
        if (!active) return Kind.INACTIVE;
        if (identifier == null || identifier.trim().isEmpty()) return Kind.UNKNOWN;
        return identifier.startsWith(ownedPrefix) ? Kind.OURS : Kind.FOREIGN;
    }
}
