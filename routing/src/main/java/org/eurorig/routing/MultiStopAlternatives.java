package org.eurorig.routing;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/** Bounded whole-trip alternatives for ordered multi-stop journeys (0 to 10+ stops). */
public final class MultiStopAlternatives {
    public static final int MAX_TRIP_ALTERNATIVES = 3;
    public static final int MAX_CANDIDATES_PER_LEG = 2;

    private MultiStopAlternatives() {}

    public static final class LegCandidate {
        public final int legIndex;
        public final double metres, seconds, restrictedMetres;
        public final List<Long> wayIds;
        public final List<String> countryCodes;
        public final boolean auditedSafe;
        public final String warning;

        public LegCandidate(int legIndex, double metres, double seconds, double restrictedMetres,
                            List<Long> wayIds, List<String> countryCodes, boolean auditedSafe, String warning) {
            this.legIndex = legIndex;
            this.metres = metres;
            this.seconds = seconds;
            this.restrictedMetres = restrictedMetres;
            this.wayIds = wayIds == null ? List.of() : List.copyOf(wayIds);
            this.countryCodes = countryCodes == null ? List.of() : List.copyOf(countryCodes);
            this.auditedSafe = auditedSafe;
            this.warning = warning == null ? "" : warning;
        }
    }

    public static final class TripCandidate {
        public final List<LegCandidate> legs;
        public final double totalMetres, totalSeconds, totalRestrictedMetres;
        public final List<String> tollDisclosures;
        public final List<String> warnings;
        public final String signature;

        TripCandidate(List<LegCandidate> legs, double totalMetres, double totalSeconds,
                      double totalRestrictedMetres, List<String> tollDisclosures,
                      List<String> warnings, String signature) {
            this.legs = List.copyOf(legs);
            this.totalMetres = totalMetres;
            this.totalSeconds = totalSeconds;
            this.totalRestrictedMetres = totalRestrictedMetres;
            this.tollDisclosures = List.copyOf(tollDisclosures);
            this.warnings = List.copyOf(warnings);
            this.signature = signature;
        }

        public double deltaSecondsVs(TripCandidate primary) { return totalSeconds - primary.totalSeconds; }
        public double deltaMetresVs(TripCandidate primary) { return totalMetres - primary.totalMetres; }
    }

    /**
     * Selects at most {@link #MAX_TRIP_ALTERNATIVES} whole-trip alternatives.
     * Legs keep their exact input order and every stop is preserved.
     * Fails closed: any leg without a lawful (auditedSafe) candidate throws IllegalStateException.
     */
    public static List<TripCandidate> selectAlternatives(List<List<LegCandidate>> legOptions) {
        if (legOptions == null || legOptions.isEmpty()) {
            throw new IllegalStateException("No lawful route for leg 0");
        }
        List<List<LegCandidate>> safePerLeg = new ArrayList<>(legOptions.size());
        for (int i = 0; i < legOptions.size(); i++) {
            List<LegCandidate> options = legOptions.get(i);
            if (options == null) throw new IllegalStateException("No lawful route for leg " + i);
            List<LegCandidate> safe = new ArrayList<>();
            for (LegCandidate c : options) {
                if (c != null && c.auditedSafe) safe.add(c);
            }
            if (safe.isEmpty()) throw new IllegalStateException("No lawful route for leg " + i);
            safePerLeg.add(safe);
        }

        // Primary trip: best (first) auditedSafe candidate of every leg, in exact order.
        List<LegCandidate> primaryLegs = new ArrayList<>(safePerLeg.size());
        for (List<LegCandidate> safe : safePerLeg) primaryLegs.add(safe.get(0));
        TripCandidate primary = buildTrip(primaryLegs);

        LinkedHashMap<String, TripCandidate> kept = new LinkedHashMap<>();
        kept.put(primary.signature, primary);
        List<TripCandidate> secondaries = new ArrayList<>();

        // Bounded single-leg swaps: O(N) candidates instead of 2^N.
        for (int i = 0; i < safePerLeg.size(); i++) {
            LegCandidate alt = distinctSecondary(safePerLeg.get(i), primaryLegs.get(i));
            if (alt == null) continue;
            List<LegCandidate> legs = new ArrayList<>(primaryLegs);
            legs.set(i, alt);
            secondaries.add(buildTrip(legs));
        }

        // One combined all-secondary trip when at least 2 legs have distinct secondary options.
        if (safePerLeg.size() >= 2) {
            int withSecondary = 0;
            for (int i = 0; i < safePerLeg.size(); i++) {
                if (distinctSecondary(safePerLeg.get(i), primaryLegs.get(i)) != null) withSecondary++;
            }
            if (withSecondary >= 2) {
                List<LegCandidate> legs = new ArrayList<>(safePerLeg.size());
                for (int i = 0; i < safePerLeg.size(); i++) {
                    LegCandidate alt = distinctSecondary(safePerLeg.get(i), primaryLegs.get(i));
                    legs.add(alt != null ? alt : primaryLegs.get(i));
                }
                secondaries.add(buildTrip(legs));
            }
        }

        // Rank secondary candidates: restricted metres ASC, seconds ASC, metres ASC.
        List<TripCandidate> ranked = new ArrayList<>(secondaries);
        ranked.sort((a, b) -> {
            int c = Double.compare(a.totalRestrictedMetres, b.totalRestrictedMetres);
            if (c != 0) return c;
            c = Double.compare(a.totalSeconds, b.totalSeconds);
            if (c != 0) return c;
            return Double.compare(a.totalMetres, b.totalMetres);
        });

        List<TripCandidate> result = new ArrayList<>();
        result.add(primary);
        for (TripCandidate candidate : ranked) {
            if (result.size() >= MAX_TRIP_ALTERNATIVES) break;
            if (kept.containsKey(candidate.signature)) continue;
            if (isNearDuplicate(candidate, kept.values())) continue;
            kept.put(candidate.signature, candidate);
            result.add(candidate);
        }
        return List.copyOf(result);
    }

