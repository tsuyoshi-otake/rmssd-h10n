package dev.otake.rmssdh10n.hrv;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.IntFunction;

import org.junit.Test;

/** #38, on synthetic series only: one heart-rate value per minute, sampled once a second.
 *  Each rejected shape breaks one rule and satisfies the others. */
public class BathDetectorTest {
    private static final long MIN = 60_000L;
    private static final long T0 = 28_333_334L * MIN;   // an arbitrary whole minute

    /** A slow build-up from rest (70) to 125, a quick fall, then rest. Minute 31 is the first
     *  above rest + 5; minute 49 is the first that has lost half the rise. */
    private static List<Double> bath() {
        return join(flat(70, 30), ramp(73, 120, 15), flat(125, 3), of(105, 90, 80), flat(75, 10));
    }

    @Test public void aSlowRiseWithAQuickFallIsReported() {
        List<BathDetector.Episode> found = detect(bath());
        assertEquals(1, found.size());
        BathDetector.Episode e = found.get(0);
        assertEquals(T0 + 31 * MIN, e.startMs);
        assertEquals(T0 + 49 * MIN, e.endMs);
        assertEquals(70, e.restingHr);
        assertEquals(125, e.peakHr);
        assertEquals(0, e.gapCount);
        assertEquals(0, e.gapMs);
        assertFalse(e.motionKnown);
    }

    @Test public void thePeakIsTheHighestSampleNotTheHighestMinute() {
        BathDetector.Series s = series(bath(), second -> second == 46 * 60 + 30 ? 133.0 : null);
        assertEquals(133, BathDetector.detect(s).get(0).peakHr);
    }

    @Test public void aFastClimbLikeExerciseIsNotReported() {
        assertNone(join(flat(70, 30), of(100, 118, 120, 122, 124, 126, 128), flat(130, 12),
                of(110, 90, 80), flat(75, 10)));
    }

    @Test public void aPeakReachedWithinFiveMinutesIsNotReported() {
        assertNone(join(flat(70, 30), of(76, 82, 86, 120), flat(112, 10), of(95, 80), flat(75, 10)));
    }

    @Test public void aRiseUnderTwentyIsNotReported() {
        assertNone(join(flat(70, 30), ramp(73, 86, 10), flat(86, 5), of(70, 68), flat(70, 10)));
    }

    @Test public void aSlowRecoveryIsNotReported() {
        assertNone(join(flat(70, 30), ramp(73, 120, 15), ramp(118, 75, 30), flat(75, 10)));
    }

    @Test public void anEpisodeShorterThanEightMinutesIsNotReported() {
        assertNone(join(flat(70, 30), of(76, 80, 84, 90, 96, 102, 80, 74), flat(70, 10)));
    }

    @Test public void anEpisodeLongerThanAnHourIsNotReported() {
        assertNone(join(flat(70, 30), ramp(73, 120, 15), flat(120, 50), of(100, 88, 80),
                flat(75, 10)));
    }

    @Test public void anEpisodeStillGoingOnIsNotReported() {
        assertNone(join(flat(70, 30), ramp(73, 120, 15), flat(125, 3)));
        // Fallen, but nothing after it yet confirms the fall.
        assertNone(join(flat(70, 30), ramp(73, 120, 15), flat(125, 3), of(105, 90)));
    }

    /** Records starting just before the rise must not take the rise as the resting level. */
    @Test public void tooLittleDataBeforeTheRiseIsNotReported() {
        assertNone(bath().subList(26, bath().size()));   // 4 minutes of rest only
    }

    /** The rise may pause and ease off for a while; only a quick fall ends the episode. */
    @Test public void aSlowDipDuringTheRiseDoesNotEndIt() {
        List<Double> hr = join(flat(70, 30), of(80, 88, 96, 100, 96, 91, 87, 84, 84),
                ramp(90, 125, 12), flat(125, 3), of(105, 90, 80), flat(75, 10));
        BathDetector.Episode e = only(series(hr, null));
        assertEquals(T0 + 30 * MIN, e.startMs);
        assertEquals(T0 + 55 * MIN, e.endMs);
        assertEquals(125, e.peakHr);
    }

