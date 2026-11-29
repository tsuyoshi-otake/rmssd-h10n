package dev.otake.rmssdh10n;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import com.polar.sdk.api.PolarBleApi;
import com.polar.sdk.api.PolarBleApiCallback;
import com.polar.sdk.api.PolarBleApiDefaultImpl;
import com.polar.sdk.api.PolarH10OfflineExerciseApi;
import com.polar.sdk.api.model.PolarAccelerometerData;
import com.polar.sdk.api.model.PolarDeviceInfo;
import com.polar.sdk.api.model.PolarExerciseData;
import com.polar.sdk.api.model.PolarExerciseEntry;
import com.polar.sdk.api.model.PolarHrData;
import com.polar.sdk.api.model.PolarSensorSetting;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.reactivex.rxjava3.disposables.Disposable;

/**
 * Polar BLE SDK driver. Exposes the {@link Sink} contract that decouples
 * {@link HrvEngine} from the BLE layer. It adds what
 * raw GATT could not: the H10's onboard <b>RR exercise recording</b>, used to
 * backfill the measurement gap created while the phone is away / out of range.
 *
 * Live: HR+RR via {@code startHrStreaming} (PolarHrData.rrsMs, ms), ACC 25 Hz via
 * {@code startAccStreaming} (samples are milli-g, matching {@link
 * dev.otake.rmssdh10n.hrv.Posture}'s gravity≈1000 expectation — no scaling).
 *
 * Rolling recording (single H10 memory slot), driven by DB-persisted state via
 * {@link RecordingStore} so it survives an app/OS restart (not just same-process
 * reconnects):
 *  - on connect, if the DB has an open recording (start-anchor + exId), RECOVER it:
 *    match the on-device exercise by identifier → stop → fetch → replay+persist →
 *    remove only after durable persistence → startRecording fresh. On a fetch
 *    failure we do NOT start fresh (that would overwrite the single slot before the
 *    gap is recovered) — we retry. PFTP ops are deferred + retried (the H10 returns
 *    OPERATION_NOT_PERMITTED right after connect while streams settle);
 *  - no open recording: an EMPTY slot or our own un-anchored leftovers → start fresh;
 *    a FOREIGN recording (e.g. Polar Beat) is never auto-deleted — surfaced instead;
 *  - clean (user) stop marks the recording discarded_by_user so it is NOT recovered;
 *    an OS kill leaves it active so the next launch recovers the gap.
 *
 * The SDK handles ordinary automatic reconnect. {@link BleConnectionRetry} bounds
 * silent connect/search waits and reissues them with backoff. During a backoff the link
 * stands by: {@link PresenceWatch} looks for the H10 so its return starts the next attempt at
 * once (#31), and the engine lets the CPU sleep, with {@link WakeupTimer} ending the backoff
 * on time through a suspend (#32). A link the phone still holds from before (the H10 then
 * does not advertise) is attached with {@link HeldLinkAttach} before connecting (#37).
 * Backfill covers delayed reconnects when an H10 recording was successfully started before
 * the gap.
 */
public final class PolarBle {
    private static final String TAG = "PolarBle";
    private static final int OP_TIMEOUT_S = 10;
    // A record read ends by itself when the SDK sees no PS-FTP packet for 90 s; this only bounds
    // one that never stops trickling. On the device, a 60 s cap ended a 12 KB read that had not
    // finished (#35).
    private static final int FETCH_TIMEOUT_S = 15 * 60;
    private static final int LIST_TIMEOUT_S = 20;
    private static final int RECORDING_DEFER_S = 8;      // let live HR/ACC settle before PFTP
    private static final int RETRY_DELAY_S = 5;          // spacing for transient PFTP 106 retries
    private static final int MAX_RECORDING_ATTEMPTS = 6; // bound the recover/start retry loop
    private static final int MAX_RECOVERY_RECONNECTS = 2;// bounded forced reconnects when PFTP stays wedged on a link
    private static final long RR_CAP = 95000L;           // ~H10 RR memory limit (truncation heuristic)
    private static final long FULL_DURATION_MS = 18L * 3600 * 1000; // ~18 h
    private static final long TRUNCATE_TAIL_MS = 5L * 60 * 1000;    // unrecorded tail ⇒ memory-full auto-stop

    // ACC duty-cycle (power saving): 25 Hz is the H10's MINIMUM accelerometer rate, so we
    // lower its effective frequency by streaming in short bursts. ~17% duty ⇒ ACC on-time
    // (and its BLE traffic) cut ~83%; posture refreshes each burst, steps omitted. The mode
    // is a runtime toggle (accDutyCycle, set by the dashboard's 省電力 switch); default ON.
    private static final long ACC_DUTY_ON_MS = 5000;       // stream ACC this long...
    private static final long ACC_DUTY_PERIOD_MS = 30000;  // ...once per this period
    private static final String EX_PREFIX = "rmssd-";    // identifier prefix of recordings we own

    /** BLE-layer contract consumed by {@link HrvEngine} (decouples driver from engine). */
    public interface Sink {
        void onHr(int hr);
        void onRr(double rrMs);
        void onAcc(int x, int y, int z);
        void onConnected(boolean connected);
        void onBattery(int level);
        void log(String msg);
        /** Structured, bounded connection/recovery telemetry. Device identifiers and RR
         *  payloads must never be placed in these fields. */
        default void onStage(String stage, String reason, int attempt, long nextRetryAt) {}
        /** The link stands by in a backoff with nothing pending ({@code true}), so the CPU may
         *  sleep, or has resumed and needs it again ({@code false}). Called on the control
         *  lane; never after stop. */
        default void onStandby(boolean standby) {}
    }

    /** Persistence + recovery hooks, implemented by {@link HrvEngine} over {@link HrvDb}.
     *  Keeps the single-slot H10 recording recoverable across an app/OS restart: the
     *  start-anchor and lifecycle state live in the DB, so on reconnect — even in a
     *  brand-new process — the lingering recording is RECOVERED, not discarded. All
     *  calls run on the worker thread. */
    public interface RecordingStore {
        /** Most recent recoverable recording (not removed / not user-discarded), or null. */
        OpenRec getOpenRecording();
        /** Persist 'starting' BEFORE startRecording is issued (start-anchor = startRequestMs). */
        void recStarting(String exId, long startRequestMs);
        /** Recording acknowledged by the H10. A timeout-reconciled start keeps an
         *  explicit uncertain-anchor state so fetched RR is quarantined, not mis-timed. */
        void recActive(String exId, long startAckMs, boolean uncertainAnchor);
        /** Fetched from the device → stamp counts + truncation, state 'fetching'. */
        void recFetching(String exId, long rrCount, long durationMs, boolean truncated);
        /** Replay + durably persist the gap RR (+ ledger), or quarantine the raw RR when it
         *  cannot be placed safely. The device exercise is removed only after a durable result. */
        PersistResult recPersistGap(double[] rrMs, long anchorStartMs, String exId, boolean truncated);
        /** Durably quarantine fetched RR whose exact wall-clock anchor cannot be proven. */
        PersistResult recPersistUncertainGap(double[] rrMs, long anchorStartMs, String exId);
        /** Device exercise removed → 'removed' (terminal). */
        void recRemoved(String exId);
        /** True only for an exact recording explicitly discarded by the user. */
        boolean canRemoveDiscarded(String exId);
        /** True while any profile's metadata can still recover this recording. */
        boolean isTracked(String exId);
        /** Durably keep the raw RR of a recording the user releases; throws if not stored. */
        void recPreserveReleased(String exId, double[] rrMs);

        enum PersistResult {
            COMMITTED, ALREADY_COMMITTED, QUARANTINED, FAILED;
            public boolean isDurable() { return this != FAILED; }
        }

        /** Minimal view of a recoverable recording. */
        final class OpenRec {
            public final String exId, state;
            public final long anchorStartMs;
            public OpenRec(String exId, long anchorStartMs, String state) {
                this.exId = exId; this.anchorStartMs = anchorStartMs; this.state = state;
            }
        }
    }

    private final Context ctx;
    private final String id;          // MAC works as a Polar identifier on Android
    private final boolean withAcc;
    private final Sink sink;
    private volatile RecordingStore recordingStore;

    private final BleControlQueue work = new BleControlQueue();
    private final ScheduledExecutorService exec = work.control();
    // PFTP list/start block for up to LIST_TIMEOUT_S, and a record read for as long as the H10
    // keeps sending (readRecord). Keep those waits off the live-control executor so
    // stop/reconnect/ACC mode changes retain a bounded response time. PFTP stays strictly
    // serial: this is separation of queues, not parallel GATT traffic.
    private final ScheduledExecutorService recordingExec = work.recording();

