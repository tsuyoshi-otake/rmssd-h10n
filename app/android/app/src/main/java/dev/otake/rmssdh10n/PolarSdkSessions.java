package dev.otake.rmssdh10n;

import com.polar.androidcommunications.api.ble.BleDeviceListener;
import com.polar.androidcommunications.api.ble.model.BleDeviceSession;
import com.polar.androidcommunications.common.ble.BleUtils;
import com.polar.sdk.api.PolarBleApi;

import java.lang.reflect.Field;
import java.util.Locale;

/**
 * The Polar BLE SDK 6.16.1 side of {@link HeldLinkAttach} (#37). The SDK has no public way to
 * dial a sensor that is not advertising, so this takes its device listener by reflection; the
 * app is not minified, and {@code PolarSdkContractTest} fails if an SDK update moves it or
 * changes how a session becomes connectable.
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
        for (Class<?> c = apiClass; c != null; c = c.getSuperclass()) {
            try {
                Field field = c.getDeclaredField("listener");
                if (BleDeviceListener.class.isAssignableFrom(field.getType())) return field;
            } catch (NoSuchFieldException ignored) {}   // look in the superclass
        }
        throw new NoSuchFieldException("Polar SDK device listener");
    }

    @Override public HeldLinkAttach.Session existing() {
        for (BleDeviceSession session : listener.deviceSessions()) {
            if (address.equals(session.getAddress())) return wrap(session);
        }
        return null;
    }

    @Override public HeldLinkAttach.Session obtain() {
        return wrap(listener.sessionByAddress(address));   // find-or-create, without a scan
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
