package dev.otake.rmssdh10n;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;

import com.polar.androidcommunications.api.ble.BleDeviceListener;
import com.polar.androidcommunications.api.ble.model.BleDeviceSession;
import com.polar.androidcommunications.api.ble.model.gatt.BleGattBase;
import com.polar.androidcommunications.api.ble.model.gatt.client.BleHrClient;
import com.polar.androidcommunications.api.ble.model.gatt.client.psftp.BlePsFtpClient;
import com.polar.androidcommunications.api.ble.model.gatt.client.psftp.BlePsFtpUtils;
import com.polar.androidcommunications.common.ble.BleUtils;
import com.polar.androidcommunications.enpoints.ble.bluedroid.host.BDDeviceSessionImpl;
import com.polar.androidcommunications.enpoints.ble.bluedroid.host.connection.ConnectionInterface;
import com.polar.sdk.api.PolarBleApi;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/**
 * The Polar BLE SDK 6.16.1 internals the app reaches into: for {@link HeldLinkAttach} and
 * {@link HeldLinkDiscovery} (#37, #40), and for the link priority and packet progress of an H10
 * record read (#35). The SDK has no public way to dial a sensor that is not advertising, to
 * discover the services of a connection it reported without them, or to ask for a faster link,
 * so this takes its device listener, the listener's GATT operations and a session's GATT
 * client by reflection. The app is not minified, and {@code PolarSdkContractTest} fails if an
 * SDK update moves them, changes how a session becomes connectable, no longer skips the
 * discovery, changes how it records notification states, or stops reporting packets.
 */
final class PolarSdkSessions implements HeldLinkAttach.Sessions {
    /** Heart-rate service 0x180D, little-endian as in a 16-bit service advertisement. */
    private static final byte[] HR_SERVICE_16 = { 0x0D, 0x18 };

    private final BleDeviceListener listener;
    private final String address;

    private PolarSdkSessions(BleDeviceListener listener, String mac) {
        this.listener = listener;
        this.address = mac.toUpperCase(Locale.ROOT);   // the SDK compares addresses exactly
    }

    static PolarSdkSessions of(PolarBleApi api, String mac) throws ReflectiveOperationException {
        Field field = listenerField(api.getClass());
        field.setAccessible(true);
        Object listener = field.get(api);
        if (listener == null) throw new NoSuchFieldException("Polar SDK device listener is unset");
        return new PolarSdkSessions((BleDeviceListener) listener, mac);
    }

    static Field listenerField(Class<?> apiClass) throws NoSuchFieldException {
        return field(apiClass, "listener", BleDeviceListener.class, "Polar SDK device listener");
    }

    /** The listener's GATT operations: connecting, service discovery and so on. */
    static Field connectionField(Class<?> listenerClass) throws NoSuchFieldException {
        return field(listenerClass, "connectionInterface", ConnectionInterface.class,
                "Polar SDK GATT operations");
    }