    private final LifecycleSlot<PolarBleApi> apiSlot = new LifecycleSlot<>();
    private PolarBleApi api() { return apiSlot.get(); }
    private volatile Disposable hrDis;
    private volatile Disposable accDis;
    private volatile Disposable selectionScanDis;
    private final AtomicBoolean selectionScanActive = new AtomicBoolean(false);
    private final AccStreamSchedule accSchedule = new AccStreamSchedule(exec);
    private volatile boolean accDutyCycle = false;     // power-save ACC mode (runtime-toggleable); true = burst-sample. Default OFF = continuous
    private volatile boolean accEnabled = true;        // 姿勢推定トグル: false = ACC never streams (biggest H10 battery saving)
    private volatile boolean stopping = false;
    private volatile boolean recordingActive = false;
    private volatile boolean linkConnected = false;   // BLE link up — gates PFTP ops
    private volatile boolean externalBlocking = false;// a non-owned recording occupies the slot
    private final AtomicReference<HeldRecordingRelease.Offer> releaseOffer = new AtomicReference<>();
    private int recordingAttempt = 0;                 // recording-worker only — PFTP retry counter
    private int recoveryReconnects = 0;               // recording-worker only — bounded forced reconnects on stuck PFTP
    private boolean rebondTried = false;              // recording-worker only — one OS bond reset per stuck episode
    private final PairingPrompt pairing;              // one prompt budget for every lane that can ask to pair
    // Engine-provided "is live RR actually stale right now?" — consulted at the moment a
    // watchdog action RUNS (exec can lag behind the tick that queued it by a whole PFTP op).
    private volatile java.util.function.BooleanSupplier rrStale = () -> true;
    private final RecordReadWindow recordRead = new RecordReadWindow();   // #40
    // CAS-guarded so duplicate feature-ready callbacks can't queue two recording jobs.
    private final AtomicBoolean recordingHandledThisConn = new AtomicBoolean(false);
    // Bumped on every (re)connect. The recording job + its retries capture the gen they
    // belong to and bail if a newer connection has superseded them — so a retry scheduled
    // under a dropped connection never runs against a fresh one (the counters above are
    // reset per-connection on exec, keeping them exec-thread-confined).
    private final AtomicInteger connGen = new AtomicInteger(0);
    private final AtomicInteger streamGen = new AtomicInteger(0);
    // Serializes the live-stream subscription lifecycle (start/dispose). bleSdkFeatureReady
    // fires on the SDK callback thread while nudgeStreams runs on exec; without this the
    // check-then-set on hrDis/accDis could double-subscribe and double-count RR.
    private final Object streamLock = new Object();
    // Link-level stages come only from connectionRetry on exec; recording-lane stages are
    // published only while their link generation is current (see recordingStage).
    private final BleStageReporter stages;
    private final BleConnectionRetry connectionRetry;
    private final WakeupTimer wakeups;        // backoff delays that elapse through a CPU suspend
    private final PresenceWatch presence;     // looks for the H10 while a backoff stands by
    private static final long RESTART_SETTLE_MS = 3000;  // explicit disconnect → reconnect gap
    private static final long REBOND_HOLD_MS = 45_000;   // covers PolarBonding.rebond's bounded waits
    private static final long PAIRING_HOLD_MS = 75_000;  // covers PolarBonding.ensureBonded's two bounded waits

    public PolarBle(Context ctx, String mac, boolean withAcc, Sink sink) {
        this.ctx = ctx.getApplicationContext();
        this.id = mac;
        this.withAcc = withAcc;
        this.sink = sink;
        pairing = new PairingPrompt(SystemClock::elapsedRealtime, () -> PolarBonding.userCanAnswerPrompt(this.ctx));
        stages = new BleStageReporter(sink::onStage);
        wakeups = new WakeupTimer(this.ctx, exec);
        connectionRetry = new BleConnectionRetry((delay, waking, action) -> {
            if (waking) return wakeups.after(delay, action);
            java.util.concurrent.ScheduledFuture<?> future = exec.schedule(action, delay, TimeUnit.MILLISECONDS);
            return () -> future.cancel(false);
        }, new BleConnectionRetry.Link() {
            public boolean connected() { return linkConnected; }
            public void connect() throws Exception {
                PolarBleApi a = api();
                if (stopping || a == null) return;
                attachHeldLink(a);
                a.connectToDevice(id);
            }
            public void cancel() throws Exception { if (!stopping && api() != null) api().disconnectFromDevice(id); }
            public void report(String state, String reason, int attempt, long nextAt) {
                stages.report(state, reason, attempt, nextAt);
                sink.log(state + ": " + reason + " attempt=" + attempt);
            }
            public void standby(boolean watch) {
                if (stopping) return;
                if (watch) presence.start();
                sink.onStandby(true);
            }
            public void resume() {
                presence.stop();
                if (!stopping) sink.onStandby(false);
            }
        }, System::currentTimeMillis, Math::random);
        presence = new PresenceWatch(this.ctx, mac, () -> execSafe(() -> connectionRetry.sighted()), sink::log);
    }

    public void setRecordingStore(RecordingStore s) { this.recordingStore = s; }

    /** Whether an RR recording is currently running on the H10 (for the status badge). */
    public boolean isRecording() { return recordingActive; }

    /** A non-owned recording (e.g. Polar Beat) occupies the single slot, so we can't
     *  start ours — surfaced to the UI rather than silently deleting it. */
    public boolean isExternalBlocking() { return externalBlocking; }

    /** The held recording the user may release on the current link, or null. */
    public String releasableRecording() {
        HeldRecordingRelease.Offer offer = releaseOffer.get();
        return offer != null && isCurrentLink(offer.gen) ? offer.exId : null;
    }

    /** The held recording the user may also delete unread (a read of it failed on the current
     *  link), or null. */
    public String discardableRecording() {
        HeldRecordingRelease.Offer offer = releaseOffer.get();
        return offer != null && offer.unreadable && isCurrentLink(offer.gen) ? offer.exId : null;
    }

    /** The user confirmed releasing exactly {@code confirmedId} (#35). "ok" = queued on the
     *  recording lane; "not_held" = that recording is not (or no longer) on offer. Callable
     *  from any thread; claiming the offer makes a second request a no-op. Progress and
     *  failure show up as the recording stage. */
    public String releaseHeldRecording(String confirmedId) {
        HeldRecordingRelease.Offer offer = releaseOffer.get();
        if (offer == null || !offer.exId.equals(confirmedId) || !isCurrentLink(offer.gen)
                || !releaseOffer.compareAndSet(offer, null)) return "not_held";
        recordingSafe(() -> releaseHeld(offer));
        return "ok";
    }

    /** The user confirmed deleting exactly {@code confirmedId} unread (#35). Like
     *  {@link #releaseHeldRecording}, and "not_held" too unless a read of it failed. */
    public String discardHeldRecording(String confirmedId) {
        HeldRecordingRelease.Offer offer = releaseOffer.get();
        if (offer == null || !offer.offersDiscard(confirmedId) || !isCurrentLink(offer.gen)
                || !releaseOffer.compareAndSet(offer, null)) return "not_held";
        recordingSafe(() -> discardHeld(offer));
        return "ok";
    }

    /** Whether the phone holds an OS bond for this H10 (without one, an H10 that demands an
     *  encrypted link delivers no RR until the user accepts a pairing). */
    public boolean isBonded() { return PolarBonding.isBonded(ctx, id); }

    /** True when ACC is being duty-cycled for power saving — steps can't be counted
     *  accurately from short bursts, so the engine omits them. */
    public boolean accDutyCycled() { return withAcc && accEnabled && accDutyCycle; }

    public void start() {
        exec.execute(() -> {
            try {
                if (stopping) return;
                // Pairing (pairIfDue) starts only after the SDK client is published, so stop()
                // owns that client and interrupts the bond wait; bonding before publishing could
                // outlive stop() and create a client after shutdown was requested (#14).
                Set<PolarBleApi.PolarBleSdkFeature> features = EnumSet.of(
                        PolarBleApi.PolarBleSdkFeature.FEATURE_HR,
                        PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING,
                        PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_H10_EXERCISE_RECORDING,
                        // NOTE: NOT FEATURE_POLAR_DEVICE_TIME_SETUP — the H10 does not support
                        // time READ, so the SDK's feature-check probe hangs 10 s and aborts ALL
                        // streams (HR included). We start-anchor backfill to our own clock, so
                        // device time is unnecessary anyway.
                        PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO,
                        // Battery % via batteryLevelReceived. This is a plain GATT 0x180F read,
                        // NOT a feature-check probe like DEVICE_TIME_SETUP, so it does not hang.
                        PolarBleApi.PolarBleSdkFeature.FEATURE_BATTERY_INFO);
                PolarBleApi created = PolarBleApiDefaultImpl.defaultImplementation(ctx, features);
                try {
                    created.setApiLogger(s -> Log.d(TAG, "[sdk] " + s));
                    created.setAutomaticReconnection(true);
                    created.setApiCallback(callback);
                } catch (Throwable configureFailure) {
                    try { created.shutDown(); } catch (Throwable ignored) {}
                    throw configureFailure;
                }
                if (!apiSlot.publish(created, value -> {
                    try { value.shutDown(); } catch (Throwable ignored) {}
                })) return;
                sink.log("connecting " + id);
                connectionRetry.request("initial");
                pairIfDue();
            } catch (Throwable t) {
                sink.log("start failed: " + t.getMessage());
            }
        });
    }

