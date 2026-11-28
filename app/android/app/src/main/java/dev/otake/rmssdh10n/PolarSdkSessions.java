package dev.otake.rmssdh10n;

import com.polar.androidcommunications.api.ble.BleDeviceListener;
import com.polar.androidcommunications.api.ble.model.BleDeviceSession;
import com.polar.androidcommunications.api.ble.model.gatt.BleGattBase;
import com.polar.androidcommunications.api.ble.model.gatt.client.BleHrClient;
import com.polar.androidcommunications.common.ble.BleUtils;
import com.polar.androidcommunications.enpoints.ble.bluedroid.host.BDDeviceSessionImpl;
import com.polar.androidcommunications.enpoints.ble.bluedroid.host.connection.ConnectionInterface;
import com.polar.sdk.api.PolarBleApi;

import java.lang.reflect.Field;
import java.util.Locale;

/**
 * The Polar BLE SDK 6.16.1 side of {@link HeldLinkAttach} and {@link HeldLinkDiscovery} (#37).
 * The SDK has no public way to dial a sensor that is not advertising, or to discover the
 * services of a connection it reported without them, so this takes its device listener, and
 * from the listener its GATT operations, by reflection. The app is not minified, and
 * {@code PolarSdkContractTest} fails if an SDK update moves them, changes how a session
 * becomes connectable, or no longer skips the discovery.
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

    /** The connected H10's session, for {@link HeldLinkDiscovery}. */
    HeldLinkDiscovery.Services connectedServices() throws ReflectiveOperationException {
        BleDeviceSession found = find();
        if (!(found instanceof BDDeviceSessionImpl)) {
            throw new NoSuchFieldException("Polar SDK session of the connected sensor");
        }
        BDDeviceSessionImpl session = (BDDeviceSessionImpl) found;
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
        };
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
