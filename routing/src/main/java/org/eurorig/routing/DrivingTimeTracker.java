package org.eurorig.routing;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * EC 561/2006 driving-time assistant: continuous driving, split breaks, daily limits,
 * and along-route truck parking reachable before the mandatory break.
 */
public final class DrivingTimeTracker {

    /** Maximum continuous driving before a mandatory break: 4h30. */
    public static final long MAX_CONTINUOUS_SEC = 4 * 3600 + 30 * 60; // 16,200 s
    /** Full legal break length: 45 minutes. */
    public static final long FULL_BREAK_SEC = 45 * 60; // 2,700 s
    /** First part of the legal split break: 15 minutes. */
    public static final long SPLIT_BREAK_FIRST_SEC = 15 * 60; // 900 s
    /** Second part of the legal split break: 30 minutes. */
    public static final long SPLIT_BREAK_SECOND_SEC = 30 * 60; // 1,800 s
    /** Standard daily driving limit: 9 hours. */
    public static final long DAILY_LIMIT_STD_SEC = 9 * 3600; // 32,400 s
    /** Extended daily driving limit (max 2x/week): 10 hours. */
    public static final long DAILY_LIMIT_EXT_SEC = 10 * 3600; // 36,000 s

    /** Urgency of the next mandatory break, derived from remaining continuous driving time. */
    public enum Urgency { OK, PLAN_BREAK, BREAK_SOON, BREAK_NOW }

    /** A truck parking candidate along the planned route. */
    public static final class ParkingStop {
        public final String id;
        public final String name;
        public final double routeDistanceMetres;
        public final double detourSeconds;
        public final boolean sameCarriageway;
        public final boolean hasToilets;
        public final boolean hasFuel;

        public ParkingStop(String id, String name, double routeDistanceMetres, double detourSeconds,
                            boolean sameCarriageway, boolean hasToilets, boolean hasFuel) {
            this.id = id;
            this.name = name;
            this.routeDistanceMetres = routeDistanceMetres;
            this.detourSeconds = detourSeconds;
            this.sameCarriageway = sameCarriageway;
            this.hasToilets = hasToilets;
            this.hasFuel = hasFuel;
        }
    }

    private long continuousDrivingSec = 0;
    private long dailyDrivingSec = 0;
    private boolean firstSplitTaken = false;

    /** Accumulate driven seconds: counts against both the continuous and the daily limit. */
    public void recordDrivingSeconds(long sec) {
        if (sec <= 0) return;
        continuousDrivingSec += sec;
        dailyDrivingSec += sec;
    }

    /**
     * Accumulate rest seconds, applying the EC 561/2006 break rules:
     * a full 45-minute break resets continuous driving; after a taken 15-minute split,
     * a further 30 minutes also resets it; a lone 15-minute rest marks the first split as taken.
     */
    public void recordRestSeconds(long sec) {
        if (sec <= 0) return;
        if (sec >= FULL_BREAK_SEC) {
            continuousDrivingSec = 0;
            firstSplitTaken = false;
        } else if (firstSplitTaken && sec >= SPLIT_BREAK_SECOND_SEC) {
            continuousDrivingSec = 0;
            firstSplitTaken = false;
        } else if (sec >= SPLIT_BREAK_FIRST_SEC) {
            firstSplitTaken = true;
        }
    }

    /** Seconds left before the mandatory 4h30 continuous-driving break. */
    public long remainingContinuousSec() {
        return Math.max(0, MAX_CONTINUOUS_SEC - continuousDrivingSec);
    }

    /** Seconds left before the daily driving limit is reached. */
    public long remainingDailySec() {
        return Math.max(0, DAILY_LIMIT_STD_SEC - dailyDrivingSec);
    }

    /** The binding constraint: whichever of continuous and daily runs out first. */
    public long remainingEffectiveSec() {
        return Math.min(remainingContinuousSec(), remainingDailySec());
    }

    /**
     * Metres the driver can still legally cover before the mandatory break,
     * minus a safety margin (e.g. 15 minutes) reserved for slowing down and parking.
     */
    public double reachableMetresAtSpeed(double avgSpeedKmh, double safetyMarginMinutes) {
        if (!Double.isFinite(avgSpeedKmh) || avgSpeedKmh <= 0) return 0;
        double metresPerSecond = avgSpeedKmh * 1000.0 / 3600.0;
        double usableSeconds = Math.max(0, remainingEffectiveSec() - safetyMarginMinutes * 60.0);
        return usableSeconds * metresPerSecond;
    }

    /** Urgency state for the cab HUD: OK > 45m left, PLAN_BREAK <= 45m, BREAK_SOON <= 15m, BREAK_NOW <= 0. */
    public Urgency urgency() {
        long remaining = remainingContinuousSec();
        if (remaining <= 0) return Urgency.BREAK_NOW;
        if (remaining <= SPLIT_BREAK_FIRST_SEC) return Urgency.BREAK_SOON;
        if (remaining <= FULL_BREAK_SEC) return Urgency.PLAN_BREAK;
        return Urgency.OK;
    }

    /**
     * Rank along-route truck parking candidates that are reachable before the mandatory break.
     * Keeps only same-carriageway stops within the legal reachable range, then orders by lowest
     * detour time, preferring stops closer to the optimal 60-95% band of the remaining range
     * so drivers maximize safe distance without gambling on the last minutes.
     */
    public List<ParkingStop> rankParkingBeforeBreak(List<ParkingStop> candidates,
                                                    double avgSpeedKmh, double safetyMarginMinutes) {
        List<ParkingStop> reachable = new ArrayList<>();
        if (candidates == null) return reachable;
        double rangeMetres = reachableMetresAtSpeed(avgSpeedKmh, safetyMarginMinutes);
        for (ParkingStop stop : candidates) {
            if (stop == null) continue;
            if (!stop.sameCarriageway) continue;
            if (stop.routeDistanceMetres > rangeMetres) continue;
            reachable.add(stop);
        }
        final double low = 0.60 * rangeMetres;
        final double high = 0.95 * rangeMetres;
        final double midpoint = (low + high) / 2.0;
        reachable.sort(Comparator
                .comparingDouble((ParkingStop s) -> s.detourSeconds)
                .thenComparingDouble(s -> bandDeviation(s.routeDistanceMetres, low, high))
                .thenComparingDouble(s -> Math.abs(s.routeDistanceMetres - midpoint)));
        return reachable;
    }

    /** Distance outside the optimal 60-95% band: inside the band scores 0, outside grows with distance. */
    private static double bandDeviation(double distance, double low, double high) {
        if (distance < low) return low - distance;
        if (distance > high) return distance - high;
        return 0;
    }
}