    /** App returned to foreground — nudge the SDK to restart its BLE scan (it can't
     *  start a scan while the display is off), so a lost connection re-establishes. An
     *  unbonded H10 that delivers no RR may be waiting on a pairing only the user can grant,
     *  and now they can (#30). */
    public void foregroundEntered() {
        PolarBleApi a = api();
        if (a != null) { try { a.foregroundEntered(); } catch (Throwable ignored) {} }
        execSafe(this::pairIfDue);
    }

    /** Pair an unbonded H10 that delivers no RR while the user can answer the prompt (#30).
     *  An H10 that demands an encrypted link sends its own pairing request on every connect.
     *  Android shows it as a dialog only once this app has called createBond for the device
     *  and is in front; until then it is a notification, SMP times out, and the SDK's
     *  automatic reconnect raises it again. createBond cannot start while that request is in
     *  flight, so, like the bond reset, the link is held down through connectionRetry first;
     *  the bond runs on the recording lane (where PFTP's pairing prompt runs too, so the two
     *  never overlap) and a reconnect follows it, while the hold timer reconnects if the bond
     *  hangs. On the moto g05 the createBond itself timed out without a prompt and the H10's
     *  request on that reconnect came up as the dialog. A link whose RR flows needs no bond
     *  for live data — the recording lane asks for one then. Must run on exec. */
    private void pairIfDue() {
        if (stopping || api() == null || PolarBonding.isBonded(ctx, id)) return;
        if (!rrStale.getAsBoolean() || !pairing.claim()) return;
        sink.log("not bonded — holding the link and requesting OS pairing (accept the dialog on the phone)");
        markLinkDown();
        connectionRetry.restart("pairing", PAIRING_HOLD_MS);
        recordingSafe(() -> {
            PolarBonding.ensureBonded(ctx, id, sink::log);
            execSafe(() -> connectionRetry.reconnect("pairing"));
        });
    }

    /** See {@link #rrStale}. Wire before {@link #start()}. */
    public void setRrStaleCheck(java.util.function.BooleanSupplier s) { this.rrStale = s; }

    /** Where the stream watchdog may count RR silence from: {@link RecordReadWindow}. */
    public long silentSince(long since, long now) { return recordRead.silentSince(since, now); }

    /** Bluetooth adapter power-cycled back ON: the SDK's auto-reconnect does not reliably
     *  survive an adapter cycle, so re-issue the connect when the link is down. */
    public void reconnectIfDown() {
        execSafe(() -> {
            if (stopping || api() == null || linkConnected) return;
            sink.log("bluetooth adapter restarted — re-issuing connect");
            connectionRetry.adapterRestarted();
        });
    }

    /** Run work on the BLE worker, swallowing the rejection that happens if a teardown
     *  already shut the executor down (callbacks can still fire mid-stop). */
    private void execSafe(Runnable r) {
        if (stopping) return;
        try { exec.execute(r); } catch (RejectedExecutionException ignored) {}
    }

    private void execLater(long delayMs, Runnable r) {
        if (stopping) return;
        try { exec.schedule(r, delayMs, TimeUnit.MILLISECONDS); } catch (RejectedExecutionException ignored) {}
    }

    /** User-triggered, bounded discovery on the owned SDK instance. It never auto-selects. */
    public void scanDevices(int seconds, java.util.function.Consumer<List<PolarDeviceInfo>> ok,
            java.util.function.Consumer<Throwable> fail) {
        PolarBleApi a = api();
        if (stopping || a == null) { fail.accept(new IllegalStateException("BLE engine is not ready")); return; }
        if (!selectionScanActive.compareAndSet(false, true)) {
            fail.accept(new IllegalStateException("An H10 scan is already running"));
            return;
        }
        AtomicBoolean terminal = new AtomicBoolean(false);
        // An overlay: when the scan ends, the link stage it covered is shown again.
        stages.beginOverlay("scanning", "device_selection", 0, System.currentTimeMillis() + seconds * 1000L);
        try {
            selectionScanDis = a.searchForDevice()
                .filter(info -> info.isConnectable() && info.getHasHeartRateService())
                .distinct(info -> info.getAddress() != null ? info.getAddress() : info.getDeviceId())
                .take(Math.max(1, Math.min(15, seconds)), TimeUnit.SECONDS)
                .toList()
                .doFinally(() -> {
                    selectionScanDis = null;
                    stages.endOverlay();   // before the flag frees, so a next scan's overlay survives
                    selectionScanActive.set(false);
                    if (terminal.compareAndSet(false, true))
                        fail.accept(new IllegalStateException("H10 scan was cancelled"));
                })
                .subscribe(list -> {
                    if (terminal.compareAndSet(false, true)) ok.accept(list);
                }, error -> {
                    if (terminal.compareAndSet(false, true)) fail.accept(error);
                });
        } catch (Throwable error) {
            stages.endOverlay();
            selectionScanActive.set(false);
            if (terminal.compareAndSet(false, true)) fail.accept(error);
        }
    }

    private void recordingSafe(Runnable r) {
        if (stopping) return;
        try { recordingExec.execute(r); } catch (RejectedExecutionException ignored) {}
    }

    private void scheduleRecording(Runnable r, long delay, TimeUnit unit) {
        if (stopping) return;
        try { recordingExec.schedule(r, delay, unit); } catch (RejectedExecutionException ignored) {}
    }

    private boolean isCurrentLink(int gen) {
        return !stopping && api() != null && linkConnected && gen == connGen.get();
    }

    /** Recording-lane stage: published only while {@code gen} is still the live link, so a job
     *  of a dropped link can never overwrite the reconnect state that replaced it. */
    private void recordingStage(int gen, String value, String reason, int attempt, long nextRetryAt) {
        stages.reportIf(() -> isCurrentLink(gen), value, reason, attempt, nextRetryAt);
    }

    /** The link is gone, as reported by the SDK or because we tore it down. Advancing the
     *  generation supersedes the old link's recording jobs and their stage writes. */
    private void markLinkDown() {
        linkConnected = false;
        connGen.incrementAndGet();
        recordingHandledThisConn.set(false);
        disposeStreams();  // streamLock-guarded; safe vs a concurrent startHr on exec
        sink.onConnected(false);
    }

    /** If the phone already links the H10 (another app or a system service holds it, e.g. after
     *  this app's process was replaced), it does not advertise and the SDK would wait for it:
     *  prepare the SDK to dial it directly (#37). A failure leaves the ordinary connect. */
    @SuppressLint("MissingPermission") // BLUETOOTH_CONNECT is requested at runtime in MainActivity
    private void attachHeldLink(PolarBleApi a) {
        try {
            BluetoothDevice held = PresenceWatch.linkedToPhone(ctx, id);
            if (held == null) return;
            HeldLinkAttach.Outcome outcome =
                    HeldLinkAttach.prepare(PolarSdkSessions.of(a, id), held.getName());
            sink.log("phone already links the H10: attach " + outcome);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            sink.log("phone already links the H10: attach failed: " + e.getClass().getSimpleName());
        }
    }

    /** A link the phone already held can come up connected without its services discovered, so
     *  nothing ever flows: {@link HeldLinkDiscovery} checks every connection for that and
     *  finishes it (#37). On exec. */
    private void checkServiceDiscovery(int gen) {
        PolarBleApi a = api();
        if (a == null || !isCurrentLink(gen)) return;
        try {
            HeldLinkDiscovery.check(PolarSdkSessions.of(a, id).connectedServices(),
                    () -> isCurrentLink(gen), this::execLater, sink::log);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            sink.log("service discovery check unavailable: " + e.getClass().getSimpleName());
        }
    }

    /** Re-subscribe the live streams when the link is 'connected' but no data is flowing
     *  (a stream subscription errored). Gentle on purpose: it does NOT disconnect — an
     *  explicit disconnect won't auto-reconnect (the SDK treats it as intentional) and a
     *  reconnect needs a scan, and Android returns nothing to an unfiltered scan while the
     *  screen is off (PresenceWatch's address filter is exempt); repeated disconnect
     *  churn also wedges the BLE scanner. (A link the phone keeps after our process was
     *  replaced is taken over by the next connect, attachHeldLink, #37.) Driven by
     *  HrvEngine's watchdog. */
    public void nudgeStreams() {
        if (stopping || api() == null) return;
        execSafe(() -> {
            if (stopping || api() == null || !linkConnected) return;
            // Re-validate at execution time: exec may have been blocked by a long PFTP op
            // since the watchdog queued this — if RR resumed meanwhile, leave the streams be.
            if (!rrStale.getAsBoolean()) { sink.log("nudge skipped — RR already flowing"); return; }
            if (recordRead.reading()) { sink.log("nudge skipped — reading an H10 record"); return; }
            sink.log("nudge: re-subscribing streams (stale)");
            disposeStreams();
            startHr();
            beginAcc();
        });
    }

