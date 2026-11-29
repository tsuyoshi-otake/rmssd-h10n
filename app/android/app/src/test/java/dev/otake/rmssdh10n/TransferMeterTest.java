package dev.otake.rmssdh10n;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class TransferMeterTest {
    private long now = 1_000;
    private final List<String> lines = new ArrayList<>();
    private final TransferMeter meter = new TransferMeter(() -> now, lines::add);

    private void packetAt(long msAfterStart, int size) {
        now = 1_000 + msAfterStart;
        meter.packet(size);
    }

    @Test public void progressIsLoggedAtMostOncePerInterval() {
        packetAt(100, 20);
        packetAt(4_999, 20);
        assertEquals(Collections.emptyList(), lines);
        packetAt(5_000, 20);
        packetAt(9_999, 20);
        packetAt(10_000, 200);
        assertEquals(Arrays.asList(
                "H10 record transfer: 3 packets, 60 bytes in 5000 ms",
                "H10 record transfer: 5 packets, 280 bytes in 10000 ms"), lines);
    }

    @Test public void aStoppedTransferShowsHowLongTheLinkStayedQuiet() {
        packetAt(300, 229);
        packetAt(700, 229);
        now = 1_000 + 90_700;
        meter.finish(false);
        assertEquals("H10 record transfer failed: 2 packets, 458 bytes in 90700 ms, "
                + "longest wait 90000 ms, last packet 90000 ms before the end",
                lines.get(lines.size() - 1));
    }

    @Test public void aSlowTransferShowsItsLongestWaitAndHowItEnded() {
        packetAt(1_500, 100);
        packetAt(1_900, 100);
        now = 1_000 + 2_000;
        meter.finish(true);
        assertEquals(Collections.singletonList("H10 record transfer completed: 2 packets, "
                + "200 bytes in 2000 ms, longest wait 1500 ms, last packet 100 ms before the end"),
                lines);
    }

    @Test public void aReadWithoutAnyPacketSaysSo() {
        now = 1_000 + 60_000;
        meter.finish(false);
        assertEquals(Collections.singletonList("H10 record transfer failed: no packet in 60000 ms"),
                lines);
    }

    @Test public void nothingIsCountedOrLoggedAfterTheEnd() {
        packetAt(10, 20);
        now = 1_000 + 20;
        meter.finish(true);
        packetAt(60_000, 20);   // a packet the SDK delivers late
        meter.finish(false);
        assertEquals(1, lines.size());
    }
}
