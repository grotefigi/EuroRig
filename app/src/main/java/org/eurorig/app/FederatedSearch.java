package org.eurorig.app;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Log;
import org.eurorig.routing.Geo;
import org.eurorig.routing.SearchQuery;
import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;

/**
 * Federated offline search across every installed region's `search.sqlite` (Pack v3, user_version 3).
 * Each database is opened read-only and validated before use; a corrupt or outdated pack is skipped
 * with a warning instead of breaking the whole search. Results are merged by {@link SearchQuery} so
 * overlapping border cities appear once, badged with their country code.
 */
public final class FederatedSearch implements AutoCloseable {
    private static final String TAG = "FederatedSearch";
    private static final int SCHEMA_VERSION = 3;

    private final List<SQLiteDatabase> databases = new ArrayList<>();

    public FederatedSearch(List<File> searchDbFiles) {
        if (searchDbFiles == null) return;
        for (File file : searchDbFiles) {
            try {
                SQLiteDatabase database = SQLiteDatabase.openDatabase(file.getAbsolutePath(), null,
                        SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
                if (!isValid(database)) {
                    Log.w(TAG, "Skipping invalid search database: " + file.getName());
                    database.close();
                    continue;
                }
                databases.add(database);
            } catch (RuntimeException e) {
                Log.w(TAG, "Cannot open search database " + file.getName() + ": " + e.getMessage());
            }
        }
    }

    private static boolean isValid(SQLiteDatabase database) {
        try (Cursor version = database.rawQuery("PRAGMA user_version", null)) {
            if (!version.moveToFirst() || version.getInt(0) != SCHEMA_VERSION) return false;
        } catch (RuntimeException e) {
            return false;
        }
        try (Cursor tables = database.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='places_fts'", null)) {
            return tables.moveToFirst();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Searches all installed regions. Exact coordinate input short-circuits to a single hit; free
     * text becomes a safe FTS5 prefix query run against every valid database, then merged and ranked.
     */
    public List<SearchQuery.Hit> search(String rawQuery, String categoryFilter, double refLat, double refLon, int limit) {
        double[] coordinates = SearchQuery.parseCoordinates(rawQuery);
        if (coordinates != null) {
            List<SearchQuery.Hit> exact = new ArrayList<>();
            exact.add(new SearchQuery.Hit(-1, rawQuery.trim(), rawQuery.trim(), "coordinate", "",
                    coordinates[0], coordinates[1], Integer.MAX_VALUE, -1000.0, "{}"));
            return exact;
        }

        String fts = SearchQuery.toFts5Match(rawQuery);
        if (fts.isEmpty() || databases.isEmpty()) return new ArrayList<>();

        List<SearchQuery.Hit> all = new ArrayList<>();
        for (SQLiteDatabase database : databases) {
            try {
                StringBuilder sql = new StringBuilder(
                        "SELECT p.id, p.name, p.label, p.category, p.country, p.lat, p.lon, p.rank, p.tags, CAST(length(p.name) AS REAL) AS s"
                        + " FROM places_fts JOIN places p ON p.id = places_fts.docid"
                        + " WHERE places_fts MATCH ?");
                List<String> args = new ArrayList<>();
                args.add(fts);
                if (categoryFilter != null && !categoryFilter.isEmpty()) {
                    sql.append(" AND p.category = ?");
                    args.add(categoryFilter);
                }
                sql.append(" ORDER BY p.rank DESC, s ASC LIMIT ?");
                args.add(String.valueOf(Math.max(1, limit)));

                try (Cursor cursor = database.rawQuery(sql.toString(), args.toArray(new String[0]))) {
                    while (cursor.moveToNext()) {
                        all.add(new SearchQuery.Hit(cursor.getLong(0), cursor.getString(1), cursor.getString(2),
                                cursor.getString(3), cursor.getString(4), cursor.getDouble(5), cursor.getDouble(6),
                                cursor.getInt(7), cursor.getDouble(9), cursor.getString(8)));
                    }
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "FTS query failed on one database: " + e.getMessage());
            }
        }
        return SearchQuery.mergeAndRank(all, refLat, refLon, limit);
    }

    /**
     * Truck POIs within a radius of a point. Uses the `places_cat_loc` bounding-box index first,
     * then filters by exact great-circle distance and returns them nearest-first.
     */
    public List<SearchQuery.Hit> nearbyTruckPois(double lat, double lon, double radiusMetres, Set<String> categories, int limit) {
        List<SearchQuery.Hit> result = new ArrayList<>();
        if (categories == null || categories.isEmpty() || databases.isEmpty()) return result;

        double dLat = radiusMetres / 111320.0;
        double scale = Math.max(0.2, Math.cos(Math.toRadians(lat)));
        double dLon = radiusMetres / (111320.0 * scale);

        StringJoiner placeholders = new StringJoiner(", ");
        List<String> args = new ArrayList<>();
        for (String category : categories) {
            placeholders.add("?");
            args.add(category);
        }
        args.add(String.valueOf(lat - dLat));
        args.add(String.valueOf(lat + dLat));
        args.add(String.valueOf(lon - dLon));
        args.add(String.valueOf(lon + dLon));

        String sql = "SELECT p.id, p.name, p.label, p.category, p.country, p.lat, p.lon, p.rank, p.tags"
                + " FROM places p WHERE category IN (" + placeholders + ")"
                + " AND lat BETWEEN CAST(? AS REAL) AND CAST(? AS REAL)"
                + " AND lon BETWEEN CAST(? AS REAL) AND CAST(? AS REAL)";

        for (SQLiteDatabase database : databases) {
            try (Cursor cursor = database.rawQuery(sql, args.toArray(new String[0]))) {
                while (cursor.moveToNext()) {
                    double hitLat = cursor.getDouble(5), hitLon = cursor.getDouble(6);
                    if (Geo.distance(lat, lon, hitLat, hitLon) > radiusMetres) continue;
                    result.add(new SearchQuery.Hit(cursor.getLong(0), cursor.getString(1), cursor.getString(2),
                            cursor.getString(3), cursor.getString(4), hitLat, hitLon,
                            cursor.getInt(7), 0.0, cursor.getString(8)));
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "Nearby POI query failed on one database: " + e.getMessage());
            }
        }

        result.sort(Comparator.comparingInt((SearchQuery.Hit h) -> "EU".equalsIgnoreCase(h.country) ? 1 : 0)
                .thenComparingDouble(h -> Geo.distance(h.lat, h.lon, lat, lon)));
        List<SearchQuery.Hit> deduped = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (SearchQuery.Hit h : result) {
            String key = h.category + "|" + (h.name == null ? "" : h.name.trim().toLowerCase(java.util.Locale.ROOT))
                    + "|" + Math.round(h.lat * 2000.0) + "|" + Math.round(h.lon * 2000.0);
            if (seen.add(key)) deduped.add(h);
        }
        deduped.sort(Comparator.comparingDouble(h -> Geo.distance(h.lat, h.lon, lat, lon)));
        if (deduped.size() > limit) return new ArrayList<>(deduped.subList(0, Math.max(0, limit)));
        return deduped;
    }

    /**
     * Offline city/town labels for the visible map viewport, queried from every installed region's
     * `places` table. Category depth follows zoom: major cities at continental scales, towns and
     * villages plus truck infrastructure once the driver is street-level. Each database is queried
     * independently; one corrupt pack never breaks the whole overlay.
     */
    public List<SearchQuery.Hit> visiblePlaces(double south, double west, double north, double east, double zoom, int limit) {
        String categories;
        // Continental scales must still surface towns: 'city' alone is sparse across a whole viewport.
        if (zoom < 7.5) categories = "'city','town'";
        else if (zoom < 10.5) categories = "'city','town'";
        else categories = "'city','town','village','truck_parking','rest_area','truck_fuel','weighbridge','border_crossing'";
        int perDb = Math.max(1, limit);
        List<SearchQuery.Hit> all = new ArrayList<>();
        for (SQLiteDatabase database : databases) {
            try (Cursor cursor = database.rawQuery(
                    "SELECT p.id, p.name, p.label, p.category, p.country, p.lat, p.lon, p.rank, p.tags"
                    + " FROM places p WHERE category IN (" + categories + ")"
                    + " AND lat BETWEEN CAST(? AS REAL) AND CAST(? AS REAL)"
                    + " AND lon BETWEEN CAST(? AS REAL) AND CAST(? AS REAL)"
                    + " ORDER BY p.rank DESC LIMIT ?",
                    new String[]{String.valueOf(south), String.valueOf(north), String.valueOf(west), String.valueOf(east), String.valueOf(perDb)})) {
                while (cursor.moveToNext()) {
                    all.add(new SearchQuery.Hit(cursor.getLong(0), cursor.getString(1), cursor.getString(2),
                            cursor.getString(3), cursor.getString(4), cursor.getDouble(5), cursor.getDouble(6),
                            cursor.getInt(7), 0.0, cursor.getString(8)));
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "Viewport places query failed on one database: " + e.getMessage());
            }
        }
        return SearchQuery.mergeAndRank(all, (south + north) / 2, (west + east) / 2, limit);
    }

    /**
     * Truck infrastructure inside the visible map viewport: parking, fuel, rest areas, weighbridges,
     * border crossings and ferry terminals. Ordered by rank DESC and capped to `limit`.
     */
    public List<SearchQuery.Hit> visibleTruckPois(double south, double west, double north, double east, int limit) {
        if (databases.isEmpty() || limit <= 0) return new ArrayList<>();
        String categories = "'truck_parking','rest_area','truck_fuel','weighbridge','border_crossing','ferry_terminal'";
        List<SearchQuery.Hit> all = new ArrayList<>();
        for (SQLiteDatabase database : databases) {
            try (Cursor cursor = database.rawQuery(
                    "SELECT p.id, p.name, p.label, p.category, p.country, p.lat, p.lon, p.rank, p.tags"
                    + " FROM places p WHERE category IN (" + categories + ")"
                    + " AND lat BETWEEN CAST(? AS REAL) AND CAST(? AS REAL)"
                    + " AND lon BETWEEN CAST(? AS REAL) AND CAST(? AS REAL)"
                    + " ORDER BY p.rank DESC LIMIT ?",
                    new String[]{String.valueOf(south), String.valueOf(north), String.valueOf(west), String.valueOf(east), String.valueOf(limit)})) {
                while (cursor.moveToNext()) {
                    all.add(new SearchQuery.Hit(cursor.getLong(0), cursor.getString(1), cursor.getString(2),
                            cursor.getString(3), cursor.getString(4), cursor.getDouble(5), cursor.getDouble(6),
                            cursor.getInt(7), 0.0, cursor.getString(8)));
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "Viewport truck POI query failed on one database: " + e.getMessage());
            }
        }
        all.sort(Comparator.comparingInt((SearchQuery.Hit h) -> h.rank).reversed());
        if (all.size() > limit) return new ArrayList<>(all.subList(0, limit));
        return all;
    }

    @Override public void close() {
        for (SQLiteDatabase database : databases) {
            try { database.close(); } catch (RuntimeException ignored) { }
        }
        databases.clear();
    }
}