    /** Stream watchdog escalation: a 'connected' link that never delivered RR is a half-open
     *  orphan (e.g. after a force-stop / abrupt kill). Re-subscribing can't fix that — only a
     *  fresh link does. Force one clean disconnect→reconnect; the caller (HrvEngine watchdog)
     *  bounds how many times this runs per stale episode so churn can't wedge the scanner. */
    public void forceReconnect() {
        execSafe(() -> cleanReconnect("stall", true));
    }

    /** User-requested clean reconnect (dashboard button / notification action). Same path as
     *  the watchdog's forced reconnect, but without the RR-stale re-check: the user asked. */
    public void userReconnect() {
        execSafe(() -> cleanReconnect("user", false));
    }

    public void stop() {
        stopping = true;
        connectionRetry.stop();
        presence.close();
        wakeups.close();
        stages.stop("user_or_service_stop");
        recordingActive = false;
        disposeStreams();
        Disposable scan = selectionScanDis; selectionScanDis = null;
        if (scan != null) try { scan.dispose(); } catch (Throwable ignored) {}
        selectionScanActive.set(false);
        final PolarBleApi a = apiSlot.stopAndTake();
        // Interrupt any in-flight blocking recording op so teardown is NOT queued
        // behind a multi-second fetch (which would skip disconnect/shutDown).
        work.shutdownNow();
        if (a == null) return;
        // Tear down on a throwaway thread (never the possibly-busy worker) and ALWAYS
        // disconnect + shutDown, so the single-connection H10 is never orphaned. Any
        // leftover device recording is handled by the next launch via DB-persisted meta
        // (recovered if the stop was an OS kill, reclaimed if the user stopped cleanly).
        Thread t = new Thread(() -> {
            try { a.disconnectFromDevice(id); } catch (Throwable ignored) {}
            try { Thread.sleep(400); } catch (InterruptedException ignored) {}
            try { a.shutDown(); } catch (Throwable ignored) {}
        }, "polar-stop");
        t.setDaemon(true);
        t.start();
        try { t.join(2500); } catch (InterruptedException ignored) {}
    }

    // --- SDK callback -------------------------------------------------------
    private final PolarBleApiCallback callback = new PolarBleApiCallback() {
        @Override public void deviceConnected(PolarDeviceInfo info) {
            if (stopping) return;
            // New generation before the link reads as up, so no job of a prior link can pass
            // isCurrentLink in between.
            final int gen = connGen.incrementAndGet(); // supersede retries scheduled under a prior connection
            recordingHandledThisConn.set(false);
            linkConnected = true;
            execSafe(connectionRetry::connected);
            execSafe(() -> checkServiceDiscovery(gen));
            recordingSafe(() -> recordingAttempt = 0); // recording counters stay on recordingExec
            sink.onConnected(true);
            sink.log("connected " + info.getDeviceId());
        }
        @Override public void deviceConnecting(PolarDeviceInfo info) {
            if (!stopping) sink.log("connecting…");
        }
        @Override public void deviceDisconnected(PolarDeviceInfo info) {
            if (stopping) return;
            // Also fires for a pending connect we cancelled; connectionRetry tells the loss of
            // an established link (link_lost) from that echo.
            markLinkDown();
            execSafe(connectionRetry::disconnected);
            sink.log("disconnected");
        }
        @Override public void bleSdkFeatureReady(String identifier, PolarBleApi.PolarBleSdkFeature feature) {
            if (stopping) return;
            switch (feature) {
                case FEATURE_HR:
                    startHr();
                    break;
                case FEATURE_POLAR_ONLINE_STREAMING:
                    beginAcc();
                    break;
                case FEATURE_POLAR_H10_EXERCISE_RECORDING:
                    if (recordingHandledThisConn.compareAndSet(false, true)) {
                        // Defer the PFTP work so the live HR/ACC streams establish first.
                        // Running heavy blocking PFTP ops on the single BLE link right at
                        // connect competed with stream setup and dropped the connection,
                        // and the H10 returns OPERATION_NOT_PERMITTED(106) until it settles.
                        final int gen = connGen.get();   // this connection's generation
                        if (!stopping) {
                            final long next = System.currentTimeMillis() + RECORDING_DEFER_S * 1000L;
                            // Via exec: ordered after the link_ready that deviceConnected queued there.
                            execSafe(() -> recordingStage(gen, "recording_wait", "streams_settling", 0, next));
                            scheduleRecording(() -> runRecordingOnConnect(gen), RECORDING_DEFER_S, TimeUnit.SECONDS);
                        }
                    }
                    break;
                default:
                    break;
            }
        }
        @Override public void batteryLevelReceived(String identifier, int level) {
            if (stopping) return;
            sink.log("battery " + level + "%");
            sink.onBattery(level);
        }
        // Required abstract overrides for features we don't use (HTS thermometer +
        // the structured DIS-info callback); PolarBleApiCallback leaves these two open.
        @Override public void htsNotificationReceived(String identifier,
                com.polar.sdk.api.model.PolarHealthThermometerData data) { }
        @Override public void disInformationReceived(String identifier,
                com.polar.androidcommunications.api.ble.model.DisInfo disInfo) { }
    };

    // --- live streams (non-blocking; emit on the SDK thread into the Sink) --
    private void startHr() {
        synchronized (streamLock) {
            PolarBleApi a = api();
            if (stopping || a == null || (hrDis != null && !hrDis.isDisposed())) return;
            final int gen = streamGen.get();
            Disposable created = a.startHrStreaming(id).subscribe(
                    data -> {
                        if (stopping || !linkConnected || gen != streamGen.get()) return;
                        for (PolarHrData.PolarHrSample s : data.getSamples()) {
                            sink.onHr(s.getHr());
                            for (Integer rr : s.getRrsMs()) sink.onRr(rr.doubleValue());
                        }
                    },
                    err -> {
                        if (stopping || gen != streamGen.get()) return;
                        sink.log("hr stream err: " + err.getMessage());
                        synchronized (streamLock) {
                            if (gen == streamGen.get()) hrDis = null;
                        }
                    });
            hrDis = created.isDisposed() ? null : created;
        }
    }

    private void startAcc() {
        synchronized (streamLock) {
            PolarBleApi a = api();
            if (stopping || a == null || (accDis != null && !accDis.isDisposed())) return;
            final int accGen = accSchedule.generation();
            // Query the device's actual ACC capabilities and pick from them (25 Hz / ±2 G /
            // 16-bit when offered) instead of hardcoding — the H10 rejects unsupported combos
            // (a wrong/extra key made startAccStreaming error and posture never got samples).
            Disposable created = a.requestStreamSettings(id, PolarBleApi.PolarDeviceDataType.ACC)
                    .toFlowable()
                    .flatMap(available -> a.startAccStreaming(id, pickAccSetting(available)))
                    .subscribe(
                            data -> {
                                if (stopping || !linkConnected || accGen != accSchedule.generation()) return;
                                for (PolarAccelerometerData.PolarAccelerometerDataSample s : data.getSamples()) {
                                    sink.onAcc(s.getX(), s.getY(), s.getZ());
                                }
                            },
                            err -> {
                                if (stopping) return;
                                sink.log("acc stream err: " + err.getMessage());
                                synchronized (streamLock) {
                                    if (accGen == accSchedule.generation()) accDis = null;
                                }
                                // Default continuous mode previously had no recovery unless RR also
                                // failed. Retry the ACC stream itself without disturbing HR/RR.
                                if (!stopping && linkConnected && accEnabled && accGen == accSchedule.generation()) {
                                    try { exec.schedule(() -> {
                                        if (!stopping && linkConnected && accEnabled
                                                && accGen == accSchedule.generation()) beginAcc();
                                    }, RETRY_DELAY_S, TimeUnit.SECONDS); }
                                    catch (RejectedExecutionException ignored) {}
                                }
                            });
            accDis = created.isDisposed() ? null : created;
            sink.log("ACC streaming requested");
        }
    }

    /** Choose a light, supported ACC setting from what the device actually offers:
     *  prefer 25 Hz / 16-bit / ±2 G, else fall back to the smallest offered value. */
    private static PolarSensorSetting pickAccSetting(PolarSensorSetting available)
            throws com.polar.sdk.api.errors.PolarInvalidSensorSettingsError {
        Map<PolarSensorSetting.SettingType, Set<Integer>> avail = available.getSettings();
        Map<PolarSensorSetting.SettingType, Integer> chosen = new HashMap<>();
        putPreferred(chosen, avail, PolarSensorSetting.SettingType.SAMPLE_RATE, 25);
        putPreferred(chosen, avail, PolarSensorSetting.SettingType.RESOLUTION, 16);
        putPreferred(chosen, avail, PolarSensorSetting.SettingType.RANGE, 2);
        return new PolarSensorSetting(chosen);
    }

    private static void putPreferred(Map<PolarSensorSetting.SettingType, Integer> out,
            Map<PolarSensorSetting.SettingType, Set<Integer>> avail,
            PolarSensorSetting.SettingType type, int preferred) {
        Set<Integer> opts = avail != null ? avail.get(type) : null;
        if (opts == null || opts.isEmpty()) return;            // not offered — let the SDK default it
        out.put(type, opts.contains(preferred) ? preferred : Collections.min(opts));
    }

