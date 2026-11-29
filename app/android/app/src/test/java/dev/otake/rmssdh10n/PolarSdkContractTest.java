package dev.otake.rmssdh10n;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.bluetooth.BluetoothGattCharacteristic;
import android.content.ContextWrapper;

import com.polar.androidcommunications.api.ble.BleDeviceListener;
import com.polar.androidcommunications.api.ble.model.BleDeviceSession;
import com.polar.androidcommunications.api.ble.model.advertisement.BleAdvertisementContent;
import com.polar.androidcommunications.api.ble.model.gatt.BleGattFactory;
import com.polar.androidcommunications.api.ble.model.gatt.BleGattTxInterface;
import com.polar.androidcommunications.api.ble.model.gatt.client.BleBattClient;
import com.polar.androidcommunications.api.ble.model.gatt.client.psftp.BlePsFtpClient;
import com.polar.androidcommunications.api.ble.model.gatt.client.psftp.BlePsFtpUtils;
import com.polar.androidcommunications.common.ble.BleUtils;
import com.polar.androidcommunications.enpoints.ble.bluedroid.host.BDDeviceSessionImpl;
import com.polar.androidcommunications.enpoints.ble.bluedroid.host.connection.ConnectionHandler;
import com.polar.androidcommunications.enpoints.ble.bluedroid.host.connection.ConnectionHandlerObserver;
import com.polar.androidcommunications.enpoints.ble.bluedroid.host.connection.ConnectionInterface;
import com.polar.androidcommunications.enpoints.ble.bluedroid.host.connection.ScannerInterface;

import io.reactivex.rxjava3.schedulers.TestScheduler;

import org.junit.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/** #37, #40: the Polar BLE SDK behaviour {@link PolarSdkSessions} relies on, pinned per
 *  version. */
public class PolarSdkContractTest {
    @Test public void theApiKeepsItsDeviceListenerWhereWeTakeItFrom() throws Exception {
        Class<?> impl = Class.forName("com.polar.sdk.impl.BDBleApiImpl", false,
                getClass().getClassLoader());
        assertNotNull(PolarSdkSessions.listenerField(impl));
        assertEquals(BleDeviceSession.class,
                BleDeviceListener.class.getMethod("sessionByAddress", String.class).getReturnType());
    }

    /** Where {@link PolarSdkSessions} takes the listener's GATT operations from, for the
     *  service discovery that {@link HeldLinkDiscovery} runs. */
    @Test public void theDeviceListenerKeepsItsGattOperationsWhereWeTakeThemFrom() throws Exception {
        Class<?> impl = Class.forName(
                "com.polar.androidcommunications.enpoints.ble.bluedroid.host.BDDeviceListenerImpl",
                false, getClass().getClassLoader());
        assertTrue(BleDeviceListener.class.isAssignableFrom(impl));
        assertNotNull(PolarSdkSessions.connectionField(impl));
    }

    /** Where {@link PolarSdkSessions} takes a session's GATT client from, to ask for a faster
     *  link while an H10 record is read (#35). */
    @Test public void theSessionKeepsItsGattClientWhereTheRecordReadTakesIt() throws Exception {
        assertNotNull(PolarSdkSessions.gattGetter(BDDeviceSessionImpl.class));
    }

    /** What {@link TransferMeter} counts: the PS-FTP client passes the size of every packet it
     *  receives to the listener set on it. */
    @Test public void aPsFtpClientReportsTheSizeOfEveryPacketItReceives() {
        List<Long> sizes = new ArrayList<>();
        BlePsFtpClient client = new BlePsFtpClient(
                recording(BleGattTxInterface.class, new ArrayList<>()));
        client.setProgressCallback(sizes::add);
        client.processServiceData(BlePsFtpUtils.RFC77_PFTP_MTU_CHARACTERISTIC,
                new byte[] { 0x06, 1, 2 }, 0, true);
        client.processServiceData(BlePsFtpUtils.RFC77_PFTP_MTU_CHARACTERISTIC,
                new byte[229], 0, true);
        assertEquals(Arrays.asList(3L, 229L), sizes);
    }