    private static LegCandidate distinctSecondary(List<LegCandidate> safeOptions, LegCandidate primaryLeg) {
        for (int i = 1; i < safeOptions.size(); i++) {
            LegCandidate candidate = safeOptions.get(i);
            if (!candidate.wayIds.equals(primaryLeg.wayIds)) return candidate;
        }
        return null;
    }

    /** Rejects candidates whose ordered way-ID set overlaps >= 99% with an already kept trip. */
    private static boolean isNearDuplicate(TripCandidate candidate, Iterable<TripCandidate> kept) {
        Set<Long> candidateWays = new HashSet<>();
        for (LegCandidate leg : candidate.legs) candidateWays.addAll(leg.wayIds);
        if (candidateWays.isEmpty()) return false;
        for (TripCandidate other : kept) {
            Set<Long> otherWays = new HashSet<>();
            for (LegCandidate leg : other.legs) otherWays.addAll(leg.wayIds);
            if (otherWays.isEmpty()) continue;
            int intersection = 0;
            for (Long w : candidateWays) if (otherWays.contains(w)) intersection++;
            int union = candidateWays.size() + otherWays.size() - intersection;
            if ((double) intersection / (double) Math.max(1, union) >= 0.99) return true;
        }
        return false;
    }

    private static TripCandidate buildTrip(List<LegCandidate> legs) {
        double metres = 0, seconds = 0, restricted = 0;
        List<String> countryCodes = new ArrayList<>();
        for (LegCandidate leg : legs) {
            metres += leg.metres;
            seconds += leg.seconds;
            restricted += leg.restrictedMetres;
            countryCodes.addAll(leg.countryCodes);
        }
        List<String> tollDisclosures = EuropeTruckRules.tollSummaryForCorridor(countryCodes);
        List<String> warnings = new ArrayList<>();
        for (LegCandidate leg : legs) {
            if (!leg.warning.isEmpty()) warnings.add("Leg " + leg.legIndex + ": " + leg.warning);
            if (leg.restrictedMetres > 0) {
                warnings.add("Leg " + leg.legIndex + ": " + (long) leg.restrictedMetres
                        + " m of restricted road segments");
            }
        }
        return new TripCandidate(legs, metres, seconds, restricted, tollDisclosures, warnings, signatureOf(legs));
    }

    /** Deterministic signature: ordered way IDs of every leg, in exact stop order. */
    private static String signatureOf(List<LegCandidate> legs) {
        StringBuilder key = new StringBuilder();
        for (LegCandidate leg : legs) {
            for (Long wayId : leg.wayIds) key.append(wayId).append(',');
            key.append('|');
        }
        return key.toString();
    }
}