    private void disposeStreams() {
        cancelAccDuty();                 // stop the ACC duty cycle (if running) before tearing down
        synchronized (streamLock) {
            streamGen.incrementAndGet();
            Disposable h = hrDis, a = accDis;
            hrDis = null; accDis = null;
            if (h != null) { try { h.dispose(); } catch (Throwable ignored) {} }
            if (a != null) { try { a.dispose(); } catch (Throwable ignored) {} }
        }
    }

    /** Dispose only the ACC stream, leaving HR running — used between duty-cycle bursts. */
    private void disposeAcc() {
        synchronized (streamLock) {
            Disposable a = accDis; accDis = null;
            if (a != null) { try { a.dispose(); } catch (Throwable ignored) {} }
        }
    }

    /** Begin ACC sampling. 25 Hz is the H10's MINIMUM accelerometer rate, so when
     *  {@link #accDutyCycle} is on we cut its power by streaming a short burst once per
     *  period (posture refreshes each burst — it changes slowly; steps are omitted)
     *  rather than continuously. HR/RR are never affected. Runtime-toggleable. */
    private void beginAcc() {
        if (!withAcc || !accEnabled) return; // 姿勢推定OFF: ACCは一切購読しない
        final int gen = connGen.get();
        final boolean duty = accDutyCycle;
        accSchedule.begin(duty, ACC_DUTY_ON_MS, ACC_DUTY_PERIOD_MS,
                () -> !stopping && api() != null && linkConnected && accEnabled
                        && gen == connGen.get() && duty == accDutyCycle,
                this::startAcc, this::disposeAcc);
    }

    private void cancelAccDuty() {
        accSchedule.cancel();
    }

    /** Switch the ACC power mode at runtime (dashboard 省電力 toggle): true = burst/duty
     *  (low power, posture-only), false = continuous (full posture + steps). Re-applies to
     *  the live ACC stream without touching HR/RR. */
    public void setAccDutyCycle(boolean on) {
        if (accDutyCycle == on) return;
        accDutyCycle = on;
        execSafe(() -> {
            if (stopping || api() == null || !linkConnected || !withAcc || !accEnabled) return;
            cancelAccDuty();
            disposeAcc();
            beginAcc(); // re-reads accDutyCycle: continuous or burst
        });
    }

    /** Turn the accelerometer stream on/off at runtime (dashboard 姿勢推定 toggle).
     *  OFF unsubscribes ACC entirely — the H10 then only runs its ECG/RR path, which is the
     *  single biggest sensor-battery saving available (25 Hz is the ACC's MINIMUM rate, so
     *  even the duty-cycled power-save mode still pays for periodic ACC startup). HR/RR are
     *  untouched, so RMSSD keeps running. Applies live and to the next connect. */
    public void setAccEnabled(boolean on) {
        if (accEnabled == on) return;
        accEnabled = on;
        execSafe(() -> {
            if (stopping || api() == null || !withAcc) return;
            cancelAccDuty();
            disposeAcc();                          // OFF: drop the live subscription now
            if (accEnabled && linkConnected) beginAcc(); // ON: resume in the current power mode
        });
    }

    // --- recording lifecycle (dedicated serial worker; blocking RxJava stays off control) ---
    private enum FetchResult { PERSISTED, EMPTY, PFTP_FAILED, STORAGE_FAILED }
    private enum SlotClass { EMPTY, OURS_NO_META, FOREIGN, UNKNOWN }
    private enum RetryKind { NONE, PFTP, STORAGE }
    private enum PftpFailure { TRANSIENT, AUTHORIZATION, UNKNOWN }
    private static final class SlotState {
        final SlotClass kind;
        final String keptId;          // OURS_NO_META: the kept recording's name, if readable
        SlotState(SlotClass kind, String keptId) { this.kind = kind; this.keptId = keptId; }
    }
    private volatile PftpFailure lastPftpFailure = PftpFailure.UNKNOWN;

    /** Drive the single H10 slot on (re)connect. Recovers a DB-persisted recording if
     *  present (across reconnects AND app/OS restarts), else starts fresh while guarding
     *  a foreign slot. On a transient PFTP failure it retries rather than overwriting the
     *  not-yet-recovered gap. */
    private void runRecordingOnConnect(int gen) {
        if (!isCurrentLink(gen)) return;
        // Authorization evidence belongs to this recovery pass. A prior auth error must not
        // make a later timeout/storage incident eligible for an unrelated bond reset.
        lastPftpFailure = PftpFailure.UNKNOWN;
        if (!ensurePftpBond(gen) || !isCurrentLink(gen)) return;
        RetryKind retry = RetryKind.NONE;
        try {
            // Guard a foreign ACTIVE recording FIRST. An actively-recording exercise is NOT
            // listable until it is finalized, so classifySlot alone cannot see it — and both
            // recovery's stop and startFresh's slot-clear would kill it. requestRecordingStatus
            // sees it live; when it is someone else's (e.g. Polar Beat), leave the slot alone.
            RecordingOwnership.Probe active = activeRecording();
            if (!isCurrentLink(gen)) return;
            if (active.kind == RecordingOwnership.Kind.UNKNOWN) {
                sink.log("recording ownership unknown — leaving the slot untouched");
                retry = RetryKind.PFTP;
            } else if (active.kind == RecordingOwnership.Kind.FOREIGN) {
                externalBlocking = true;
                releaseOffer.set(null);
                sink.log("foreign recording active (" + active.identifier + ") — leaving the slot untouched");
                recordingStage(gen, "needs_action", "foreign_recording", 0, 0);
                return;
            }
            RecordingStore store = recordingStore;
            RecordingStore.OpenRec open = null;
            if (retry == RetryKind.NONE) {
                try { open = (store != null) ? store.getOpenRecording() : null; }
                catch (Throwable storageFailure) {
                    sink.log("recording metadata read failed: " + storageFailure.getMessage());
                    retry = RetryKind.STORAGE;
                }
            }
            // An active rmssd recording with no matching durable anchor is not safe to stop.
            if (retry == RetryKind.NONE && active.kind == RecordingOwnership.Kind.OURS
                    && (open == null || !active.identifier.equals(open.exId))) {
                sink.log("untracked active rmssd recording — preserving it");
                holdUnanchored(gen, active.identifier);
                return;
            }
            if (retry == RetryKind.NONE && open != null) {
                // Unifies same-process reconnect AND post-restart recovery: the anchor and
                // exId come from the DB, so even a brand-new process recovers the gap.
                FetchResult recovered = recoverRecording(open, gen, active.kind == RecordingOwnership.Kind.OURS);
                if (recovered == FetchResult.PFTP_FAILED) retry = RetryKind.PFTP;
                else if (recovered == FetchResult.STORAGE_FAILED) retry = RetryKind.STORAGE;
            }
            if (retry == RetryKind.NONE && isCurrentLink(gen)) {
                // (Re-)classify even after a recovery: recovery only settles OUR exercise's
                // fate — the slot could still hold a payload we must never overwrite, and
                // startFreshRecording's slot-clear would otherwise churn on PFTP 106.
                SlotState slot = classifySlot();
                if (slot.kind == SlotClass.UNKNOWN) {
                    retry = RetryKind.PFTP; // list failed — retry rather than guessing the slot state
                } else if (slot.kind == SlotClass.FOREIGN) {
                    externalBlocking = true;
                    releaseOffer.set(null);
                    sink.log("external recording present — not starting (slot not ours)");
                    recordingStage(gen, "needs_action", "foreign_slot", 0, 0);
                    return; // never delete a foreign device payload
                } else if (slot.kind == SlotClass.OURS_NO_META) {
                    sink.log("untracked rmssd recording present — preserving it; recovery metadata is missing");
                    holdUnanchored(gen, slot.keptId);
                    return; // never auto-delete an unanchored device payload
                } else {
                    externalBlocking = false;
                    releaseOffer.set(null);
                    FetchResult started = startFreshRecording(gen);
                    if (started == FetchResult.PFTP_FAILED) retry = RetryKind.PFTP;
                    else if (started == FetchResult.STORAGE_FAILED) retry = RetryKind.STORAGE;
                }
            }
        } catch (Throwable t) {
            sink.log("recording-on-connect failed: " + t.getMessage());
            retry = RetryKind.PFTP;
        }
        // A job of a dropped link owns nothing any more: the new link's job resets the
        // counters and reports the stage. Finishing here keeps the per-episode bounds intact.
        if (!isCurrentLink(gen)) return;
        if (retry == RetryKind.NONE) {
            recordingAttempt = 0; recoveryReconnects = 0; rebondTried = false;
            recordingStage(gen, "streaming", "recording_ready", 0, 0);
            return;
        }
        RecordingRecoveryPolicy.Failure failure = retry == RetryKind.STORAGE
                ? RecordingRecoveryPolicy.Failure.STORAGE : RecordingRecoveryPolicy.Failure.PFTP;
        RecordingRecoveryPolicy.Action action = RecordingRecoveryPolicy.decide(failure,
                recordingAttempt, MAX_RECORDING_ATTEMPTS, recoveryReconnects,
                MAX_RECOVERY_RECONNECTS, lastPftpFailure == PftpFailure.AUTHORIZATION,
                !rrStale.getAsBoolean(), rebondTried);
        if (action == RecordingRecoveryPolicy.Action.RETRY) {
            recordingAttempt++;
            String reason = retry == RetryKind.STORAGE ? "storage_retry" : "pftp_retry";
            sink.log("recording " + reason + " " + recordingAttempt + "/" + MAX_RECORDING_ATTEMPTS
                    + " in " + RETRY_DELAY_S + "s");
            long next = System.currentTimeMillis() + RETRY_DELAY_S * 1000L;
            recordingStage(gen, "retry_wait", reason, recordingAttempt, next);
            scheduleRecording(() -> runRecordingOnConnect(gen), RETRY_DELAY_S, TimeUnit.SECONDS);
        } else if (action == RecordingRecoveryPolicy.Action.PAUSE_STORAGE) {
            // Disk/DB failures cannot be repaired by touching BLE. Preserve the H10 slot
            // and finish in an observable state until a later reconnect/app restart retries.
            recordingStage(gen, "needs_action", "storage_unavailable", recordingAttempt, 0);
            sink.log("recording recovery paused — local storage unavailable; H10 slot preserved");
        } else if (action == RecordingRecoveryPolicy.Action.RECONNECT) {
            // PFTP stayed 106 through every retry on THIS link. A phone-side abrupt drop
            // (e.g. a Bluetooth toggle after a force-stop) can wedge the H10's PFTP so it
            // never clears on the same connection — only a fresh link does (what re-strapping
            // the H10 achieves). Force one clean reconnect and let recovery retry on the fresh
            // connection (recordingAttempt resets in deviceConnected).
            recoveryReconnects++;
            sink.log("recording stuck after retries — forcing clean reconnect "
                    + recoveryReconnects + "/" + MAX_RECOVERY_RECONNECTS);
            execSafe(this::forceReconnectForRecording);
        } else if (action == RecordingRecoveryPolicy.Action.REBOND) {
            // Fresh links didn't help either. RR flowing while PFTP still fails is the
            // signature of a one-sided bond loss (H10 battery pull / reset while the phone
            // still reports BONDED) — only re-pairing fixes that. A wedged sensor has stale
            // RR too, and rebonding THEN would destroy a good bond for nothing and leave an
            // unbonded reconnect loop spamming OS pairing dialogs — so the gate stays open
            // until RR proves the sensor alive. One reset per stuck episode.
            rebondTried = true;
            sink.log("recording still stuck with live RR — resetting the OS bond and reconnecting");
            holdLinkForRebond();
            pairing.spent(); // rebond prompts the OS pairing dialog
            boolean ok = PolarBonding.rebond(ctx, id, sink::log);
            sink.log(ok ? "bond re-established" : "bond reset failed");
            try { exec.schedule(() -> connectionRetry.reconnect("rebond"), 3, TimeUnit.SECONDS); }
            catch (RejectedExecutionException ignored) {}
        } else {
            recordingStage(gen, "needs_action", "pftp_retries_exhausted", recordingAttempt, 0);
            sink.log("recording recovery gave up — re-strap H10 to recover");
        }
    }

