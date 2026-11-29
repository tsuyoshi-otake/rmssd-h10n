package dev.otake.rmssdh10n.hrv;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** Golden checks mirror src/bodystate.js self-test. */
public class BodyStateTest {
    private static final Double N = null;

    @Test
    public void walkingImmediate() {
        BodyState e = new BodyState();
        assertEquals("walking", e.update(1000, true, 60, 6, N, N, N, N, N, 1000).state);
    }

    @Test
    public void shortSpikeStaysSittingSustainedActive() {
        BodyState e = new BodyState();
        e.update(0, false, 10, 5, N, N, N, N, N, 0);
        assertEquals("sitting", e.update(1000, false, 300, 5, N, N, N, N, N, 1000).state);
        assertEquals("active", e.update(5000, false, 300, 5, N, N, N, N, N, 5000).state);
    }

    @Test
    public void reclinedStaysSitting() {
        BodyState e = new BodyState();
        e.update(0, false, 8, 50, N, N, N, N, N, 0);
        assertEquals("sitting", e.update(40000, false, 8, 50, N, N, N, N, N, 40000).state);
    }

    @Test
    public void horizontalLying() {
        BodyState e = new BodyState();
        e.update(0, false, 6, 85, N, N, N, N, N, 0);
        assertEquals("lying", e.update(60000, false, 6, 85, N, N, N, N, N, 60000).state);
    }

    @Test
    public void graceThenSettle() {
        BodyState e = new BodyState();
        e.update(0, true, 200, 5, N, N, N, N, N, 0);
        e.update(1000, false, 5, 5, N, N, N, N, N, 1000);
        assertEquals("active", e.update(20000, false, 5, 5, N, N, N, N, N, 20000).state);
        assertEquals("sitting", e.update(45000, false, 5, 5, N, N, N, N, N, 45000).state);
    }

    @Test
    public void asleepSignatureAndWake() {
        BodyState e = new BodyState();
        e.update(0, false, 5, 85, 50.0, 60.0, 0.3, 11.0, 0.6, 0);
        assertEquals("not asleep at 5min", false, "asleep".equals(e.update(300000, false, 5, 85, 50.0, 60.0, 0.3, 11.0, 0.6, 300000).state));
        assertEquals("asleep", e.update(420000, false, 5, 85, 50.0, 60.0, 0.3, 11.0, 0.6, 420000).state);
        assertEquals("walking", e.update(421000, true, 5, 85, 50.0, 60.0, 0.3, 11.0, 0.6, 421000).state);
    }

    // --- #34: nothing is said about the body without current accelerometer evidence -----

    private static final long HOUR = 3_600_000L;

    /** One tick per second over [from, to]; the accelerometer delivers when {@code sampling}. */
    private static BodyState.Result still(BodyState e, long from, long to, Long lastSample) {
        BodyState.Result r = null;
        for (long t = from; t <= to; t += 1000) {
            r = e.update(lastSample == null ? t : lastSample, false, null, null,
                    50.0, 60.0, 0.3, 11.0, 0.6, t);
        }
        return r;
    }

    @Test
    public void noAccelerometerSampleEverMeansNoBodyState() {
        BodyState e = new BodyState();
        assertNull(still(e, HOUR, HOUR + 10 * 60_000, 0L));
    }

    @Test
    public void evidenceHoldsToItsLimitAndLapsesAfterIt() {
        BodyState e = new BodyState();
        e.update(HOUR, false, 5, 5, N, N, N, N, N, HOUR);
        assertNotNull(e.update(HOUR, false, null, null, N, N, N, N, N, HOUR + 75_000));
        assertNull(e.update(HOUR, false, null, null, N, N, N, N, N, HOUR + 75_001));
    }

    @Test
    public void powerSaveGapsAndOneMissedBurstKeepReporting() {
        BodyState e = new BodyState();
        long lastSample = HOUR;
        for (long t = HOUR; t <= HOUR + 150_000; t += 1000) {
            long sinceStart = t - HOUR;
            boolean burst = sinceStart % 30_000 < 5_000;
            boolean missed = sinceStart >= 60_000 && sinceStart < 65_000;
            if (burst && !missed) lastSample = t;
            assertNotNull("lapsed at +" + sinceStart,
                    e.update(lastSample, false, null, null, N, N, N, N, N, t));
        }
    }

    @Test
    public void stillnessAndSleepStartOverAfterEvidenceReturns() {
        BodyState e = new BodyState();
        assertEquals("asleep", still(e, HOUR, HOUR + 8 * 60_000, null).state);
        long lost = HOUR + 8 * 60_000;
        assertNull(still(e, lost + 1000, lost + 5 * 60_000, lost));
        long back = lost + 5 * 60_000 + 1000;
        assertEquals("sitting", still(e, back, back + 1000, null).state);
        assertEquals("needs five still minutes again", "sitting",
                still(e, back + 2000, back + 5 * 60_000, null).state);
        assertEquals("asleep", still(e, back + 5 * 60_000 + 1000, back + 8 * 60_000, null).state);
    }
}
