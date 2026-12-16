package org.eurorig.routing;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * State of installed Pack v3 (`.eurorig3`) packs and the shared Valhalla tile tree.
 *
 * <p>Continental routing needs several country packs at once, but their Level-1/2 tiles overlap at
 * borders. This index keeps per-tile reference counts so uninstalling one country never deletes a
 * border tile another installed country still needs, and it enforces one coherent continental
 * Valhalla `build_id` across all installed packs - mixing two builds produces inconsistent graph
 * data at the seams.
 */
public final class RegionTileIndex {
    private static final Pattern TILE = Pattern.compile("^[012]/(\\d{3}/)*\\d{3}\\.gph$");

    private final List<InstalledPack> packs = new ArrayList<>();
    private final Map<String, Integer> refs = new LinkedHashMap<>();

    /** One installed pack as persisted in `index.tsv`. */
    public static final class InstalledPack {
        public final String id, name, packKind, buildId, osmTimestamp;
        public final double south, west, north, east;
        public final List<String> tiles;

        public InstalledPack(String id, String name, String packKind, String buildId, String osmTimestamp,
                              double south, double west, double north, double east, List<String> tiles) {
            if (id == null || id.isEmpty()) throw new IllegalArgumentException("Pack id is required");
            if (!"base".equals(packKind) && !"region".equals(packKind))
                throw new IllegalArgumentException("packKind must be 'base' or 'region', got: " + packKind);
            if (buildId == null || buildId.isEmpty()) throw new IllegalArgumentException("build_id is required");
            List<String> unique = new ArrayList<>();
            if (tiles != null) {
                for (String tile : tiles) {
                    if (!isValidTilePath(tile)) throw new IllegalArgumentException("Invalid tile path: " + tile);
                    if (!unique.contains(tile)) unique.add(tile); // a pack listing a tile twice must not double-count it
                }
            }
            this.id = id;
            this.name = name == null ? "" : name;
            this.packKind = packKind;
            this.buildId = buildId;
            this.osmTimestamp = osmTimestamp == null ? "" : osmTimestamp;
            this.south = south;
            this.west = west;
            this.north = north;
            this.east = east;
            this.tiles = List.copyOf(unique);
        }
    }

    /** What uninstalling one pack would do to the shared tile tree. */
    public static final class UninstallPlan {
        public final List<String> deleteTiles;   // tiles whose refcount drops to 0
        public final List<String> keptSharedTiles; // border tiles still referenced by another installed pack

        public UninstallPlan(List<String> deleteTiles, List<String> keptSharedTiles) {
            this.deleteTiles = List.copyOf(deleteTiles);
            this.keptSharedTiles = List.copyOf(keptSharedTiles);
        }
    }

    /** A catalog region's bounding box, used to detect which countries a route still needs. */
    public static final class RegionBbox {
        public final String id, name;
        public final double south, west, north, east;

        public RegionBbox(String id, String name, double south, double west, double north, double east) {
            this.id = id;
            this.name = name;
            this.south = south;
            this.west = west;
            this.north = north;
            this.east = east;
        }

        public boolean contains(double lat, double lon) {
            return south <= lat && lat <= north && west <= lon && lon <= east;
        }
    }

    /** Strict POSIX tile path check: level 0-2, three-digit directories, `.gph` suffix only. */
    public static boolean isValidTilePath(String path) {
        if (path == null || path.isEmpty()) return false;
        if (path.contains("..") || path.startsWith("/") || path.contains("\\")) return false;
        return TILE.matcher(path).matches();
    }

    /**
     * Registers a pack. A duplicate id with the same `build_id` replaces its tile set (an upgrade);
     * anything else that conflicts on `build_id` is refused outright, because two continental builds
     * must never coexist in one shared tile tree.
     */
    public synchronized void registerPack(InstalledPack pack) {
        InstalledPack existing = findById(pack.id);
        if (existing != null) {
            if (!existing.buildId.equals(pack.buildId))
                throw new IllegalStateException("Pack build_id mismatch: '" + pack.id + "' is installed with build '"
                        + existing.buildId + "', this pack carries '" + pack.buildId + "'");
            removeRefs(existing);
            packs.remove(existing);
        } else {
            String active = activeBuildId();
            if (active != null && !active.equals(pack.buildId))
                throw new IllegalStateException("Pack build_id mismatch: installed packs use build '" + active
                        + "', this pack is '" + pack.buildId + "'");
        }
        for (String tile : pack.tiles) refs.merge(tile, 1, Integer::sum);
        packs.add(pack);
    }

    /** Computes the uninstall plan without mutating state. */
    public synchronized UninstallPlan planUninstall(String packId) {
        InstalledPack pack = requirePack(packId);
        if ("base".equals(pack.packKind)) {
            for (InstalledPack other : packs) {
                if (!other.id.equals(packId) && "region".equals(other.packKind))
                    throw new IllegalStateException("Cannot uninstall europe-base while regional packs are installed: " + other.id);
            }
        }
        List<String> delete = new ArrayList<>();
        List<String> kept = new ArrayList<>();
        for (String tile : pack.tiles) {
            int after = refs.getOrDefault(tile, 0) - 1;
            if (after <= 0) delete.add(tile);
            else kept.add(tile); // still referenced by another installed pack: never delete
        }
        return new UninstallPlan(delete, kept);
    }