    /** A recording of ours holds the slot and this profile has no metadata that recovers it, so
     *  it stays on the device. Release is offered only when no profile's metadata names it: a
     *  user switch leaves the other profile able to recover it with its time (#35). */
    private void holdUnanchored(int gen, String exId) {
        externalBlocking = true;
        RecordingStore store = recordingStore;
        Boolean tracked = null;                 // unknown: neither offer nor name another profile
        try { if (store != null && exId != null) tracked = store.isTracked(exId); }
        catch (Throwable storageFailure) {
            sink.log("recording metadata read failed: " + storageFailure.getMessage());
        }
        String offered = tracked == null ? null
                : HeldRecordingRelease.releasable(exId, EX_PREFIX, tracked);
        releaseOffer.set(offered != null ? new HeldRecordingRelease.Offer(gen, offered) : null);
        recordingStage(gen, "needs_action",
                Boolean.TRUE.equals(tracked) ? "recording_other_user" : "recording_anchor_missing", 0, 0);
    }

    private void releaseHeld(HeldRecordingRelease.Offer offer) {
        RecordingStore store = recordingStore;
        if (store == null) return;
        freeHeldSlot(offer, "releasing_recording", "release", () -> HeldRecordingRelease.run(
                offer.exId, EX_PREFIX, releaseSlot(offer.gen), store::recPreserveReleased));
    }

    private void discardHeld(HeldRecordingRelease.Offer offer) {
        freeHeldSlot(offer, "discarding_recording", "discard", () -> HeldRecordingRelease.discard(
                offer.exId, EX_PREFIX, releaseSlot(offer.gen)));
    }

    /** Run a user-confirmed way of freeing the slot (order and abort rules:
     *  {@link HeldRecordingRelease}). A failure keeps the recording on the H10 and offers it
     *  again; otherwise the slot is looked at afresh, which starts a new recording once it is
     *  empty. */
    private void freeHeldSlot(HeldRecordingRelease.Offer offer, String stage, String action,
                              java.util.function.Supplier<HeldRecordingRelease.Outcome> steps) {
        int gen = offer.gen;
        if (!isCurrentLink(gen)) return;
        lastPftpFailure = PftpFailure.UNKNOWN;
        if (!ensurePftpBond(gen) || !isCurrentLink(gen)) return;
        recordingStage(gen, "recording_wait", stage, 0, 0);
        HeldRecordingRelease.Outcome outcome;
        try {
            outcome = steps.get();
        } catch (Throwable t) {
            sink.log(action + " failed: " + t);
            outcome = HeldRecordingRelease.Outcome.UNEXPECTED_FAILURE;
        }
        sink.log("held recording " + action + ": " + outcome);
        if (!isCurrentLink(gen)) return;  // the next link's job looks at the slot again
        if (outcome.failureReason != null) {
            releaseOffer.set(offer.after(outcome));
            recordingStage(gen, "needs_action", outcome.failureReason, 0, 0);
            return;
        }
        runRecordingOnConnect(gen);
    }

    private HeldRecordingRelease.Slot<PolarExerciseEntry> releaseSlot(int gen) {
        return new HeldRecordingRelease.Slot<PolarExerciseEntry>() {
            @Override public boolean linkCurrent() { return isCurrentLink(gen); }
            @Override public RecordingOwnership.Probe activeRecording() {
                return PolarBle.this.activeRecording();
            }
            @Override public boolean stop() {
                if (!stopRecording()) return false;
                recordingActive = false;
                return true;
            }
            @Override public List<PolarExerciseEntry> list() { return listExercises(); }
            @Override public String identifier(PolarExerciseEntry entry) { return entryIdentifier(entry); }
            @Override public double[] fetch(PolarExerciseEntry entry) {
                try {
                    PolarExerciseData data = readRecord(entry);
                    List<Integer> samples = data != null ? data.getHrSamples() : null; // RR ms
                    if (samples == null) {
                        sink.log("release fetch failed: no samples in the response");
                        return null;
                    }
                    double[] rr = new double[samples.size()];
                    for (int i = 0; i < rr.length; i++) rr[i] = samples.get(i);
                    return rr;
                } catch (Throwable t) {
                    sink.log("release fetch failed: " + t);
                    notePftpFailure(t);
                    return null;
                }
            }
            @Override public boolean remove(PolarExerciseEntry entry) {
                try {
                    api().removeExercise(id, entry).timeout(OP_TIMEOUT_S, TimeUnit.SECONDS).blockingAwait();
                    return true;
                } catch (Throwable t) {
                    sink.log("release remove failed: " + t);
                    notePftpFailure(t);
                    return false;
                }
            }
        };
    }

    /** Tear the link down through connectionRetry before the OS bond is reset, and wait (bounded)
     *  until that has happened on exec. Its settle timer reconnects even if rebond hangs. */
    private void holdLinkForRebond() {
        try {
            exec.submit(() -> {
                if (stopping || api() == null) return;
                markLinkDown();
                connectionRetry.restart("rebond", REBOND_HOLD_MS);
            }).get(OP_TIMEOUT_S, TimeUnit.SECONDS);
        } catch (Exception e) {
            sink.log("rebond disconnect not confirmed: " + e.getMessage());
        }
    }

