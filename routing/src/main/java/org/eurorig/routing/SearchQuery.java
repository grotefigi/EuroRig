package org.eurorig.routing;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java federated search logic shared by every installed region database: coordinate parsing,
 * FTS5 query sanitisation, hit model and the cross-country deduplication/ranking merger. No Android
 * dependencies so it stays unit-testable on the JVM.
 */
public final class SearchQuery {
    private SearchQuery() {}

    /** One search result from any region's `places` table, ready for ranking across countries. */
    public static final class Hit {
        public final long id;
        public final String name, label, category, country, tagsJson;
        public final double lat, lon;
        public final int rank;
        /** Lower BM25 is better; exact coordinate hits use -1000.0 so they always win. */
        public final double score;

        public Hit(long id, String name, String label, String category, String country,
                    double lat, double lon, int rank, double score, String tagsJson) {
            this.id = id;
            this.name = name == null ? "" : name;
            this.label = label == null ? "" : label;
            this.category = category == null ? "" : category;
            this.country = country == null ? "" : country;
            this.lat = lat;
            this.lon = lon;
            this.rank = rank;
            this.score = score;
            this.tagsJson = tagsJson == null ? "{}" : tagsJson;
        }

        /** "București [RO]" — the label plus a country badge when one is known. */
        public String displayTitle() {
            return country.isEmpty() ? label : label + " [" + country + "]";
        }
    }

    /**
     * Parses an exact coordinate pair: "44.4268, 26.1025", "44.4268 26.1025", "+47.4979, +19.0402".
     * Returns null for anything that is not exactly two finite numbers within strict bounds.
     */
    public static double[] parseCoordinates(String raw) {
        if (raw == null) return null;
        String cleaned = raw.trim();
        if (cleaned.isEmpty()) return null;
        String[] parts = cleaned.split("[,\\s]+");
        if (parts.length != 2) return null;
        try {
            double lat = Double.parseDouble(parts[0]);
            double lon = Double.parseDouble(parts[1]);
            if (!Double.isFinite(lat) || !Double.isFinite(lon)) return null;
            if (Math.abs(lat) > 85.0 || Math.abs(lon) > 180.0) return null;
            return new double[]{lat, lon};
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    /**
     * Turns free text into a safe FTS5 prefix query: strips every syntax character that could inject
     * operators or break the MATCH expression, keeps Unicode letters/digits (SQLite's unicode61
     * tokenizer with remove_diacritics 2 handles accents), caps at 8 tokens and suffixes each with *.
     */
    public static String toFts5Match(String raw) {
        if (raw == null) return "";
        // Punctuation becomes a token separator, never an operator: "12-A" must yield "12*" and "a*".
        String stripped = raw.replace("\"", " ").replace("*", " ").replace(":", " ")
                .replace("-", " ").replace("(", " ").replace(")", " ")
                .replace("^", " ").replace("/", " ").replace(",", " ").replace(".", " ");
        String[] tokens = stripped.split("[^\\p{L}\\p{N}]+");
        StringBuilder query = new StringBuilder();
        int count = 0;
        for (String token : tokens) {
            if (token.isEmpty()) continue;
            if (++count > 8) break;
            if (query.length() > 0) query.append(' ');
            query.append(token.toLowerCase(Locale.ROOT)).append('*');
        }
        return query.toString();
    }

    /**
     * Merges hits from several country databases: deduplicates the same place within 150 m, then
     * orders by rank (DESC), relevance score (ASC) and distance to the reference point (ASC).
     */
    public static List<Hit> mergeAndRank(List<Hit> rawHits, double refLat, double refLon, int limit) {
        if (rawHits == null || rawHits.isEmpty() || limit <= 0) return new ArrayList<>();

        // Deduplicate: same normalised name + category within 150 m is the same place seen twice.
        List<Hit> unique = new ArrayList<>();
        for (Hit hit : rawHits) {
            boolean merged = false;
            for (int i = 0; i < unique.size(); i++) {
                Hit kept = unique.get(i);
                if (!kept.name.trim().toLowerCase(Locale.ROOT).equals(hit.name.trim().toLowerCase(Locale.ROOT))
                        || !kept.category.equals(hit.category)) continue;
                double distance = Geo.distance(kept.lat, kept.lon, hit.lat, hit.lon);
                if (distance > 150.0) continue;
                // Keep the stronger record: higher rank wins, then better (lower) score, then country-specific over [EU].
                if (hit.rank > kept.rank || (hit.rank == kept.rank && (hit.score < kept.score
                        || (hit.score == kept.score && "EU".equalsIgnoreCase(kept.country) && !"EU".equalsIgnoreCase(hit.country))))) {
                    unique.set(i, hit);
                }
                merged = true;
                break;
            }
            if (!merged) unique.add(hit);
        }

        boolean useDistance = Double.isFinite(refLat) && Double.isFinite(refLon);
        unique.sort(Comparator
                .comparingInt((Hit h) -> h.rank).reversed()
                .thenComparingDouble(h -> h.score)
                .thenComparingDouble(h -> useDistance ? Geo.distance(h.lat, h.lon, refLat, refLon) : 0.0));

        List<Hit> result = new ArrayList<>();
        for (int i = 0; i < unique.size() && result.size() < limit; i++) result.add(unique.get(i));
        return result;
    }
}