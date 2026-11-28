package dev.otake.rmssdh10n;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.polar.androidcommunications.api.ble.BleDeviceListener;
import com.polar.androidcommunications.api.ble.model.BleDeviceSession;
import com.polar.androidcommunications.api.ble.model.advertisement.BleAdvertisementContent;
import com.polar.androidcommunications.common.ble.BleUtils;

import org.junit.Test;

/** #37: the Polar BLE SDK behaviour {@link PolarSdkSessions} relies on, pinned per version. */
public class PolarSdkContractTest {
    @Test public void theApiKeepsItsDeviceListenerWhereWeTakeItFrom() throws Exception {
        Class<?> impl = Class.forName("com.polar.sdk.impl.BDBleApiImpl", false,
                getClass().getClassLoader());
        assertNotNull(PolarSdkSessions.listenerField(impl));
        assertEquals(BleDeviceSession.class,
                BleDeviceListener.class.getMethod("sessionByAddress", String.class).getReturnType());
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
}