    /** PFTP requires an encrypted (bonded) link — ANY PFTP op on an unbonded one makes the
     *  Android stack fire an OS pairing-request dialog, and with the retry/reconnect loops
     *  around recording that turns into an endless stream of dialogs. So all PFTP work is
     *  gated here instead: already bonded → proceed; otherwise prompt for pairing when
     *  {@link PairingPrompt} allows it (the user can answer, at most once per 10 min), and
     *  only while RR is flowing (an unresponsive H10 cannot complete SMP, so prompting would
     *  be pure dialog spam). While unbonded the recording job re-checks periodically without
     *  prompting — live HR/RR from an H10 that does not demand encryption needs no bond and
     *  keeps streaming throughout. Runs on the recording lane. */
    private boolean ensurePftpBond(int gen) {
        if (PolarBonding.isBonded(ctx, id)) return true;
        if (rrStale.getAsBoolean()) {
            sink.log("not bonded and RR not flowing — postponing pairing (re-strap H10 if this persists)");
        } else if (pairing.claim()) {
            sink.log("not bonded — requesting OS pairing (accept the dialog on the phone)");
            PolarBonding.ensureBonded(ctx, id, sink::log);
            if (PolarBonding.isBonded(ctx, id)) return true;
            sink.log("pairing not completed — recording deferred (live HR/RR unaffected)");
        } else {
            sink.log("not bonded — pairing prompt waits for the app in front (rate-limited); recording deferred");
        }
        // Quiet re-check: picks up a bond made later (user accepts the dialog or pairs from
        // Settings) without another prompt, then resumes recording on this same connection.
        recordingStage(gen, "recording_wait", "pairing_required", 0, System.currentTimeMillis() + 60_000);
        scheduleRecording(() -> runRecordingOnConnect(gen), 60, TimeUnit.SECONDS);
        return false;
    }

    /** Four-way ownership probe. UNKNOWN is deliberately fail-closed: no recording-changing
     *  operation may run until ownership is positively known (#20). */
    private RecordingOwnership.Probe activeRecording() {
        try {
            androidx.core.util.Pair<Boolean, String> st = api().requestRecordingStatus(id)
                    .timeout(OP_TIMEOUT_S, TimeUnit.SECONDS).blockingGet();
            if (st == null) return new RecordingOwnership.Probe(RecordingOwnership.Kind.UNKNOWN, null);
            String idf = st.second;
            return new RecordingOwnership.Probe(RecordingOwnership.classify(st.first, idf, EX_PREFIX), idf);
        } catch (Throwable t) {
            sink.log("requestRecordingStatus failed: " + t);
            notePftpFailure(t);
            return new RecordingOwnership.Probe(RecordingOwnership.Kind.UNKNOWN, null);
        }
    }

    /** Recovery's PFTP is wedged on the current link — get a fresh link so recovery retries on
     *  a new connection (recordingAttempt resets in deviceConnected). Already on exec. RR may
     *  be flowing perfectly here (it's PFTP that's stuck), so no staleness gate. */
    private void forceReconnectForRecording() { cleanReconnect("recording_stuck", false); }

    /** Tear the current link down and connect again (live streams or recording wedged on it).
     *  The link is marked down here rather than on the SDK's disconnect callback, which is
     *  posted later and is lost on a wedged stack; connectionRetry's settle timer owns the
     *  reconnect, because an explicit disconnect disables the SDK's auto-reconnect.
     *  Must run on exec. */
    private void cleanReconnect(String reason, boolean onlyIfRrStale) {
        if (stopping || api() == null) return;
        // Re-validate at execution time: this can run a whole PFTP op after the watchdog
        // queued it — disconnecting a link whose RR recovered meanwhile would only re-create
        // the outage it was meant to fix.
        if (onlyIfRrStale && !rrStale.getAsBoolean()) { sink.log("forced reconnect skipped — RR already flowing"); return; }
        if (onlyIfRrStale && recordRead.reading()) {
            sink.log("forced reconnect skipped — reading an H10 record");
            return;
        }
        sink.log("clean reconnect: " + reason);
        markLinkDown();
        connectionRetry.restart(reason, RESTART_SETTLE_MS);
    }

    /** Stop → fetch → replay+persist → remove a recoverable recording. */
    private FetchResult recoverRecording(RecordingStore.OpenRec open, int gen, boolean active) {
        try {
            // Stop FIRST. An actively-recording exercise is NOT listable until it is
            // finalized, so listing before stopping makes matchEntry find nothing and we
            // would wrongly discard a live gap. No-op if already stopped (memory full).
            if (active) {
                if (!stopRecording()) return FetchResult.PFTP_FAILED;
                if (!isCurrentLink(gen)) return FetchResult.PFTP_FAILED;
                recordingActive = false;
            }
            List<PolarExerciseEntry> entries = listExercises();
            if (entries == null) {
                // Listing FAILED (PFTP 106 / timeout) — NOT the same as "no recording". We must
                // not conclude it is gone: that would drop the anchor (recRemoved) and let the
                // subsequent startFresh delete the un-fetched gap. Keep it and retry next time.
                sink.log("recover: listExercises failed — keeping recording for retry");
                return FetchResult.PFTP_FAILED;
            }
            if (!isCurrentLink(gen)) return FetchResult.PFTP_FAILED;
            PolarExerciseEntry entry = matchEntry(entries, open.exId);
            if (entry == null) {
                // Listing SUCCEEDED and there is genuinely no matching exercise (start never
                // persisted on-device, or already removed) → safe to mark removed.
                sink.log("recover: no device entry for " + open.exId + " — marking removed");
                RecordingStore s = recordingStore;
                try { if (s != null) s.recRemoved(open.exId); }
                catch (Throwable storageFailure) {
                    sink.log("recording metadata finalize failed: " + storageFailure.getMessage());
                    return FetchResult.STORAGE_FAILED;
                }
                return FetchResult.EMPTY;
            }
            boolean uncertainAnchor = RecordingStartAttempt.requiresQuarantine(open.state);
            return fetchAndBackfill(entry, open.anchorStartMs, open.exId, gen, uncertainAnchor);
        } catch (Throwable t) {
            sink.log("recover failed: " + t.getMessage());
            notePftpFailure(t);
            return FetchResult.PFTP_FAILED;
        }
    }

    /** Read one H10 record, for the restore and the release alike, with its progress in the log
     *  and the link raised once the H10 answers (#35). Throws what the SDK throws. */
    private PolarExerciseData readRecord(PolarExerciseEntry entry) {
        TransferMeter meter = new TransferMeter(SystemClock::elapsedRealtime, sink::log);
        Runnable restore = () -> {};
        try {
            restore = PolarSdkSessions.of(api(), id).prepareRead(meter::packet, sink::log);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            // The read itself works without this: it is only slower and unmeasured.
            sink.log("H10 record read not prepared: " + e.getClass().getSimpleName());
        }
        boolean completed = false;
        int link = connGen.get();
        recordRead.begin(() -> isCurrentLink(link));   // the stream watchdog waits (#40)
        try {
            PolarExerciseData data = api().fetchExercise(id, entry)
                    .timeout(FETCH_TIMEOUT_S, TimeUnit.SECONDS).blockingGet();
            completed = true;
            return data;
        } finally {
            recordRead.end(System.currentTimeMillis());   // first: nothing below may skip it
            meter.finish(completed);
            try { restore.run(); }
            catch (RuntimeException e) {
                sink.log("link priority not restored: " + e.getClass().getSimpleName());
            }
        }
    }

    private FetchResult fetchAndBackfill(PolarExerciseEntry entry, long anchorStartMs, String exId,
            int gen, boolean uncertainAnchor) {
        // No anchor validity check here: recPersistGap quarantines an implausible anchor
        // (raw RR preserved durably in SQLite) and returns QUARANTINED, which lets the device
        // exercise be removed below. An early EMPTY return instead left the slot occupied
        // forever — no branch could ever clear it.
        RecordingStore store = recordingStore;
        if (store == null) return FetchResult.STORAGE_FAILED;
        try {
            PolarExerciseData data = readRecord(entry);
            if (!isCurrentLink(gen)) return FetchResult.PFTP_FAILED;
            List<Integer> samples = data != null ? data.getHrSamples() : null; // RR ms (recorded as RR)
            int n = samples != null ? samples.size() : 0;
            double[] rr = new double[n];
            long sum = 0;
            for (int i = 0; i < n; i++) { rr[i] = samples.get(i); sum += samples.get(i); }
            if (n < 2) sink.log("backfill: " + n + " samples — preserving raw payload before removal");
            boolean truncated = detectTruncated(n, sum, anchorStartMs);
            RecordingStore.PersistResult persisted;
            try {
                store.recFetching(exId, n, sum, truncated);
                persisted = uncertainAnchor
                        ? store.recPersistUncertainGap(rr, anchorStartMs, exId)
                        : store.recPersistGap(rr, anchorStartMs, exId, truncated);
            } catch (Throwable storageFailure) {
                sink.log("backfill storage failed: " + storageFailure.getMessage());
                return FetchResult.STORAGE_FAILED;
            }
            if (!persisted.isDurable()) {
                sink.log("backfill not persisted; keeping exercise for retry");
                return FetchResult.STORAGE_FAILED; // never reset a healthy BLE link for a DB/disk failure
            }
            if (!isCurrentLink(gen)) return FetchResult.PFTP_FAILED;
            // Durable. Remove from the device; if remove fails the recording stays open
            // ('persisted') and a later retry re-fetches idempotently before reclaiming.
            try {
                api().removeExercise(id, entry).timeout(OP_TIMEOUT_S, TimeUnit.SECONDS).blockingAwait();
                store.recRemoved(exId);
                return FetchResult.PERSISTED;
            } catch (Throwable t) {
                sink.log("removeExercise failed (data persisted): " + t.getMessage());
                notePftpFailure(t);
                return FetchResult.PFTP_FAILED; // don't start fresh yet — retry the remove
            }
        } catch (Throwable t) {
            sink.log("fetchAndBackfill failed: " + t.getMessage());
            notePftpFailure(t);
            return FetchResult.PFTP_FAILED;
        }
    }

