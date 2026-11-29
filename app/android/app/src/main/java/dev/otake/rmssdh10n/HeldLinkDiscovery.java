package dev.otake.rmssdh10n;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Finishes a connection that the Polar BLE SDK reported without discovering the services (#37).
 * With a link the phone already holds, Android reports the negotiated MTU as soon as the app's
 * GATT client attaches, and SDK 6.16.1 takes that for the end of its connect sequence: it never
 * discovers the services, so no RR, battery level or H10 recording ever follows. This runs the
 * discovery the SDK skipped and then starts the GATT operations the discovery queues (the SDK's
 * own start has already run on an empty queue). A discovery this late can lose one of the
 * notification enables it queues: an operation sent while the SDK rebuilds its queue completes
 * later and takes the unsent new head with it (#40). So once the queue has drained, the enables
 * that never completed are queued again, once. A connection that has its services, as an
 * ordinary one does, is left alone. {@link HeldLinkAttach} is what gets such a link connected.
 */
final class HeldLinkDiscovery {
    /** The SDK's session for the connected H10. */
    interface Services {
        boolean discovered();
        /** The SDK's own discovery: if it fails or exceeds 10 s, the SDK drops the link. */
        void discover();
        /** Starts the queued GATT operations; harmless while one is in flight. */
        void startQueuedOperations();
        /** GATT operations in the SDK's queue, the one in flight included. */
        int queuedOperations();
        /** Queues the notification enables the SDK should have made but never completed;
         *  returns how many. */
        int enableMissingNotifications();
    }

    /** Runs a task later on the lane that owns SDK calls. */
    interface Later { void after(long delayMs, Runnable task); }

    /** Time for a discovery that the SDK did start to finish first. Also well inside the 10 s
     *  for which the SDK and its HR stream wait for services. */
    static final long CHECK_AFTER_MS = 1_000;
    static final long POLL_MS = 500;
    /** Polling outlasts the SDK's 10 s discovery timeout. */
    static final int MAX_POLLS = 24;
    /** Bounds the wait for the queue to drain (30 s). */
    static final int MAX_DRAIN_POLLS = 60;

    private final Services services;
    private final BooleanSupplier current;
    private final Later later;
    private final Consumer<String> log;

    private HeldLinkDiscovery(Services services, BooleanSupplier current, Later later,
                              Consumer<String> log) {
        this.services = services;
        this.current = current;
        this.later = later;
        this.log = log;
    }

    /** Call once per connection. {@code current} turns false when that connection is gone, which
     *  ends the check. */
    static void check(Services services, BooleanSupplier current, Later later,
                      Consumer<String> log) {
        HeldLinkDiscovery run = new HeldLinkDiscovery(services, current, later, log);
        run.step(CHECK_AFTER_MS, run::discoverIfMissing);
    }

    private void discoverIfMissing() {
        if (services.discovered()) return;
        log.accept("connected without service discovery: discovering the services");
        services.discover();
        step(POLL_MS, () -> awaitServices(1));
    }

    private void awaitServices(int poll) {
        if (services.discovered()) {
            // The SDK fills its operation queue just after it marks the services discovered.
            step(POLL_MS, this::startOperations);
        } else if (poll < MAX_POLLS) {
            step(POLL_MS, () -> awaitServices(poll + 1));
        } else {
            log.accept("service discovery did not finish");
        }
    }

    private void startOperations() {
        services.startQueuedOperations();
        log.accept("services discovered: started the queued GATT operations");
        step(POLL_MS, () -> awaitDrain(1, false));
    }

    /** The queue must be empty on two polls in a row: the SDK takes a finished write off the
     *  queue just before it records the notification's state. */
    private void awaitDrain(int poll, boolean wasEmpty) {
        boolean empty = services.queuedOperations() == 0;
        if (empty && wasEmpty) {
            log.accept("re-enabled notifications the late discovery missed: "
                    + services.enableMissingNotifications());
        } else if (poll < MAX_DRAIN_POLLS) {
            step(POLL_MS, () -> awaitDrain(poll + 1, empty));
        } else {
            log.accept("the GATT queue did not drain: missed notifications not checked");
        }
    }

    private void step(long delayMs, Runnable action) {
        later.after(delayMs, () -> {
            if (!current.getAsBoolean()) return;
            try {
                action.run();
            } catch (RuntimeException | LinkageError e) {
                // A scheduled task would swallow it silently.
                log.accept("service discovery check failed: " + e.getClass().getSimpleName());
            }
        });
    }
}
