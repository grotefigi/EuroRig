package org.eurorig.app;

import android.content.Context;
import android.util.Log;
import org.eurorig.routing.RegionTileIndex;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Multi-region Pack v3 storage. Keeps `europe-base` plus any number of country packs installed at
 * once, extracts their Valhalla tiles into one shared `valhalla_tiles/` tree with reference counts
 * (see {@link RegionTileIndex}), verifies every payload against its manifest SHA-256, and makes
 * install/uninstall transactional so a failed download never corrupts what is already installed.
 */
public final class RegionStore {
    private static final String TAG = "RegionStore";
    private static final long RESERVE_BYTES = 200L * 1024 * 1024;
    private static final Set<String> ALLOWED_ENTRIES = Set.of(
            "manifest.json", "tiles_list.json", "routing_tiles.tar", "map.pmtiles", "search.sqlite", "way_rules.sqlite");
    private static final List<String> REQUIRED_ENTRIES = List.of(
            "manifest.json", "tiles_list.json", "routing_tiles.tar", "map.pmtiles", "search.sqlite");

    private RegionTileIndex index;
    private final File baseDir;

    public RegionStore(Context context) {
        baseDir = new File(context.getFilesDir(), "v3");
        if (!baseDir.exists() && !baseDir.mkdirs()) Log.w(TAG, "Cannot create v3 storage directory");
        index = loadIndex();
    }

    /** The shared Valhalla tile tree that `mjolnir.tile_dir` must point at. */
    public File sharedTileDir() {
        return new File(baseDir, "valhalla_tiles");
    }

    /** True when routing can start: base map installed, at least one region installed, tiles extracted. */
    public boolean isReadyForRouting() {
        if (!index.hasBasePack()) return false;
        for (RegionTileIndex.InstalledPack pack : index.packs()) {
            if ("region".equals(pack.packKind)) return sharedTileDir().isDirectory();
        }
        return false;
    }

    /** Base map first, then every installed region whose `map.pmtiles` actually exists. */
    public List<File> installedPmtilesFiles() {
        List<File> result = new ArrayList<>();
        List<RegionTileIndex.InstalledPack> packs = index.packs();
        for (RegionTileIndex.InstalledPack pack : packs) {
            if (!"base".equals(pack.packKind)) continue;
            addIfExists(result, packFile(pack.id, "map.pmtiles"));
        }
        for (RegionTileIndex.InstalledPack pack : packs) {
            if ("base".equals(pack.packKind)) continue;
            addIfExists(result, packFile(pack.id, "map.pmtiles"));
        }
        return result;
    }

    public List<File> installedSearchDbs() {
        List<File> result = new ArrayList<>();
        for (RegionTileIndex.InstalledPack pack : index.packs()) addIfExists(result, packFile(pack.id, "search.sqlite"));
        return result;
    }

    public List<File> installedWayRulesDbs() {
        List<File> result = new ArrayList<>();
        for (RegionTileIndex.InstalledPack pack : index.packs()) addIfExists(result, packFile(pack.id, "way_rules.sqlite"));
        return result;
    }

    /** Installed region packs with their manifest bounding boxes, used for tight map framing. */
    public synchronized List<RegionTileIndex.InstalledPack> installedRegionPacks() {
        List<RegionTileIndex.InstalledPack> regions = new ArrayList<>();
        for (RegionTileIndex.InstalledPack pack : index.packs()) {
            if ("region".equals(pack.packKind)) regions.add(pack);
        }
        return regions;
    }

    /** Catalog region ids needed for route points that no installed region covers. */
    public synchronized List<String> missingRegionsForPoints(List<double[]> latLonPoints, List<RegionTileIndex.RegionBbox> catalogRegions) {
        return index.missingRegionsForPoints(latLonPoints, catalogRegions);
    }