    private FetchResult startFreshRecording(int gen) {
        if (!isCurrentLink(gen)) return FetchResult.PFTP_FAILED;
        // No setLocalTime: the H10 doesn't support the time feature cleanly (see start()),
        // and backfill is start-anchored to our own clock, so device time is not needed.
        // The caller has positively classified the slot as empty, or has just durably recovered
        // and removed its tracked exercise. Never auto-delete an untracked payload here.
        RecordingStartAttempt attempt = RecordingStartAttempt.create(System::currentTimeMillis);
        String exId = attempt.exId;
        long startReqMs = attempt.anchorStartMs;
        RecordingStore store = recordingStore;
        if (store == null) return FetchResult.STORAGE_FAILED;
        try { store.recStarting(exId, startReqMs); }
        catch (Throwable storageFailure) {
            sink.log("recording anchor persistence failed: " + storageFailure.getMessage());
            return FetchResult.STORAGE_FAILED;
        }
        try {
            api().startRecording(id, exId,
                    PolarH10OfflineExerciseApi.RecordingInterval.INTERVAL_1S,
                    PolarH10OfflineExerciseApi.SampleType.RR)
                    .timeout(OP_TIMEOUT_S, TimeUnit.SECONDS).blockingAwait();
            if (!isCurrentLink(gen)) return FetchResult.PFTP_FAILED;
            recordingActive = true;
            try { store.recActive(exId, System.currentTimeMillis(), false); }
            catch (Throwable storageFailure) {
                sink.log("recording acknowledgement persistence failed: " + storageFailure.getMessage());
                return FetchResult.STORAGE_FAILED;
            }
            sink.log("RR recording started");
            return FetchResult.PERSISTED;
        } catch (Throwable t) {
            sink.log("startRecording failed: " + t.getMessage());
            notePftpFailure(t);
            if (isCurrentLink(gen)) {
                // The command may have reached the H10 before the acknowledgement timed out.
                // Correlate the exact attempt ID; never retry with an older anchor.
                boolean definitelyNotStarted = isDefiniteStartRejection(t);
                RecordingOwnership.Probe probe = definitelyNotStarted
                        ? new RecordingOwnership.Probe(RecordingOwnership.Kind.INACTIVE, null)
                        : activeRecording();
                RecordingStartAttempt.Resolution resolution = RecordingStartAttempt.resolveFailure(
                        definitelyNotStarted, probe.kind, exId, probe.identifier);
                if (resolution == RecordingStartAttempt.Resolution.ACTIVE_UNCERTAIN) {
                    recordingActive = true;
                    try { store.recActive(exId, System.currentTimeMillis(), true); }
                    catch (Throwable storageFailure) { return FetchResult.STORAGE_FAILED; }
                    sink.log("RR recording start reconciled after timeout");
                    return FetchResult.PERSISTED;
                }
                if (resolution == RecordingStartAttempt.Resolution.PRESERVE_UNCERTAIN) {
                    sink.log("recording start outcome uncertain — preserving anchor and not retrying destructively");
                    return FetchResult.PFTP_FAILED;
                }
            }
            // A confirmed non-start is terminal for this attempt. The outer delayed retry
            // creates a fresh ID and anchor, so recovered points cannot inherit retry delay.
            try { store.recRemoved(exId); }
            catch (Throwable storageFailure) { return FetchResult.STORAGE_FAILED; }
            recordingActive = false;
            return FetchResult.PFTP_FAILED;
        }
    }

    // --- recording helpers ---------------------------------------------------
    private List<PolarExerciseEntry> listExercises() {
        try {
            return api().listExercises(id).toList().timeout(LIST_TIMEOUT_S, TimeUnit.SECONDS).blockingGet();
        } catch (Throwable t) {
            sink.log("listExercises failed: " + t);
            notePftpFailure(t);
            return null;
        }
    }

    /** Stop a positively identified owned active recording. Failure is observable and blocks
     *  listing/removal; guessing after a failed stop can lose the still-active payload. */
    private boolean stopRecording() {
        try {
            api().stopRecording(id).timeout(OP_TIMEOUT_S, TimeUnit.SECONDS).blockingAwait();
            return true;
        } catch (Throwable t) {
            sink.log("stopRecording failed: " + t);
            notePftpFailure(t);
            return false;
        }
    }

    /** Find the on-device exercise matching our exId; fall back to the single owned slot. */
    private static PolarExerciseEntry matchEntry(List<PolarExerciseEntry> entries, String exId) {
        if (entries == null || entries.isEmpty()) return null;
        if (exId != null) {
            for (PolarExerciseEntry e : entries) {
                if (exId.equals(entryIdentifier(e))) return e;
            }
        }
        // Fallback ONLY when the single entry has no usable identifier (firmware quirk) —
        // never match a DIFFERENT known identifier to our exId (it would replay the wrong
        // recording at the wrong anchor). A failed start leaves no device entry, so this
        // returns null and the caller self-heals to a fresh start.
        if (entries.size() == 1 && entryIdentifier(entries.get(0)) == null) return entries.get(0);
        return null;
    }

    private SlotState classifySlot() {
        List<PolarExerciseEntry> entries = listExercises();
        if (entries == null) return new SlotState(SlotClass.UNKNOWN, null);
        if (entries.isEmpty()) return new SlotState(SlotClass.EMPTY, null);
        RecordingStore store = recordingStore;
        boolean kept = false;
        String keptId = null;
        for (PolarExerciseEntry e : entries) {
            String idf = entryIdentifier(e);
            if (idf != null && !idf.startsWith(EX_PREFIX))
                return new SlotState(SlotClass.FOREIGN, null);                     // known-foreign
            if (idf == null) { kept = true; continue; }
            // ^ unreadable identifier (firmware quirk): matchEntry treats a single null-id
            //   entry as OURS during recovery, so classifying it FOREIGN here would block the
            //   slot forever. Preserve it as ours-without-meta instead (never auto-deleted).
            if (store != null && store.canRemoveDiscarded(idf)) {
                try {
                    api().removeExercise(id, e).timeout(OP_TIMEOUT_S, TimeUnit.SECONDS).blockingAwait();
                    sink.log("removed explicitly discarded recording " + idf);
                    continue;
                } catch (Throwable t) {
                    sink.log("remove discarded recording failed: " + t.getMessage());
                    notePftpFailure(t);
                    return new SlotState(SlotClass.UNKNOWN, null);
                }
            }
            kept = true;
            if (keptId == null) keptId = idf;
        }
        return new SlotState(kept ? SlotClass.OURS_NO_META : SlotClass.EMPTY, keptId);
    }

    private static String entryIdentifier(PolarExerciseEntry e) {
        try { return e.getIdentifier(); } catch (Throwable t) { return null; }
    }

    /** Heuristic memory-full detection: the recording auto-stopped well before now AND is
     *  near the RR cap / ~18 h, so only [start, start+duration] is valid (truncated). */
    private static boolean detectTruncated(int rrCount, long sumMs, long anchorStartMs) {
        long tail = System.currentTimeMillis() - (anchorStartMs + sumMs);
        boolean bigTail = tail > TRUNCATE_TAIL_MS;          // last beat is long before now
        boolean nearCap = rrCount >= (long) (RR_CAP * 0.98);
        boolean longDur = sumMs >= FULL_DURATION_MS;
        return bigTail && (nearCap || longDur);
    }

    private void notePftpFailure(Throwable t) {
        StringBuilder detail = new StringBuilder();
        for (Throwable c = t; c != null && detail.length() < 1000; c = c.getCause()) {
            detail.append(' ').append(c.getClass().getName()).append(' ').append(c.getMessage());
        }
        String s = detail.toString().toLowerCase(java.util.Locale.ROOT);
        lastPftpFailure = (s.contains("auth") || s.contains("bond") || s.contains("encrypt")
                || s.contains("insufficient security") || s.contains("permission denied"))
                ? PftpFailure.AUTHORIZATION
                : (s.contains("timeout") || s.contains("operation_not_permitted") || s.contains("106"))
                    ? PftpFailure.TRANSIENT : PftpFailure.UNKNOWN;
    }

    /** H10/PFTP 106 rejects the start command before a recording is created. Other transport
     *  errors can have an unknown acknowledgement outcome and must be reconciled by ID. */
    private static boolean isDefiniteStartRejection(Throwable t) {
        StringBuilder detail = new StringBuilder();
        for (Throwable c = t; c != null && detail.length() < 1000; c = c.getCause())
            detail.append(' ').append(c.getClass().getName()).append(' ').append(c.getMessage());
        String s = detail.toString().toLowerCase(java.util.Locale.ROOT);
        return s.contains("operation_not_permitted") || s.contains("operation not permitted")
                || s.matches(".*(^|[^0-9])106([^0-9]|$).*");
    }
}