    @Test public void shortLinkGapsAreCounted() {
        BathDetector.Series s = series(bath(), null, hole(40 * 60 + 10, 40), hole(43 * 60, 90));
        BathDetector.Episode e = only(s);
        assertEquals(T0 + 31 * MIN, e.startMs);
        assertEquals(2, e.gapCount);
        assertEquals(130_000, e.gapMs);
    }

    @Test public void gapsWhileTheRiseStartsDoNotHideIt() {
        BathDetector.Series s = series(bath(), null, hole(31 * 60 + 20, 55), hole(33 * 60, 60),
                hole(35 * 60 + 5, 30), hole(36 * 60, 45));
        BathDetector.Episode e = only(s);
        assertEquals(T0 + 31 * MIN, e.startMs);
        assertEquals(T0 + 49 * MIN, e.endMs);
        assertEquals(4, e.gapCount);
        assertEquals(190_000, e.gapMs);
    }

    @Test public void aGapBeforeTheEpisodeIsNotCounted() {
        assertEquals(0, only(series(bath(), null, hole(10 * 60, 120))).gapCount);
    }

    @Test public void aHoleOverTenMinutesEndsTheEvidence() {
        List<Double> hr = join(flat(70, 30), ramp(73, 120, 30), flat(125, 3), of(105, 90, 80),
                flat(75, 10));
        assertEquals(1, BathDetector.detect(series(hr, null, hole(45 * 60, 9 * 60))).size());
        assertEquals(0, BathDetector.detect(series(hr, null, hole(45 * 60, 11 * 60))).size());
    }

    @Test public void muchWalkingMeansExercise() {
        assertEquals(0, BathDetector.detect(withMotion(bath(),
                second -> second % 120 < 60 ? "walking" : "sitting", 0)).size());
        assertEquals(0, BathDetector.detect(withMotion(bath(), second -> "sitting", 1)).size());
    }

    @Test public void stillnessWithAccelerometerDataIsReportedAsKnown() {
        BathDetector.Episode e = only(withMotion(bath(),
                second -> second % 600 < 60 ? "walking" : "sitting", 0));
        assertTrue(e.motionKnown);
    }

    @Test public void littleAccelerometerDataLeavesMotionUnknown() {
        BathDetector.Episode e = only(withMotion(bath(),
                second -> second % 5 == 0 ? "walking" : null, 1));
        assertFalse(e.motionKnown);
    }

    @Test public void aBriefRiseBeforeTheBathDoesNotMoveItsStart() {
        List<Double> hr = join(flat(70, 30), of(84, 84, 84, 71), flat(70, 10), bath().subList(30, 61));
        BathDetector.Episode e = only(series(hr, null));
        assertEquals(T0 + 45 * MIN, e.startMs);   // 14 minutes after the bath alone
    }

    @Test public void theStartReachesBackAtMostTenMinutes() {
        List<Double> hr = join(flat(70, 30), flat(77, 12), ramp(83, 120, 15), flat(125, 3),
                of(105, 90, 80), flat(75, 10));
        assertEquals(T0 + 32 * MIN, only(series(hr, null)).startMs);
    }

    /** Within a mildly raised stretch, one high minute is not the start of the rise. */
    @Test public void oneHighMinuteDoesNotStartTheRise() {
        List<Double> hr = join(flat(70, 30), of(84), flat(77, 12), ramp(83, 120, 15),
                flat(125, 3), of(105, 90, 80), flat(75, 10));
        assertEquals(T0 + 33 * MIN, only(series(hr, null)).startMs);
    }