    /**
     * Streams a `.eurorig3` ZIP into a staging directory, verifies it against its manifest, extracts
     * tiles into the shared tree, registers the pack and persists the index atomically. On any
     * failure the staging area is cleaned up and already-installed packs are left untouched.
     */
    public synchronized RegionTileIndex.InstalledPack installPack(InputStream zipStream) throws IOException {
        File staging = new File(baseDir, "staging/" + UUID.randomUUID());
        if (!staging.mkdirs()) throw new IOException("Cannot create staging directory");
        Map<String, File> staged = new LinkedHashMap<>();
        Set<String> extractedTiles = new LinkedHashSet<>();
        File packDir = null;
        try {
            try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(zipStream))) {
                Set<String> seen = new HashSet<>();
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    String name = entry.getName();
                    if (entry.isDirectory() || !ALLOWED_ENTRIES.contains(name) || !seen.add(name))
                        throw new IOException("Unexpected or duplicate pack entry: " + name);
                    File out = new File(staging, name);
                    copy(zip, out, limitFor(name));
                    staged.put(name, out);
                    zip.closeEntry();
                }
            }
            for (String required : REQUIRED_ENTRIES) {
                if (!staged.containsKey(required)) throw new IOException("Pack is missing required entry: " + required);
            }

            JSONObject manifest = parseManifest(staged.get("manifest.json"));
            String buildId = require(manifest, "build_id");
            String packId = require(manifest, "id");
            if (!packId.matches("[A-Za-z0-9_-]{1,64}")) throw new IOException("Invalid pack id in manifest: " + packId);

            // Pack v3 wire-format parity with the Rust eurorig-pack ManifestV3 schema.
            try {
                int format = manifest.getInt("format");
                if (format != 3) throw new IOException("Pack format must be 3, got: " + format);
            } catch (JSONException e) {
                throw new IOException("Manifest is missing or has invalid 'format' field");
            }
            String engine = require(manifest, "engine");
            if (!"valhalla".equals(engine)) throw new IOException("Pack engine must be 'valhalla', got: " + engine);
            String nativeVersion = require(manifest, "native_version");
            if (!"0.6.3".equals(nativeVersion)) throw new IOException("Pack native_version must be '0.6.3', got: " + nativeVersion);

            // Build coherence is checked before a single tile byte touches the shared tree.
            String active = index.activeBuildId();
            if (active != null && !active.equals(buildId))
                throw new IOException("Pack build_id mismatch: installed packs use build '" + active + "', this pack is '" + buildId + "'");

            verifyChecksums(manifest, staged);
            Set<String> tiles = parseTilesList(staged.get("tiles_list.json"), buildId);

            File shared = sharedTileDir();
            if (!shared.exists() && !shared.mkdirs()) throw new IOException("Cannot create shared tile directory");
            extractTar(staged.get("routing_tiles.tar"), shared, tiles, extractedTiles);

            packDir = new File(baseDir, "packs/" + packId);
            if (!packDir.exists() && !packDir.mkdirs()) throw new IOException("Cannot create pack storage directory");
            for (Map.Entry<String, File> entry : staged.entrySet()) {
                File target = new File(packDir, entry.getKey());
                if (!entry.getValue().renameTo(target)) {
                    Files.move(entry.getValue().toPath(), target.toPath()); // cross-volume fallback
                }
            }

            double south, west, north, east;
            try {
                JSONArray bbox = manifest.optJSONArray("bbox");
                if (bbox != null) {
                    if (bbox.length() != 4) throw new IOException("Manifest 'bbox' must be a [south, west, north, east] array of length 4");
                    south = bbox.getDouble(0);
                    west = bbox.getDouble(1);
                    north = bbox.getDouble(2);
                    east = bbox.getDouble(3);
                } else {
                    // Legacy fallback only when 'bbox' is absent.
                    south = manifest.getDouble("south");
                    west = manifest.getDouble("west");
                    north = manifest.getDouble("north");
                    east = manifest.getDouble("east");
                }
            } catch (JSONException e) {
                throw new IOException("Manifest is missing or has invalid bbox coordinates", e);
            }
            RegionTileIndex.InstalledPack pack = new RegionTileIndex.InstalledPack(
                    packId, manifest.optString("name", ""), requireKind(manifest), buildId,
                    manifest.optString("osm_timestamp", ""), south, west, north, east,
                    new ArrayList<>(tiles));
            index.registerPack(pack);

            byte[] previous = readIndexBytes();
            File tmp = new File(baseDir, "index.tsv.tmp");
            try {
                Files.write(tmp.toPath(), index.toTsv().getBytes(StandardCharsets.UTF_8));
                if (!tmp.renameTo(new File(baseDir, "index.tsv"))) throw new IOException("Cannot persist pack index atomically");
            } catch (IOException e) {
                tmp.delete();
                try { index = RegionTileIndex.fromTsv(new String(previous, StandardCharsets.UTF_8)); } catch (RuntimeException ignored) { }
                throw e;
            }

            new File(packDir, "routing_tiles.tar").delete(); // the extracted tiles are all that is needed on disk
            return pack;
        } catch (IOException | RuntimeException e) {
            if (packDir != null) deleteRecursively(packDir); // never leave a half-built pack directory behind
            for (String tile : extractedTiles) {
                if (index.refCount(tile) == 0) new File(sharedTileDir(), tile).delete(); // orphaned bytes, never referenced
            }
            throw e;
        } finally {
            deleteRecursively(staging);
        }
    }

    /** Commits the uninstall: deletes only tiles no other installed pack references. */
    public synchronized RegionTileIndex.UninstallPlan uninstallPack(String packId) throws IOException {
        RegionTileIndex.UninstallPlan plan = index.commitUninstall(packId); // refuses base-while-regions-installed
        File shared = sharedTileDir();
        String canonicalShared = shared.getCanonicalPath();
        for (String tile : plan.deleteTiles) {
            File file = new File(shared, tile).getCanonicalFile();
            if (file.getPath().startsWith(canonicalShared + File.separator)) file.delete();
        }
        deleteRecursively(new File(baseDir, "packs/" + packId));

        byte[] previous = readIndexBytes();
        File tmp = new File(baseDir, "index.tsv.tmp");
        try {
            Files.write(tmp.toPath(), index.toTsv().getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(new File(baseDir, "index.tsv"))) throw new IOException("Cannot persist pack index atomically");
        } catch (IOException e) {
            tmp.delete();
            try { index = RegionTileIndex.fromTsv(new String(previous, StandardCharsets.UTF_8)); } catch (RuntimeException ignored) { }
            throw e;
        }
        return plan;
    }

    private RegionTileIndex loadIndex() {
        File file = new File(baseDir, "index.tsv");
        if (!file.isFile()) return new RegionTileIndex();
        try {
            return RegionTileIndex.fromTsv(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (IOException | IllegalArgumentException e) {
            Log.w(TAG, "Persisted index unusable, starting fresh", e);
            return new RegionTileIndex();
        }
    }

    private byte[] readIndexBytes() throws IOException {
        File file = new File(baseDir, "index.tsv");
        return file.isFile() ? Files.readAllBytes(file.toPath()) : new byte[0];
    }

    private File packFile(String packId, String name) {
        return new File(new File(baseDir, "packs/" + packId), name);
    }

    private void addIfExists(List<File> result, File file) {
        if (file.isFile()) result.add(file);
    }

    private static long limitFor(String name) {
        return switch (name) {
            case "routing_tiles.tar" -> 2L * 1024 * 1024 * 1024;
            case "map.pmtiles" -> 1500L * 1024 * 1024;
            case "search.sqlite" -> 512L * 1024 * 1024;
            case "way_rules.sqlite" -> 128L * 1024 * 1024;
            default -> 64L * 1024 * 1024; // manifest.json, tiles_list.json
        };
    }

    @android.annotation.SuppressLint("UsableSpace") // Retain a reserve without evicting any other app's caches.
    private static void copy(InputStream in, File out, long limit) throws IOException {
        byte[] buffer = new byte[65536];
        long total = 0;
        int n;
        try (OutputStream stream = new FileOutputStream(out)) {
            while ((n = in.read(buffer)) != -1) {
                total += n;
                if (total > limit) throw new IOException("Pack entry exceeds its size limit: " + out.getName());
                if (out.getParentFile().getUsableSpace() < RESERVE_BYTES) throw new IOException("Not enough free storage for this pack");
                stream.write(buffer, 0, n);
            }
        }
    }

    private static JSONObject parseManifest(File file) throws IOException {
        try {
            return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (JSONException e) {
            throw new IOException("Invalid manifest.json", e);
        }
    }

    private static String require(JSONObject json, String key) throws IOException {
        try {
            return json.getString(key);
        } catch (JSONException e) {
            throw new IOException("Manifest is missing '" + key + "'");
        }
    }

    private static String requireKind(JSONObject manifest) throws IOException {
        String kind;
        if (manifest.has("pack_kind")) {
            try {
                kind = manifest.getString("pack_kind");
            } catch (JSONException e) {
                throw new IOException("Manifest 'pack_kind' is not a string");
            }
        } else {
            // Legacy fallback only when 'pack_kind' is absent.
            kind = require(manifest, "kind");
        }
        if (!"base".equals(kind) && !"region".equals(kind)) throw new IOException("Manifest pack_kind must be 'base' or 'region', got: " + kind);
        return kind;
    }

    private static void verifyChecksums(JSONObject manifest, Map<String, File> staged) throws IOException {
        JSONObject sha = manifest.optJSONObject("sha256");
        if (sha == null) throw new IOException("Manifest has no sha256 section");
        for (Map.Entry<String, File> entry : staged.entrySet()) {
            if (entry.getKey().equals("manifest.json")) continue;
            String expected = sha.optString(entry.getKey(), "");
            if (expected.isEmpty()) continue;
            String actual = digest(entry.getValue());
            if (!actual.equalsIgnoreCase(expected)) throw new IOException("Checksum mismatch for " + entry.getKey());
        }
    }

    private static Set<String> parseTilesList(File file, String buildId) throws IOException {
        Object parsed;
        try {
            parsed = new org.json.JSONTokener(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)).nextValue();
        } catch (JSONException e) {
            throw new IOException("Invalid tiles_list.json", e);
        }
        List<String> paths;
        if (parsed instanceof JSONObject object) {
            String listedBuild = object.optString("build_id", "");
            if (!listedBuild.isEmpty() && !listedBuild.equals(buildId))
                throw new IOException("tiles_list build_id '" + listedBuild + "' does not match manifest build '" + buildId + "'");
            JSONArray tiles = object.optJSONArray("tiles");
            if (tiles == null) throw new IOException("tiles_list.json has no 'tiles' array");
            paths = toArray(tiles);
        } else if (parsed instanceof JSONArray array) {
            paths = toArray(array);
        } else {
            throw new IOException("tiles_list.json must be an array or an object with a 'tiles' array");
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String path : paths) {
            if (!RegionTileIndex.isValidTilePath(path)) throw new IOException("Invalid tile path in tiles_list.json: " + path);
            unique.add(path);
        }
        return unique;
    }

    private static List<String> toArray(JSONArray array) throws IOException {
        List<String> result = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            try {
                result.add(array.getString(i));
            } catch (JSONException e) {
                throw new IOException("tiles_list.json entry " + i + " is not a string");
            }
        }
        return result;
    }

    /** USTAR reader: validates every header checksum, extracts only listed `.gph` tiles. */
    private static void extractTar(File tar, File targetDir, Set<String> allowedTiles, Set<String> extracted) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(tar, "r")) {
            byte[] header = new byte[512];
            int entries = 0;
            while (raf.getFilePointer() + 512 <= raf.length()) {
                raf.readFully(header);
                boolean zero = true;
                for (byte b : header) if (b != 0) { zero = false; break; }
                if (zero) break; // USTAR terminator block
                if (++entries > 2000000) throw new IOException("Too many archive entries");
                long stored = octal(header, 148, 8);
                long sum = 0;
                for (int i = 0; i < 512; i++) sum += (i >= 148 && i < 156) ? 32 : header[i] & 255;
                if (stored != sum) throw new IOException("Invalid routing archive header");
                long size = octal(header, 124, 12);
                long next = raf.getFilePointer() + ((size + 511) / 512) * 512;
                if (size < 0 || next < raf.getFilePointer() || next > raf.length()) throw new IOException("Truncated routing archive");
                String name = new String(header, 0, 100, StandardCharsets.US_ASCII).split("\u0000", 2)[0];
                if (name.endsWith(".gph")) {
                    if ((header[156] != 0 && header[156] != '0')) throw new IOException("Non-file tile entry: " + name);
                    String clean = name.startsWith("./") ? name.substring(2) : name;
                    if (!RegionTileIndex.isValidTilePath(clean)) throw new IOException("Invalid graph tile entry: " + clean);
                    if (!allowedTiles.contains(clean)) throw new IOException("Tile not listed in tiles_list.json: " + clean);
                    File out = new File(targetDir, clean);
                    if (!out.getParentFile().exists() && !out.getParentFile().mkdirs()) throw new IOException("Cannot create tile directory");
                    try (OutputStream os = new FileOutputStream(out)) {
                        byte[] buffer = new byte[65536];
                        long remaining = size;
                        while (remaining > 0) {
                            int n = raf.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                            if (n <= 0) throw new IOException("Truncated tile payload: " + clean);
                            os.write(buffer, 0, n);
                            remaining -= n;
                        }
                    }
                    extracted.add(clean);
                }
                raf.seek(next);
            }
        }
    }

    private static long octal(byte[] header, int start, int length) throws IOException {
        String value = new String(header, start, length, StandardCharsets.US_ASCII).replace("\u0000", "").trim();
        if (value.isEmpty()) return 0;
        try {
            return Long.parseLong(value, 8);
        } catch (NumberFormatException e) {
            throw new IOException("Invalid archive length field");
        }
    }

    private static String digest(File file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
        byte[] buffer = new byte[65536];
        int n;
        try (InputStream in = new FileInputStream(file)) {
            while ((n = in.read(buffer)) != -1) digest.update(buffer, 0, n);
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b & 255));
        return hex.toString();
    }

    private static void deleteRecursively(File dir) {
        File[] children = dir.listFiles();
        if (children != null) for (File child : children) {
            if (child.isDirectory()) deleteRecursively(child);
            else child.delete();
        }
        dir.delete();
    }
}