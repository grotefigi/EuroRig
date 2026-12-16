package org.eurorig.routing;

import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * One immutable, atomic snapshot of navigation state. Observers across threads read a single
 * consistent object instead of several independently-updated fields, so no torn reads are possible.
 */
public final class NavigationState {
    /** How trustworthy the current position is right now. */
    public enum Confidence { LIVE_GPS, TUNNEL_DEAD_RECKONING, APPROXIMATE, LOST, IDLE }

    public final double latitude;
    public final double longitude;
    /** Heading in degrees from true north, or NaN when unknown. */
    public final double bearingDeg;
    /** Speed in km/h; 0 when stationary or unknown. */
    public final double speedKmh;
    /** The route currently being guided, or null when no active guidance exists. */
    public final Router.Route activeRoute;
    /** Metres left on the active route; 0 when there is none. */
    public final double remainingMetres;
    /** Estimated arrival as epoch milliseconds, or 0 when unknown. */
    public final long etaEpochMillis;
    /** Country code of the current position's region, empty when unknown. */
    public final String country;
    /** True once cumulative driving time has crossed the legal limit for this load. */
    public final boolean drivingTimeExceeded;
    /** Driver-facing guidance text, empty when idle. */
    public final String guidanceText;
    /** Warnings active right now (restrictions, stale authorisation, no fresh GPS). */
    public final List<String> activeWarnings;
    public final Confidence confidence;

    private NavigationState(Builder builder) {
        latitude = builder.latitude;
        longitude = builder.longitude;
        bearingDeg = builder.bearingDeg;
        speedKmh = builder.speedKmh;
        activeRoute = builder.activeRoute;
        remainingMetres = builder.remainingMetres;
        etaEpochMillis = builder.etaEpochMillis;
        country = builder.country == null ? "" : builder.country;
        drivingTimeExceeded = builder.drivingTimeExceeded;
        guidanceText = builder.guidanceText == null ? "" : builder.guidanceText;
        activeWarnings = Collections.unmodifiableList(List.copyOf(builder.activeWarnings));
        confidence = builder.confidence;
    }

    public static Builder builder() { return new Builder(); }

    /** The default snapshot: no position, no route, idle. */
    public static NavigationState idle() { return builder().build(); }

    @Override public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof NavigationState)) return false;
        NavigationState that = (NavigationState) other;
        return Double.compare(latitude, that.latitude) == 0
            && Double.compare(longitude, that.longitude) == 0
            && Double.compare(bearingDeg, that.bearingDeg) == 0
            && Double.compare(speedKmh, that.speedKmh) == 0
            && Objects.equals(activeRoute, that.activeRoute)
            && Double.compare(remainingMetres, that.remainingMetres) == 0
            && etaEpochMillis == that.etaEpochMillis
            && country.equals(that.country)
            && drivingTimeExceeded == that.drivingTimeExceeded
            && guidanceText.equals(that.guidanceText)
            && activeWarnings.equals(that.activeWarnings)
            && confidence == that.confidence;
    }

    @Override public int hashCode() {
        return Objects.hash(latitude, longitude, bearingDeg, speedKmh, activeRoute, remainingMetres,
            etaEpochMillis, country, drivingTimeExceeded, guidanceText, activeWarnings, confidence);
    }

    @Override public String toString() {
        return "NavigationState(lat=" + latitude + ", lon=" + longitude + ", speed=" + speedKmh
            + ", remaining=" + remainingMetres + ", confidence=" + confidence + ")";
    }

    /** Fluent builder for NavigationState snapshots. */
    public static final class Builder {
        private double latitude = Double.NaN, longitude = Double.NaN;
        private double bearingDeg = Double.NaN, speedKmh = 0;
        private Router.Route activeRoute = null;
        private double remainingMetres = 0;
        private long etaEpochMillis = 0;
        private String country = "";
        private boolean drivingTimeExceeded = false;
        private String guidanceText = "";
        private List<String> activeWarnings = Collections.emptyList();
        private Confidence confidence = Confidence.IDLE;

        public Builder position(double lat, double lon) { latitude = lat; longitude = lon; return this; }
        public Builder bearing(double degreesFromTrueNorth) { bearingDeg = degreesFromTrueNorth; return this; }
        public Builder speedKmh(double value) { speedKmh = value; return this; }
        public Builder route(Router.Route active) { activeRoute = active; return this; }
        public Builder remainingMetres(double metres) { remainingMetres = metres; return this; }
        public Builder etaEpochMillis(long epochMillis) { etaEpochMillis = epochMillis; return this; }
        public Builder country(String code) { country = code; return this; }
        public Builder drivingTimeExceeded(boolean exceeded) { drivingTimeExceeded = exceeded; return this; }
        public Builder guidance(String text) { guidanceText = text; return this; }
        public Builder warnings(List<String> active) { activeWarnings = active == null ? Collections.emptyList() : active; return this; }
        public Builder confidence(Confidence level) { confidence = level; return this; }

        public NavigationState build() { return new NavigationState(this); }
    }
}