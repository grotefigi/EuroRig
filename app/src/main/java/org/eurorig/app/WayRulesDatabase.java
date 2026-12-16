package org.eurorig.app;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import org.eurorig.routing.ContinentalRoutingPolicy;
import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Read-only audit of every installed regional {@code way_rules.sqlite} sidecar (user_version 3).
 * Border regions may carry a rule for the same shared way id: the stricter limit always wins, so
 * an audit never relaxes what another region already proved.
 */
public final class WayRulesDatabase implements AutoCloseable {
    private static final int EXPECTED_USER_VERSION = 3;
    private static final int CHUNK_SIZE = 400; // SQLite bind-parameter safety for IN (...) queries
    private final List<SQLiteDatabase> databases = new ArrayList<>();

    public WayRulesDatabase(Collection<File> files) {
        if (files == null) return;
        for (File file : files) {
            if (file == null || !file.isFile()) continue;
            SQLiteDatabase db;
            try {
                db = SQLiteDatabase.openDatabase(file.getAbsolutePath(), null,
                        SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
            } catch (RuntimeException unreadable) {
                android.util.Log.w("WayRules", "Sidecar unreadable: " + file.getAbsolutePath(), unreadable);
                continue;
            }
            // A sidecar from another schema generation must never be audited against v3 rules.
            if (db.getVersion() != EXPECTED_USER_VERSION) {
                android.util.Log.w("WayRules", "Sidecar user_version=" + db.getVersion() + ", expected 3: " + file.getName());
                try { db.close(); } catch (RuntimeException ignored) { }
                continue;
            }
            databases.add(db);
        }
    }

    /** Hard-limit rules for the requested way ids, merged across all installed regions. */
    public Map<Long, ContinentalRoutingPolicy.SidecarRule> rulesFor(Collection<Long> wayIds) {
        Map<Long, ContinentalRoutingPolicy.SidecarRule> result = new HashMap<>();
        if (databases.isEmpty() || wayIds == null || wayIds.isEmpty()) return result;
        List<Long> ids = new ArrayList<>(new LinkedHashSet<>(wayIds));
        for (int start = 0; start < ids.size(); start += CHUNK_SIZE) {
            List<Long> chunk = ids.subList(start, Math.min(start + CHUNK_SIZE, ids.size()));
            StringBuilder placeholders = new StringBuilder();
            for (int i = 0; i < chunk.size(); i++) placeholders.append(i == 0 ? "?" : ",?");
            String sql = "SELECT way_id, height, width, length, weight, axle, maxaxles, adr_tunnel,"
                    + " hazmat_mask, lez_euro, access_kind, flags, tags, source"
                    + " FROM way_rules WHERE way_id IN (" + placeholders + ")";
            String[] args = new String[chunk.size()];
            for (int i = 0; i < chunk.size(); i++) args[i] = Long.toString(chunk.get(i));
            for (SQLiteDatabase db : databases) {
                try (Cursor cursor = db.rawQuery(sql, args)) {
                    while (cursor.moveToNext()) {
                        long wayId = cursor.getLong(0);
                        ContinentalRoutingPolicy.SidecarRule rule = new ContinentalRoutingPolicy.SidecarRule(
                                wayId, cursor.getDouble(1), cursor.getDouble(2), cursor.getDouble(3),
                                cursor.getDouble(4), cursor.getDouble(5), cursor.getInt(6), cursor.getInt(7),
                                cursor.getInt(8), cursor.getInt(9), cursor.getInt(10), cursor.getInt(11),
                                cursor.getString(12), cursor.getString(13));
                        ContinentalRoutingPolicy.SidecarRule existing = result.get(wayId);
                        if (existing == null || stricter(rule, existing)) result.put(wayId, rule);
                    }
                } catch (RuntimeException corrupt) {
                    android.util.Log.w("WayRules", "Sidecar query failed", corrupt);
                }
            }
        }
        return result;
    }

    /** Stricter wins: smaller positive limits beat larger ones and "no limit" beats a stated limit. */
    private static boolean stricter(ContinentalRoutingPolicy.SidecarRule candidate,
                                    ContinentalRoutingPolicy.SidecarRule current) {
        double[] a = {candidate.height, candidate.width, candidate.length, candidate.weight, candidate.axle};
        double[] b = {current.height, current.width, current.length, current.weight, current.axle};
        for (int i = 0; i < a.length; i++) {
            double av = a[i] == 0 ? Double.POSITIVE_INFINITY : a[i];
            double bv = b[i] == 0 ? Double.POSITIVE_INFINITY : b[i];
            if (av < bv) return true;
            if (bv < av) return false;
        }
        int ca = candidate.maxAxles == 0 ? Integer.MAX_VALUE : candidate.maxAxles;
        int cb = current.maxAxles == 0 ? Integer.MAX_VALUE : current.maxAxles;
        return ca < cb;
    }

    @Override public void close() {
        for (SQLiteDatabase db : databases) {
            try { db.close(); } catch (RuntimeException ignored) { }
        }
        databases.clear();
    }
}