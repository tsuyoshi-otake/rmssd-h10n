package dev.otake.rmssdh10n.hrv;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Estimates bathing periods from stored heart-rate points (#38). Over one-minute medians it
 * looks for heart rate leaving the resting level of the preceding half hour, building up
 * gradually, and falling back quickly. Exercise usually climbs much faster, and with
 * accelerometer data an episode with much walking is dropped; without it, exercise of the same
 * shape cannot be told apart. The thresholds are initial values and not validated for
 * accuracy: every result is an estimate. Link gaps are tolerated and counted; only finished
 * episodes are reported.
 */
public final class BathDetector {
    /** The resting level is the median over this long before an episode. */
    public static final long REFERENCE_MS = 30 * 60_000L;

    private static final long MINUTE_MS = 60_000L;
    private static final int REFERENCE_MINUTES = (int) (REFERENCE_MS / MINUTE_MS);
    private static final int MIN_REFERENCE_MINUTES = 10;  // observed minutes needed for it
    private static final int MIN_SAMPLES = 5;             // fewer than this: minute not observed
    private static final double ONSET_RISE = 12;          // bpm over rest, for ONSET_MINUTES
    private static final int ONSET_MINUTES = 3;
    private static final int ONSET_SPAN_MIN = 8;          // gaps may spread them this far
    private static final double REST_MARGIN = 5;          // within this of rest: at rest
    private static final int START_LOOKBACK_MIN = 10;
    private static final double MIN_PEAK_RISE = 20;
    private static final int MIN_TO_PEAK_MIN = 5;
    private static final int EARLY_MIN = 3;               // slow build-up: during these first
    private static final double EARLY_SHARE = 0.6;        // minutes, under this share of the rise
    private static final double END_SHARE = 0.5;          // ends once half the rise is lost
    private static final int CONFIRM_SPAN_MIN = 3;
    private static final double QUICK_DROP = 15;          // bpm within QUICK_DROP_MIN minutes
    private static final int QUICK_DROP_MIN = 2;
    private static final int MIN_DURATION_MIN = 8;
    private static final int MAX_DURATION_MIN = 60;
    private static final long GAP_MS = 10_000;            // longer between points: a gap
    private static final long POINT_STEP_MS = 1000;       // points are stored once a second
    private static final long MAX_HOLE_MS = 10 * 60_000L; // a longer gap ends the evidence
    private static final double MOTION_KNOWN_SHARE = 0.5; // of samples with a body state
    private static final double MOVING_SHARE = 0.3;       // walking/active share ⇒ exercise
    private static final int STEPS_PER_MIN = 20;          // as many steps ⇒ exercise

    private BathDetector() {}

    /** Stored points in time order, summarised per minute as they are added. */
    public static final class Series {
        private final List<Minute> minutes = new ArrayList<>();
        private final List<long[]> gaps = new ArrayList<>();   // {last point, next point}
        private final List<Double> hr = new ArrayList<>();     // of the minute being filled
        private Minute open;
        private long lastT = Long.MIN_VALUE;

        /** One stored point: heart rate, steps since the previous one, and the body state
         *  (null without accelerometer data). Points not after the previous one are ignored. */
        public void add(long tMs, double heartRate, int steps, String body) {
            if (tMs <= lastT || !(heartRate > 0)) return;
            if (lastT != Long.MIN_VALUE && tMs - lastT > GAP_MS) gaps.add(new long[]{ lastT, tMs });
            lastT = tMs;
            long index = Math.floorDiv(tMs, MINUTE_MS);
            if (open == null || open.index != index) {
                close();
                open = new Minute(index);
            }
            hr.add(heartRate);
            open.maxHr = Math.max(open.maxHr, heartRate);
            open.steps += Math.max(0, steps);
            if (body != null) {
                open.motionSamples++;
                if (body.equals("walking") || body.equals("active")) open.movingSamples++;
            }
        }

        /** The observed minutes, including the one being filled. */
        private List<Minute> observed() {
            List<Minute> out = new ArrayList<>(minutes);
            Minute last = summarise();
            if (last != null) out.add(last);
            return out;
        }

        private void close() {
            Minute done = summarise();
            if (done != null) minutes.add(done);
            hr.clear();
        }

        private Minute summarise() {
            if (open == null || hr.size() < MIN_SAMPLES) return null;
            open.samples = hr.size();
            open.hr = median(hr);
            return open;
        }
    }

    private static final class Minute {
        final long index;        // epoch minute
        double hr, maxHr;
        int samples, motionSamples, movingSamples, steps;
        Minute(long index) { this.index = index; }
    }

    /** An estimated bathing period. */
    public static final class Episode {
        public final long startMs, endMs;       // minute starts
        public final int restingHr, peakHr;
        public final int gapCount;
        public final long gapMs;                // time without data inside the episode
        public final boolean motionKnown;       // false: exercise cannot be ruled out

        Episode(long startMs, long endMs, int restingHr, int peakHr, int gapCount, long gapMs,
                boolean motionKnown) {
            this.startMs = startMs;
            this.endMs = endMs;
            this.restingHr = restingHr;
            this.peakHr = peakHr;
            this.gapCount = gapCount;
            this.gapMs = gapMs;
            this.motionKnown = motionKnown;
        }
    }

    public static List<Episode> detect(Series series) {
        List<Minute> m = series.observed();
        List<Episode> found = new ArrayList<>();
        int i = 0;
        while (i < m.size()) {
            Double level = restingLevel(m, i);
            if (level == null || !onset(m, i, level)) {
                i++;
                continue;
            }
            int start = riseStart(m, i, level);
            Double rest = restingLevel(m, start);   // measured before the rise, not into it
            int end = rest == null ? -1 : riseEnd(m, i, start, rest);
            Episode episode = end < 0 ? null : validate(series, m, start, end, rest);
            if (episode != null) {
                found.add(episode);
                i = end + 1;
            } else {
                i = backAtRest(m, i, level);   // one verdict per rise: skip the rest of it
            }
        }
        return found;
    }

    /** The median over the observed minutes of the REFERENCE_MS before minute {@code i},
     *  or null with too few of them. */
    private static Double restingLevel(List<Minute> m, int i) {
        List<Double> values = new ArrayList<>();
        for (int k = i - 1; k >= 0 && m.get(i).index - m.get(k).index <= REFERENCE_MINUTES; k--) {
            values.add(m.get(k).hr);
        }
        return values.size() < MIN_REFERENCE_MINUTES ? null : median(values);
    }

    private static boolean onset(List<Minute> m, int i, double rest) {
        int last = i + ONSET_MINUTES - 1;
        if (last >= m.size() || m.get(last).index - m.get(i).index >= ONSET_SPAN_MIN) return false;
        for (int k = i; k <= last; k++) {
            if (m.get(k).hr < rest + ONSET_RISE) return false;
        }
        return true;
    }

    /** The first minute after heart rate was last at rest, looking back a bounded time. */
    private static int riseStart(List<Minute> m, int i, double rest) {
        int s = i;
        while (s > 0 && m.get(s - 1).hr > rest + REST_MARGIN
                && m.get(i).index - m.get(s - 1).index <= START_LOOKBACK_MIN) {
            s--;
        }
        return s;
    }

    /** The first minute that has lost half the rise, with a quick fall somewhere since the
     *  peak (a slow ease-off during the rise does not end it), confirmed by the next one; or
     *  -1 (still going on, too long, or back at rest before a real rise). */
    private static int riseEnd(List<Minute> m, int i, int start, double rest) {
        int peakAt = start;
        for (int j = start; j < m.size(); j++) {
            Minute now = m.get(j);
            if (now.index - m.get(start).index > MAX_DURATION_MIN) return -1;
            if (now.hr > m.get(peakAt).hr) peakAt = j;
            if (j <= i) continue;
            double rise = m.get(peakAt).hr - rest;
            if (rise < MIN_PEAK_RISE) {
                if (now.hr <= rest + REST_MARGIN) return -1;
                continue;
            }
            double threshold = m.get(peakAt).hr - END_SHARE * rise;
            if (now.hr <= threshold && dropsQuickly(m, peakAt, j) && j + 1 < m.size()
                    && m.get(j + 1).index - now.index <= CONFIRM_SPAN_MIN
                    && m.get(j + 1).hr <= threshold + REST_MARGIN) {
                return j;
            }
        }
        return -1;
    }

    private static Episode validate(Series series, List<Minute> m, int start, int end, double rest) {
        Minute first = m.get(start);
        Minute last = m.get(end);
        long duration = last.index - first.index;
        if (duration < MIN_DURATION_MIN) return null;

        int peakAt = start;
        for (int k = start; k <= end; k++) {
            if (m.get(k).hr > m.get(peakAt).hr) peakAt = k;
        }
        double rise = m.get(peakAt).hr - rest;
        if (m.get(peakAt).index - first.index < MIN_TO_PEAK_MIN) return null;
        for (int k = start; k <= end && m.get(k).index - first.index < EARLY_MIN; k++) {
            if (m.get(k).hr >= rest + EARLY_SHARE * rise) return null;   // climbed too fast
        }

        long startMs = first.index * MINUTE_MS;
        long endMs = last.index * MINUTE_MS;
        int gapCount = 0;
        long gapMs = 0;
        for (long[] gap : series.gaps) {
            long from = Math.max(gap[0], startMs);
            long to = Math.min(gap[1], endMs);
            if (to <= from) continue;
            if (gap[1] - gap[0] > MAX_HOLE_MS) return null;
            gapCount++;
            gapMs += Math.max(0, to - from - POINT_STEP_MS);
        }

        double peakHr = 0;
        int samples = 0, motion = 0, moving = 0, steps = 0;
        for (int k = start; k < end; k++) {
            Minute x = m.get(k);
            peakHr = Math.max(peakHr, x.maxHr);
            samples += x.samples;
            motion += x.motionSamples;
            moving += x.movingSamples;
            steps += x.steps;
        }
        boolean motionKnown = samples > 0 && motion >= MOTION_KNOWN_SHARE * samples;
        if (motionKnown && (moving >= MOVING_SHARE * motion || steps >= STEPS_PER_MIN * duration)) {
            return null;
        }
        return new Episode(startMs, endMs, (int) Math.round(rest), (int) Math.round(peakHr),
                gapCount, gapMs, motionKnown);
    }

    private static boolean dropsQuickly(List<Minute> m, int from, int to) {
        for (int a = from; a <= to; a++) {
            for (int b = a + 1; b <= to && m.get(b).index - m.get(a).index <= QUICK_DROP_MIN; b++) {
                if (m.get(a).hr - m.get(b).hr >= QUICK_DROP) return true;
            }
        }
        return false;
    }

    /** The first minute after {@code i} back at rest (or the series end). */
    private static int backAtRest(List<Minute> m, int i, double rest) {
        int k = i + 1;
        while (k < m.size() && m.get(k).hr > rest + REST_MARGIN
                && m.get(k).index - m.get(i).index <= MAX_DURATION_MIN) {
            k++;
        }
        return k;
    }

    private static double median(List<Double> values) {
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int mid = sorted.size() / 2;
        return sorted.size() % 2 == 1 ? sorted.get(mid) : (sorted.get(mid - 1) + sorted.get(mid)) / 2;
    }
}
