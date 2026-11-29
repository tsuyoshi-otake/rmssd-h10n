package dev.otake.rmssdh10n;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import androidx.core.content.ContextCompat;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Looks for the H10 while the connection supervisor stands by in a backoff, so a sensor that
 * comes back into range is connected at once instead of after the rest of the backoff (#31).
 * The scan is filtered to the H10's address, which the Bluetooth controller matches itself:
 * it keeps running with the screen off and wakes the CPU only on a match, at the low-power
 * duty cycle (#32). A linked H10 does not advertise, so a link the phone already holds (made
 * by another app or a system service, #37) counts as a sighting too, as does one that comes
 * up while watching. The first sighting ends the watch and is reported once; a short wake lock
 * keeps the CPU up until the report reaches the control lane, which then holds the CPU itself.
 */
final class PresenceWatch {
    private static final long HOLD_MS = 10_000;
    // The ACL broadcast can arrive before the holder's GATT connection is listed, which the
    // connect that follows a sighting looks for.
    private static final long LINK_SETTLE_MS = 1_500;

    /** One watch: its scan and link receiver. Replaced, never reused. */
    private static final class Watch {
        ScanCallback scan;
        BroadcastReceiver link;
    }

    private final Context ctx;
    private final String mac;
    private final Runnable onSeen;
    private final Consumer<String> log;
    private final PowerManager.WakeLock hold;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Watch active;
    private boolean closed;

    PresenceWatch(Context ctx, String mac, Runnable onSeen, Consumer<String> log) {
        this.ctx = ctx;
        this.mac = mac == null ? "" : mac.toUpperCase(Locale.ROOT);
        this.onSeen = onSeen;
        this.log = log;
        PowerManager pm = ctx.getSystemService(PowerManager.class);
        hold = pm != null ? pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rmssd:presence") : null;
        if (hold != null) hold.setReferenceCounted(false);
    }

    /** The H10 as a device the phone holds a GATT link to, for any app or system service,
     *  or null (also when that cannot be read). */
    @SuppressLint("MissingPermission") // BLUETOOTH_CONNECT is requested at runtime in MainActivity
    static BluetoothDevice linkedToPhone(Context ctx, String mac) {
        try {
            BluetoothManager bm = ctx.getSystemService(BluetoothManager.class);
            if (bm == null || mac == null) return null;
            for (BluetoothDevice d : bm.getConnectedDevices(BluetoothProfile.GATT)) {
                if (mac.equalsIgnoreCase(d.getAddress())) return d;
            }
        } catch (RuntimeException ignored) {}   // no permission or adapter: not linked
        return null;
    }

    synchronized void start() {
        if (closed || active != null) return;
        if (!BluetoothAdapter.checkBluetoothAddress(mac)) {
            log.accept("presence watch unavailable");
            return;
        }
        Watch watch = new Watch();
        active = watch;
        watch.link = listenForLink(watch);   // first, so a link made meanwhile is not missed
        if (linkedToPhone(ctx, mac) != null) {
            seen(watch, "already linked");
            return;
        }
        watch.scan = startScan(watch);
        if (watch.scan == null && watch.link == null) {
            active = null;
            log.accept("presence watch unavailable");
        } else {
            log.accept("presence watch on");
        }
    }

    synchronized void stop() { end(); }

    /** Stops for good: a start racing a teardown does nothing. */
    synchronized void close() { closed = true; end(); }

    private BroadcastReceiver listenForLink(Watch watch) {
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (device == null || !mac.equalsIgnoreCase(device.getAddress())) return;
                if (hold != null) hold.acquire(HOLD_MS);
                main.postDelayed(() -> seen(watch, "linked"), LINK_SETTLE_MS);
            }
        };
        try {
            // Exported: the Bluetooth stack sends this protected broadcast, which another app
            // cannot send, and may not run as a UID that reaches a non-exported receiver.
            ContextCompat.registerReceiver(ctx, receiver,
                    new IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED),
                    ContextCompat.RECEIVER_EXPORTED);
            return receiver;
        } catch (RuntimeException e) {
            log.accept("presence link watch not started: " + e.getClass().getSimpleName());
            return null;
        }
    }

    @SuppressLint("MissingPermission") // BLUETOOTH_SCAN is requested at runtime in MainActivity
    private ScanCallback startScan(Watch watch) {
        BluetoothLeScanner scanner = scanner();
        if (scanner == null) return null;
        ScanCallback cb = new ScanCallback() {
            @Override public void onScanResult(int callbackType, ScanResult result) {
                seen(watch, "advertising");
            }
            @Override public void onBatchScanResults(List<ScanResult> results) {
                if (!results.isEmpty()) seen(watch, "advertising");
            }
            @Override public void onScanFailed(int errorCode) {
                log.accept("presence scan failed: " + errorCode);
                synchronized (PresenceWatch.this) { if (watch.scan == this) watch.scan = null; }
            }
        };
        try {
            scanner.startScan(
                    Collections.singletonList(new ScanFilter.Builder().setDeviceAddress(mac).build()),
                    new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(),
                    cb);
            return cb;
        } catch (Throwable t) {
            log.accept("presence scan not started: " + t.getMessage());
            return null;
        }
    }

    private void seen(Watch watch, String how) {
        synchronized (this) {
            if (active != watch) return;   // stopped meanwhile, or already reported
            end();
        }
        if (hold != null) hold.acquire(HOLD_MS);
        log.accept("presence: H10 seen (" + how + ")");
        onSeen.run();
    }

    @SuppressLint("MissingPermission")
    private void end() {
        Watch watch = active;
        active = null;
        if (watch == null) return;
        if (watch.link != null) {
            try { ctx.unregisterReceiver(watch.link); } catch (RuntimeException ignored) {}
            watch.link = null;
        }
        if (watch.scan != null) {
            try {
                BluetoothLeScanner scanner = scanner();
                if (scanner != null) scanner.stopScan(watch.scan);
            } catch (Throwable ignored) {}   // the adapter went off: the scan is gone with it
            watch.scan = null;
        }
    }

    private BluetoothLeScanner scanner() {
        BluetoothManager bm = ctx.getSystemService(BluetoothManager.class);
        BluetoothAdapter ad = bm != null ? bm.getAdapter() : null;
        return ad != null && ad.isEnabled() ? ad.getBluetoothLeScanner() : null;
    }
}