    /** What {@link PolarSdkSessions#neverEnabled} relies on (#40): the SDK enables the battery
     *  level notification by itself, and its state stays at -1 until a descriptor write
     *  completes. */
    @Test public void aNotificationStaysUnsetUntilItsDescriptorWriteCompletes() {
        UUID level = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb");
        int notify = BluetoothGattCharacteristic.PROPERTY_NOTIFY;
        BleBattClient battery = new BleBattClient(
                recording(BleGattTxInterface.class, new ArrayList<>()));
        assertTrue(PolarSdkSessions.neverEnabled(battery, level, notify));
        assertFalse(PolarSdkSessions.neverEnabled(battery, level,
                BluetoothGattCharacteristic.PROPERTY_READ));

        battery.descriptorWritten(level, true, 0);
        assertFalse("enabled", PolarSdkSessions.neverEnabled(battery, level, notify));
        battery.descriptorWritten(level, true, 5);   // insufficient authentication
        assertFalse("failed: not retried", PolarSdkSessions.neverEnabled(battery, level, notify));
        battery.descriptorWritten(level, false, 0);
        assertFalse("turned off", PolarSdkSessions.neverEnabled(battery, level, notify));

        battery.reset();   // a disconnect forgets the states
        assertTrue(PolarSdkSessions.neverEnabled(battery, level, notify));
        assertFalse("not registered", PolarSdkSessions.neverEnabled(battery,
                UUID.fromString("00002a29-0000-1000-8000-00805f9b34fb"), notify));
    }

    @Test public void aSessionTellsHowManyOperationsAreQueued() throws Exception {
        assertEquals(0, closedSession().transportQueueSize());
    }

    /** A record read relies on the SDK giving up after this long without a packet; the app only
     *  caps the read as a whole (#35). */
    @Test public void theSdkWaitsAtMost90SecondsForTheNextPacket() throws Exception {
        Field timeout = BlePsFtpClient.class.getDeclaredField("PROTOCOL_TIMEOUT_SECONDS");
        timeout.setAccessible(true);
        assertEquals(90, timeout.getInt(null));
    }

    /** A name gives the model (H10 recording support is looked up by it), and also makes the
     *  session wait for an advertisement unless a 16-bit service is listed. */
    @Test public void aPolarNameGivesTheModelButNeedsAListedServiceToBeDialled() {
        BleAdvertisementContent content = new BleAdvertisementContent();
        assertEquals("", content.getPolarDeviceType());
        assertFalse(content.isNonConnectableAdvertisement());

        content.processName("Polar H10 00000000");   // synthetic device ID
        assertEquals("H10", content.getPolarDeviceType());
        assertTrue(content.isNonConnectableAdvertisement());

        content.advertisementData.put(BleUtils.AD_TYPE.GAP_ADTYPE_16BIT_COMPLETE,
                new byte[] { 0x0D, 0x18 });
        assertFalse(content.isNonConnectableAdvertisement());

        content.resetAdvertisementData();   // what a disconnect does
        assertEquals("H10", content.getPolarDeviceType());
        assertTrue(content.isNonConnectableAdvertisement());
    }

    @Test public void theUsualOrderDiscoversServicesBeforeTheSessionOpens() throws Exception {
        List<String> calls = new ArrayList<>();
        ConnectionHandler handler = connectionHandler(calls);
        BDDeviceSessionImpl session = closedSession();

        handler.connectDevice(session, true);
        handler.connectionInitialized(session);   // GattCallback's report 500 ms after the link is up

        assertTrue(calls.contains("startServiceDiscovery"));
        assertEquals(BleDeviceSession.DeviceSessionState.SESSION_OPENING, session.getSessionState());
    }

    /** The SDK defect {@link HeldLinkDiscovery} repairs: with a link the phone already holds,
     *  Android reports the negotiated MTU as soon as the app's GATT client attaches, and the SDK
     *  takes it for the end of its connect sequence. If a new SDK version fails this test, check
     *  whether the repair is still needed. */
    @Test public void anEarlyMtuReportOpensTheSessionWithoutServiceDiscovery() throws Exception {
        List<String> calls = new ArrayList<>();
        ConnectionHandler handler = connectionHandler(calls);
        BDDeviceSessionImpl session = closedSession();

        handler.connectDevice(session, true);
        handler.mtuUpdated(session);
        assertEquals(BleDeviceSession.DeviceSessionState.SESSION_OPEN, session.getSessionState());
        handler.connectionInitialized(session);   // arrives later, and is ignored

        assertFalse(calls.contains("startServiceDiscovery"));
    }

    /** A new SDK session: closed and connectable. Its only constructor is package-private. */
    private static BDDeviceSessionImpl closedSession() throws ReflectiveOperationException {
        Constructor<?> constructor = BDDeviceSessionImpl.class.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        return (BDDeviceSessionImpl) constructor.newInstance(new ContextWrapper(null), null, null,
                null, new BleGattFactory(Collections.emptySet()));
    }

    private static ConnectionHandler connectionHandler(List<String> calls) {
        return new ConnectionHandler(recording(ConnectionInterface.class, calls),
                recording(ScannerInterface.class, calls),
                recording(ConnectionHandlerObserver.class, calls), new TestScheduler());
    }

    /** An interface that records the calls made to it; boolean questions answer yes. */
    private static <T> T recording(Class<T> type, List<String> calls) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type },
                (proxy, method, args) -> {
                    calls.add(method.getName());
                    return method.getReturnType() == boolean.class ? Boolean.TRUE : null;
                }));
    }
}