    /** Commits the uninstall: removes the pack and decrements its tile references. */
    public synchronized UninstallPlan commitUninstall(String packId) {
        UninstallPlan plan = planUninstall(packId);
        InstalledPack pack = requirePack(packId);
        for (String tile : pack.tiles) {
            int current = refs.getOrDefault(tile, 0) - 1;
            if (current <= 0) refs.remove(tile);
            else refs.put(tile, current);
        }
        packs.remove(pack);
        return plan;
    }

    public synchronized int refCount(String tilePath) {
        return refs.getOrDefault(tilePath, 0);
    }

    public synchronized List<InstalledPack> packs() {
        return List.copyOf(packs);
    }

    /** The single build_id all installed packs must share; null when nothing is installed. */
    public synchronized String activeBuildId() {
        return packs.isEmpty() ? null : packs.get(0).buildId;
    }

    public synchronized boolean hasBasePack() {
        for (InstalledPack pack : packs) if ("base".equals(pack.packKind)) return true;
        return false;
    }

    /** True when any installed region pack's bbox contains the point. */
    public synchronized boolean coversPoint(double lat, double lon) {
        for (InstalledPack pack : packs) {
            if ("region".equals(pack.packKind)
                    && pack.south <= lat && lat <= pack.north && pack.west <= lon && lon <= pack.east) return true;
        }
        return false;
    }

    /** Catalog region ids needed for route points that no installed region covers. */
    public synchronized List<String> missingRegionsForPoints(List<double[]> latLonPoints, List<RegionBbox> catalogRegions) {
        List<String> missing = new ArrayList<>();
        if (latLonPoints == null || catalogRegions == null) return missing;
        for (double[] point : latLonPoints) {
            if (point == null || point.length < 2 || coversPoint(point[0], point[1])) continue;
            for (RegionBbox region : catalogRegions) {
                if (region.contains(point[0], point[1]) && !missing.contains(region.id)) missing.add(region.id);
            }
        }
        return missing;
    }

    /** Simple text persistence so `:routing` needs zero JSON dependencies. */
    public synchronized String toTsv() {
        StringBuilder out = new StringBuilder();
        String active = activeBuildId();
        out.append("BUILD\t").append(active == null ? "" : escape(active)).append('\n');
        for (InstalledPack pack : packs) {
            out.append("PACK\t").append(escape(pack.id)).append('\t').append(escape(pack.name))
                    .append('\t').append(pack.packKind).append('\t').append(escape(pack.osmTimestamp))
                    .append('\t').append(pack.south).append('\t').append(pack.west)
                    .append('\t').append(pack.north).append('\t').append(pack.east).append('\t')
                    .append(String.join(",", pack.tiles)).append('\n');
        }
        return out.toString();
    }

    public static RegionTileIndex fromTsv(String text) {
        RegionTileIndex index = new RegionTileIndex();
        if (text == null || text.isBlank()) return index;
        String activeBuild = null;
        for (String line : text.split("\n")) {
            if (line.isEmpty()) continue;
            String[] fields = line.split("\t", -1);
            if (fields.length < 2) throw new IllegalArgumentException("Malformed index line: " + line);
            if ("BUILD".equals(fields[0])) {
                activeBuild = unescape(fields[1]);
                continue;
            }
            if (!"PACK".equals(fields[0])) throw new IllegalArgumentException("Unknown index record: " + fields[0]);
            if (activeBuild == null) throw new IllegalArgumentException("Index is missing its BUILD record");
            if (fields.length < 10) throw new IllegalArgumentException("Malformed pack line: " + line);
            String[] tiles = fields[9].isEmpty() ? new String[0] : fields[9].split(",");
            index.registerPack(new InstalledPack(unescape(fields[1]), unescape(fields[2]), fields[3],
                    activeBuild, unescape(fields[4]), Double.parseDouble(fields[5]), Double.parseDouble(fields[6]),
                    Double.parseDouble(fields[7]), Double.parseDouble(fields[8]), List.of(tiles)));
        }
        return index;
    }

    private InstalledPack findById(String id) {
        for (InstalledPack pack : packs) if (pack.id.equals(id)) return pack;
        return null;
    }

    private InstalledPack requirePack(String id) {
        InstalledPack pack = findById(id);
        if (pack == null) throw new IllegalStateException("Unknown pack: " + id);
        return pack;
    }

    private void removeRefs(InstalledPack pack) {
        for (String tile : pack.tiles) {
            int current = refs.getOrDefault(tile, 0) - 1;
            if (current <= 0) refs.remove(tile);
            else refs.put(tile, current);
        }
    }

    private static String escape(String value) {
        return value.replace("\t", "\\t").replace("\n", "\\n");
    }

    private static String unescape(String value) {
        return value.replace("\\t", "\t").replace("\\n", "\n");
    }
}