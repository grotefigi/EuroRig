package org.eurorig.routing;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Driver-authored local restriction overrides: a missing low bridge, weight limit or truck ban
 * marked on the map becomes an immediate personal hard avoidance and can be exported as a
 * structured OpenStreetMap Note payload for optional community upload.
 */
public final class LocalRestrictionOverrides {

    /** The kind of restriction the driver reported. */
    public enum Kind { MAX_HEIGHT, MAX_WEIGHT, MAX_WIDTH, MAX_AXLE, HGV_NO, ADR_PROHIBITED }

    /** One local override entry pinned to a way or to raw coordinates. */
    public static final class Entry {
        public final String id;
        /** OSM way id; 0 when the pin is coordinate-only. */
        public final long wayId;
        public final double lat, lon;
        /** Numeric limit in metres/tonnes; 0 for boolean bans (HGV_NO, ADR_PROHIBITED). */
        public final double numericLimit;
        public final Kind kind;
        public final String note;
        public final long createdAtEpochMs;

        public Entry(String id, long wayId, double lat, double lon, double numericLimit,
                      Kind kind, String note, long createdAtEpochMs) {
            this.id = id;
            this.wayId = wayId;
            this.lat = lat;
            this.lon = lon;
            this.numericLimit = numericLimit;
            this.kind = kind;
            this.note = note == null ? "" : note;
            this.createdAtEpochMs = createdAtEpochMs;
        }

        /** Does this override hard-block the given truck right now? */
        public boolean blocks(Truck truck) {
            switch (kind) {
                case MAX_HEIGHT: return truck.height > numericLimit;
                case MAX_WEIGHT: return truck.weight > numericLimit;
                case MAX_WIDTH: return truck.width > numericLimit;
                case MAX_AXLE: return truck.axleWeight > numericLimit;
                case HGV_NO: return true; // blanket truck ban, no dimensions can satisfy it
                case ADR_PROHIBITED: return truck.hazmat;
                default: return false;
            }
        }

        /** Structured, anonymous OpenStreetMap Note text: sign type, value, coordinates, driver note. */
        public String toOsmNoteText() {
            StringBuilder sb = new StringBuilder();
            sb.append("Truck restriction reported by a local driver.\n");
            sb.append("Sign type: ").append(kind.name().replace('_', ' ')).append(".\n");
            if (numericLimit > 0) {
                String unit = kind == Kind.MAX_WEIGHT ? " tonnes" : " metres";
                sb.append("Reported limit: ").append(numericLimit).append(unit).append("\n");
            } else {
                sb.append("Reported restriction: absolute ban.\n");
            }
            sb.append(String.format("Coordinates: %.6f, %.6f%n", lat, lon));
            if (!note.isEmpty()) sb.append("Driver note: ").append(note).append("\n");
            sb.append("Please verify on the ground and update the map accordingly.");
            return sb.toString();
        }
    }

    private final List<Entry> entries = new ArrayList<>();

    /** Add an override; a blank id is replaced by a generated UUID. */
    public void add(Entry entry) {
        if (entry == null) return;
        String id = (entry.id == null || entry.id.isBlank()) ? UUID.randomUUID().toString() : entry.id;
        entries.add(new Entry(id, entry.wayId, entry.lat, entry.lon, entry.numericLimit,
                entry.kind, entry.note, entry.createdAtEpochMs));
    }

    /** Remove an override by id. */
    public void remove(String id) {
        if (id == null) return;
        entries.removeIf(e -> id.equals(e.id));
    }

    /** All overrides that hard-block the given truck right now. */
    public List<Entry> blockingFor(Truck truck) {
        List<Entry> result = new ArrayList<>();
        for (Entry e : entries) if (e.blocks(truck)) result.add(e);
        return result;
    }

    /** True when a specific way is hard-blocked for this truck by a way-pinned override. */
    public boolean isWayBlocked(long wayId, Truck truck) {
        for (Entry e : entries)
            if (e.wayId == wayId && e.blocks(truck)) return true;
        return false;
    }

    /** Serialize all overrides to TSV (header + one row per entry). */
    public String toTsv() {
        StringBuilder sb = new StringBuilder();
        sb.append("id\twayId\tlat\tlon\tnumericLimit\tkind\tnote\tcreatedAtEpochMs\n");
        for (Entry e : entries) {
            sb.append(sanitize(e.id)).append('\t')
              .append(e.wayId).append('\t')
              .append(e.lat).append('\t')
              .append(e.lon).append('\t')
              .append(e.numericLimit).append('\t')
              .append(e.kind.name()).append('\t')
              .append(sanitize(e.note)).append('\t')
              .append(e.createdAtEpochMs).append('\n');
        }
        return sb.toString();
    }

    /** Parse TSV back into overrides; malformed lines are skipped, a leading header is tolerated. */
    public static LocalRestrictionOverrides fromTsv(String tsv) {
        LocalRestrictionOverrides store = new LocalRestrictionOverrides();
        if (tsv == null || tsv.isBlank()) return store;
        String[] lines = tsv.split("\n", -1);
        for (String line : lines) {
            if (line.isBlank()) continue;
            if (line.startsWith("id\twayId\t")) continue; // header row
            String[] cols = line.split("\t", -1);
            if (cols.length < 8) continue;
            try {
                Kind kind = Kind.valueOf(cols[5].trim());
                store.entries.add(new Entry(
                        cols[0].trim(),
                        Long.parseLong(cols[1].trim()),
                        Double.parseDouble(cols[2].trim()),
                        Double.parseDouble(cols[3].trim()),
                        Double.parseDouble(cols[4].trim()),
                        kind,
                        cols[6],
                        Long.parseLong(cols[7].trim())));
            } catch (RuntimeException ignored) {
                // skip malformed row silently; persistence must never crash the app
            }
        }
        return store;
    }

    /** Tabs and newlines would corrupt TSV columns: flatten them into spaces. */
    private static String sanitize(String s) {
        if (s == null) return "";
        return s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }
}