    /** One low minute is not the end: the next one has to stay low too. */
    @Test public void aOneMinuteDipAtThePeakDoesNotEndIt() {
        List<Double> hr = join(flat(70, 30), ramp(73, 120, 15), flat(125, 3), of(90),
                flat(125, 4), of(105, 90, 80), flat(75, 10));
        assertEquals(T0 + 54 * MIN, only(series(hr, null)).endMs);
    }

    @Test public void twoSeparateEpisodesAreBothReported() {
        List<Double> hr = join(bath(), flat(70, 60), bath().subList(30, 61));
        List<BathDetector.Episode> found = BathDetector.detect(series(hr, null));
        assertEquals(2, found.size());
        assertEquals(T0 + 31 * MIN, found.get(0).startMs);
        assertEquals(T0 + (61 + 60 + 1) * MIN, found.get(1).startMs);
    }

    @Test public void pointsOutOfOrderAreIgnored() {
        BathDetector.Series s = new BathDetector.Series();
        List<Double> hr = bath();
        for (int second = 0; second < hr.size() * 60; second++) {
            if (second == 40 * 60 + 30) {   // a minute of old points arrives again mid-episode
                for (int old = 0; old < 60; old++) s.add(T0 + (300 + old) * 1000L, 200, 0, null);
            }
            s.add(T0 + second * 1000L, hr.get(second / 60), 0, null);
        }
        BathDetector.Episode e = only(s);
        assertEquals(125, e.peakHr);
        assertEquals(0, e.gapCount);
    }

    // --- synthetic series ----------------------------------------------------

    private static List<Double> flat(double bpm, int minutes) {
        return Collections.nCopies(minutes, bpm);
    }

    /** {@code minutes} values from {@code from} to {@code to}, evenly spaced. */
    private static List<Double> ramp(double from, double to, int minutes) {
        List<Double> out = new ArrayList<>();
        for (int k = 0; k < minutes; k++) out.add(from + (to - from) * k / (minutes - 1));
        return out;
    }

    private static List<Double> of(double... bpm) {
        List<Double> out = new ArrayList<>();
        for (double v : bpm) out.add(v);
        return out;
    }

    @SafeVarargs private static List<Double> join(List<Double>... parts) {
        List<Double> out = new ArrayList<>();
        for (List<Double> p : parts) out.addAll(p);
        return out;
    }

    /** {from second, length in seconds} without points. */
    private static long[] hole(long from, long seconds) { return new long[]{ from, seconds }; }

    private static boolean inHole(long second, long[]... holes) {
        for (long[] h : holes) if (second >= h[0] && second < h[0] + h[1]) return true;
        return false;
    }

    /** One point a second; {@code override} may replace a second's heart rate. */
    private static BathDetector.Series series(List<Double> perMinute, IntFunction<Double> override,
                                              long[]... holes) {
        BathDetector.Series s = new BathDetector.Series();
        for (int second = 0; second < perMinute.size() * 60; second++) {
            if (inHole(second, holes)) continue;
            Double special = override != null ? override.apply(second) : null;
            s.add(T0 + second * 1000L, special != null ? special : perMinute.get(second / 60), 0, null);
        }
        return s;
    }

    private static BathDetector.Series withMotion(List<Double> perMinute, IntFunction<String> body,
                                                  int stepsPerSecond) {
        BathDetector.Series s = new BathDetector.Series();
        for (int second = 0; second < perMinute.size() * 60; second++) {
            s.add(T0 + second * 1000L, perMinute.get(second / 60), stepsPerSecond, body.apply(second));
        }
        return s;
    }

    private static List<BathDetector.Episode> detect(List<Double> perMinute) {
        return BathDetector.detect(series(perMinute, null));
    }

    private static BathDetector.Episode only(BathDetector.Series s) {
        List<BathDetector.Episode> found = BathDetector.detect(s);
        assertEquals(1, found.size());
        return found.get(0);
    }

    private static void assertNone(List<Double> perMinute) {
        assertEquals(0, detect(perMinute).size());
    }
}
