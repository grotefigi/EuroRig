package org.eurorig.routing;

import java.time.DayOfWeek;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Pure-Java cab HUD presentation engine: maneuver guidance, speed vs legal truck limits, active bans and border notices. */
public final class CabHudState {

    public static final class Snapshot {
        public final String primaryManeuver, roadShield, exitNumber, towardCity;
        public final double distanceToManeuverMetres;
        public final int currentSpeedKmh, legalTruckSpeedKmh;
        public final boolean overspeedWarning;
        public final String countryCode, tollSystem, activeBanWarning, nextBorderNotice;
        public final List<String> laneHints;
        public final double remainingMetres, remainingSeconds;

        Snapshot(String primaryManeuver, String roadShield, String exitNumber, String towardCity,
                 double distanceToManeuverMetres, int currentSpeedKmh, int legalTruckSpeedKmh, boolean overspeedWarning,
                 String countryCode, String tollSystem, String activeBanWarning, String nextBorderNotice,
                 List<String> laneHints, double remainingMetres, double remainingSeconds) {
            this.primaryManeuver = primaryManeuver;
            this.roadShield = roadShield;
            this.exitNumber = exitNumber;
            this.towardCity = towardCity;
            this.distanceToManeuverMetres = distanceToManeuverMetres;
            this.currentSpeedKmh = currentSpeedKmh;
            this.legalTruckSpeedKmh = legalTruckSpeedKmh;
            this.overspeedWarning = overspeedWarning;
            this.countryCode = countryCode;
            this.tollSystem = tollSystem;
            this.activeBanWarning = activeBanWarning;
            this.nextBorderNotice = nextBorderNotice;
            this.laneHints = laneHints;
            this.remainingMetres = remainingMetres;
            this.remainingSeconds = remainingSeconds;
        }
    }

    private CabHudState() {}

    /** Builds one cab HUD snapshot. The effective speed limit never exceeds the legal HGV limit, even when the mapped car limit is higher. */
    public static Snapshot build(String primaryManeuver, String roadShield, String exitNumber, String towardCity,
                                 double distanceToManeuverMetres, int currentSpeedKmh, int mappedRoadSpeedKmh,
                                 String countryCode, String nextCountryCode,
                                 EuropeTruckRules.RoadClass roadClass, DayOfWeek day, int hourOfDay, Truck truck,
                                 List<String> laneHints, double remainingMetres, double remainingSeconds) {
        EuropeTruckRules.Evaluation eval = EuropeTruckRules.evaluate(countryCode, roadClass, day, hourOfDay, truck);
        int effectiveSpeedLimit;
        if (eval != null) {
            effectiveSpeedLimit = mappedRoadSpeedKmh > 0
                    ? Math.min(mappedRoadSpeedKmh, eval.legalSpeedLimitKmh)
                    : eval.legalSpeedLimitKmh;
        } else {
            effectiveSpeedLimit = mappedRoadSpeedKmh > 0 ? mappedRoadSpeedKmh : 0;
        }
        boolean overspeedWarning = effectiveSpeedLimit > 0 && currentSpeedKmh > effectiveSpeedLimit + 3;

        String activeBanWarning = "";
        if (eval != null && !eval.activeBans.isEmpty()) {
            List<String> parts = new ArrayList<>();
            for (EuropeTruckRules.BanWindow ban : eval.activeBans) parts.add(ban.description);
            activeBanWarning = "Active driving ban now: " + String.join("; ", parts);
        }

        String tollSystem = eval != null ? eval.tollDisclosure : "";

        String nextBorderNotice = "";
        if (nextCountryCode != null && !nextCountryCode.equals(countryCode)) {
            EuropeTruckRules.CountryRule next = EuropeTruckRules.forCountry(nextCountryCode);
            nextBorderNotice = next != null ? "Crossing into " + next.countryName : "Border crossing ahead";
        }

        List<String> hints = laneHints == null ? List.of() : List.copyOf(laneHints);
        return new Snapshot(primaryManeuver, roadShield, exitNumber, towardCity, distanceToManeuverMetres,
                currentSpeedKmh, effectiveSpeedLimit, overspeedWarning, countryCode, tollSystem,
                activeBanWarning, nextBorderNotice, hints, remainingMetres, remainingSeconds);
    }

    /** One-line active-truck summary for the cab HUD chip: weight, height and emission class. */
    public static String truckSummary(Truck truck) {
        if (truck == null) return "";
        String weight = truck.weight == Math.floor(truck.weight)
                ? String.valueOf((int) truck.weight)
                : String.format(Locale.ROOT, "%.1f", truck.weight);
        String euro = truck.euroClass == Truck.EURO_UNKNOWN ? "Euro ?" : "Euro " + truck.euroClass;
        return weight + "t · " + String.format(Locale.ROOT, "%.1fm", truck.height) + " · " + euro;
    }

    /** Clean cab-readable distance: "250 m", "1.4 km", "42 km". */
    public static String formatDistance(double metres) {
        if (!Double.isFinite(metres) || metres < 0) return "0 m";
        if (metres < 1000) return Math.round(metres) + " m";
        double km = metres / 1000.0;
        if (km < 10) return String.format(java.util.Locale.ROOT, "%.1f km", km);
        return Math.round(km) + " km";
    }
}