    private static Field field(Class<?> owner, String name, Class<?> type, String what)
            throws NoSuchFieldException {
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            try {
                Field field = c.getDeclaredField(name);
                if (type.isAssignableFrom(field.getType())) return field;
            } catch (NoSuchFieldException ignored) {}   // look in the superclass
        }
        throw new NoSuchFieldException(what);
    }

    @Override public HeldLinkAttach.Session existing() {
        BleDeviceSession session = find();
        return session == null ? null : wrap(session);
    }

    @Override public HeldLinkAttach.Session obtain() {
        return wrap(listener.sessionByAddress(address));   // find-or-create, without a scan
    }

    /** The session's GATT client, which the SDK keeps package-private. */
    static Method gattGetter(Class<?> sessionClass) throws NoSuchMethodException {
        Method method = sessionClass.getDeclaredMethod("getGatt");
        if (!BluetoothGatt.class.equals(method.getReturnType())) {
            throw new NoSuchMethodException("Polar SDK session GATT client");
        }
        return method;
    }

    /**
     * Prepare the connected sensor for one record read: report the size of every PS-FTP packet
     * to {@code onPacket}, and ask for a high-priority link from the first one on (the idle
     * connection interval the H10 asks for, 405 ms, slows a long record; when the link is
     * raised: {@link RecordReadPriority}). The returned action takes the listener off again and,
     * if the link was raised, asks for the balanced priority the SDK itself uses on connect.
     */
    @SuppressLint("MissingPermission") // BLUETOOTH_CONNECT is requested at runtime in MainActivity
    Runnable prepareRead(LongConsumer onPacket, Consumer<String> log)
            throws ReflectiveOperationException {
        BDDeviceSessionImpl session = connected();
        BleGattBase client = session.fetchClient(BlePsFtpUtils.RFC77_PFTP_SERVICE);
        if (!(client instanceof BlePsFtpClient)) {
            throw new NoSuchFieldException("Polar SDK PS-FTP client");
        }
        BluetoothGatt gatt = gattOf(session);
        BlePsFtpClient pftp = (BlePsFtpClient) client;
        RecordReadPriority priority = new RecordReadPriority(
                () -> gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH),
                () -> gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED),
                log);
        pftp.setProgressCallback(size -> {
            onPacket.accept(size);
            priority.packet();
        });
        return () -> {
            pftp.setProgressCallback(null);
            priority.end();
        };
    }

    private BDDeviceSessionImpl connected() throws NoSuchFieldException {
        BleDeviceSession found = find();
        if (!(found instanceof BDDeviceSessionImpl)) {
            throw new NoSuchFieldException("Polar SDK session of the connected sensor");
        }
        return (BDDeviceSessionImpl) found;
    }

    /** The connected H10's session, for {@link HeldLinkDiscovery}. */
    HeldLinkDiscovery.Services connectedServices() throws ReflectiveOperationException {
        BDDeviceSessionImpl session = connected();
        Field field = connectionField(listener.getClass());
        field.setAccessible(true);
        Object gatt = field.get(listener);
        if (gatt == null) throw new NoSuchFieldException("Polar SDK GATT operations are unset");
        ConnectionInterface operations = (ConnectionInterface) gatt;
        return new HeldLinkDiscovery.Services() {
            @Override public boolean discovered() {
                // Every H10 has the heart-rate service; a disconnect clears the mark.
                BleGattBase hr = session.fetchClient(BleHrClient.Companion.getHR_SERVICE());
                return hr != null && hr.isServiceDiscovered();
            }
            @Override public void discover() { operations.startServiceDiscovery(session); }
            @Override public void startQueuedOperations() {
                session.processNextAttributeOperation(false);
            }
            @Override public int queuedOperations() { return session.transportQueueSize(); }
            @Override public int enableMissingNotifications() {
                try {
                    return enableNeverEnabled(session, gattOf(session));
                } catch (Exception e) {   // the reflection failed, or the link has gone
                    throw new IllegalStateException(e);
                }
            }
        };
    }

    private static BluetoothGatt gattOf(BDDeviceSessionImpl session)
            throws ReflectiveOperationException {
        Method getter = gattGetter(BDDeviceSessionImpl.class);
        getter.setAccessible(true);
        BluetoothGatt gatt = (BluetoothGatt) getter.invoke(session);
        if (gatt == null) throw new NoSuchFieldException("Polar SDK GATT client is unset");
        return gatt;
    }

    private static int enableNeverEnabled(BDDeviceSessionImpl session, BluetoothGatt gatt)
            throws Exception {
        int enabled = 0;
        // setCharacteristicNotify reaches top-level services only.
        for (BluetoothGattService service : gatt.getServices()) {
            BleGattBase client = session.fetchClient(service.getUuid());
            if (client == null) continue;
            for (BluetoothGattCharacteristic characteristic : service.getCharacteristics()) {
                if (!neverEnabled(client, characteristic.getUuid(),
                        characteristic.getProperties())) {
                    continue;
                }
                session.setCharacteristicNotify(service.getUuid(), characteristic.getUuid(), true);
                enabled++;
            }
        }
        return enabled;
    }

    /**
     * Whether the SDK should have enabled this notification after discovery (its own rule: one
     * it registered, able to notify or indicate, and automatic) but no write for it ever
     * completed, so its state is still the initial -1. One that failed with an ATT error, or was
     * turned off, is left alone.
     */
    static boolean neverEnabled(BleGattBase client, UUID characteristic, int properties) {
        int canNotify = BluetoothGattCharacteristic.PROPERTY_NOTIFY
                | BluetoothGattCharacteristic.PROPERTY_INDICATE;
        if ((properties & canNotify) == 0) return false;
        AtomicInteger state = client.getNotificationAtomicInteger(characteristic); // null: unknown
        return state != null && state.get() == -1 && client.isAutomatic(characteristic);
    }

    private BleDeviceSession find() {
        for (BleDeviceSession session : listener.deviceSessions()) {
            if (address.equals(session.getAddress())) return session;
        }
        return null;
    }

    private static HeldLinkAttach.Session wrap(BleDeviceSession session) {
        return new HeldLinkAttach.Session() {
            @Override public boolean closed() {
                return session.getSessionState() == BleDeviceSession.DeviceSessionState.SESSION_CLOSED;
            }
            @Override public String model() { return session.getPolarDeviceType(); }
            @Override public void adoptName(String name) {
                session.getAdvertisementContent().processName(name);
            }
            @Override public boolean connectable() { return session.isConnectableAdvertisement(); }
            @Override public void markConnectable() {
                session.getAdvertisementContent().advertisementData.put(
                        BleUtils.AD_TYPE.GAP_ADTYPE_16BIT_COMPLETE, HR_SERVICE_16.clone());
            }
        };
    }
}
