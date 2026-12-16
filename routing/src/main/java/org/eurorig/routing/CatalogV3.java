package org.eurorig.routing;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The European Pack v3 catalog as emitted by Rust `eurorig-pack make-catalog` (`catalog_v3.json`).
 * Pure Java with zero dependencies: the JSON is parsed by a small recursive-descent parser below,
 * because `:routing` must never depend on Android's org.json.
 *
 * <p>The catalog drives one-tap country downloads in the app: {@link #installPlan} resolves the
 * ordered download list (europe-base first when missing or stale), and {@link #requiresBuildMigration}
 * tells the UI when installed packs come from a different continental build and must be replaced.
 */
public final class CatalogV3 {
    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-fA-F]{64}$");

    /** One downloadable pack (europe-base or a country region) as listed in the catalog. */
    public static final class PackEntry {
        public final String id, name, url, sha256;
        public final long sizeBytes;
        public final boolean isBase;

        public PackEntry(String id, String name, String url, String sha256, long sizeBytes, boolean isBase) {
            if (id == null || id.isBlank()) throw new IllegalArgumentException("Pack id is required");
            if (url == null || !url.startsWith("https://")) throw new IllegalArgumentException("Pack URL must be https://: " + url);
            if (sha256 == null || !SHA256_HEX.matcher(sha256).matches()) throw new IllegalArgumentException("Invalid SHA-256 for pack '" + id + "'");
            if (sizeBytes <= 0) throw new IllegalArgumentException("Pack size_bytes must be positive for '" + id + "'");
            this.id = id;
            this.name = name == null ? "" : name;
            this.url = url;
            this.sha256 = sha256;
            this.sizeBytes = sizeBytes;
            this.isBase = isBase;
        }
    }

    public final int format;
    public final String buildId, baseUrl, generatedAt;
    public final PackEntry basePack;
    public final List<PackEntry> regions;

    public CatalogV3(int format, String buildId, String baseUrl, String generatedAt, PackEntry basePack, List<PackEntry> regions) {
        if (buildId == null || buildId.isBlank()) throw new IllegalArgumentException("Catalog build_id is required");
        this.format = format;
        this.buildId = buildId;
        this.baseUrl = baseUrl == null ? "" : baseUrl;
        this.generatedAt = generatedAt == null ? "" : generatedAt;
        this.basePack = basePack;
        this.regions = List.copyOf(regions);
    }

    /** Parses and strictly validates a Rust-emitted catalog_v3.json. Russia entries are refused outright. */
    public static CatalogV3 parse(String json) {
        Object root = new JsonParser(json).parse();
        if (!(root instanceof Map)) throw new IllegalArgumentException("Catalog must be a JSON object");
        @SuppressWarnings("unchecked")
        Map<String, Object> obj = (Map<String, Object>) root;

        Object formatValue = obj.get("format");
        if (!(formatValue instanceof Number) || ((Number) formatValue).longValue() != 3L)
            throw new IllegalArgumentException("Catalog format must be 3, got: " + formatValue);

        String buildId = requireString(obj, "build_id");
        String baseUrl = obj.get("base_url") instanceof String s ? s : "";
        String generatedAt = obj.get("generated_at") instanceof String s ? s : "";

        Object baseRaw = obj.get("base_pack");
        if (!(baseRaw instanceof Map)) throw new IllegalArgumentException("Catalog must contain a base_pack object");
        PackEntry basePack = parseEntry((Map<String, Object>) baseRaw, true);

        Object regionsRaw = obj.get("regions");
        if (!(regionsRaw instanceof List)) throw new IllegalArgumentException("Catalog regions must be a JSON array");
        List<PackEntry> regions = new ArrayList<>();
        for (Object item : (List<Object>) regionsRaw) {
            if (!(item instanceof Map)) throw new IllegalArgumentException("Each catalog region must be a JSON object");
            PackEntry entry = parseEntry((Map<String, Object>) item, false);
            if ("ru".equalsIgnoreCase(entry.id) || "russia".equalsIgnoreCase(entry.name))
                throw new IllegalArgumentException("Russia is excluded from the all-Europe catalog: " + entry.id);
            regions.add(entry);
        }
        return new CatalogV3(3, buildId, baseUrl, generatedAt, basePack, regions);
    }

    /**
     * The ordered download plan for one requested region: europe-base first when it is missing or
     * carries a different continental build, then the requested country if not already installed.
     */
    public List<PackEntry> installPlan(String requestedRegionId, RegionTileIndex installed) {
        boolean baseNeeded = installed == null || !installed.hasBasePack() || !buildId.equals(installed.activeBuildId());
        if ("europe-base".equals(requestedRegionId)) {
            return baseNeeded ? List.of(basePack) : List.of();
        }
        PackEntry region = findRegion(requestedRegionId);
        List<PackEntry> plan = new ArrayList<>();
        if (baseNeeded) plan.add(basePack);
        boolean alreadyInstalled = installed != null && installed.packs().stream()
                .anyMatch(pack -> pack.id.equals(region.id) && buildId.equals(pack.buildId));
        if (!alreadyInstalled) plan.add(region);
        return plan;
    }

    /** True when at least one installed pack comes from a different continental build. */
    public boolean requiresBuildMigration(RegionTileIndex installed) {
        if (installed == null) return false;
        return installed.packs().stream().anyMatch(pack -> !buildId.equals(pack.buildId));
    }

    private PackEntry findRegion(String id) {
        for (PackEntry region : regions) if (region.id.equals(id)) return region;
        throw new IllegalArgumentException("Unknown region in catalog: " + id);
    }

    private static String requireString(Map<String, Object> obj, String key) {
        Object value = obj.get(key);
        if (!(value instanceof String s) || s.isBlank()) throw new IllegalArgumentException("Missing or empty '" + key + "'");
        return s;
    }

    private static long requirePositiveLong(Map<String, Object> obj, String key) {
        Object value = obj.get(key);
        if (!(value instanceof Number n) || n.longValue() <= 0L)
            throw new IllegalArgumentException("Missing or non-positive '" + key + "'");
        return n.longValue();
    }

    private static PackEntry parseEntry(Map<String, Object> obj, boolean isBase) {
        String id = requireString(obj, "id");
        String url = requireString(obj, "url");
        if (!url.startsWith("https://")) throw new IllegalArgumentException("Pack URL must be https://: " + url);
        String sha256 = requireString(obj, "sha256");
        if (!SHA256_HEX.matcher(sha256).matches()) throw new IllegalArgumentException("Invalid SHA-256 for pack '" + id + "'");
        long sizeBytes = requirePositiveLong(obj, "size_bytes");
        String name = obj.get("name") instanceof String s ? s : "";
        return new PackEntry(id, name, url, sha256, sizeBytes, isBase);
    }

    /** Minimal recursive-descent JSON parser: objects, arrays, strings (with escapes), numbers, booleans and null. */
    private static final class JsonParser {
        private final String src;
        private int pos;

        JsonParser(String src) { this.src = src; }

        Object parse() {
            skipWhitespace();
            Object value = parseValue();
            skipWhitespace();
            if (pos != src.length()) throw new IllegalArgumentException("Unexpected trailing content in catalog JSON at position " + pos);
            return value;
        }

        private Object parseValue() {
            if (pos >= src.length()) throw new IllegalArgumentException("Unexpected end of catalog JSON");
            char c = src.charAt(pos);
            if (c == '{') return parseObject();
            if (c == '[') return parseArray();
            if (c == '"') return parseString();
            if (c == 't' || c == 'f') return parseBoolean();
            if (c == 'n') return parseNull();
            return parseNumber();
        }

        private Map<String, Object> parseObject() {
            expect('{');
            Map<String, Object> result = new LinkedHashMap<>();
            skipWhitespace();
            if (peek() == '}') { pos++; return result; }
            while (true) {
                skipWhitespace();
                String key = parseString();
                skipWhitespace();
                expect(':');
                skipWhitespace();
                result.put(key, parseValue());
                skipWhitespace();
                char c = next();
                if (c == '}') return result;
                if (c != ',') throw new IllegalArgumentException("Expected ',' or '}' in catalog JSON at position " + (pos - 1));
            }
        }

        private List<Object> parseArray() {
            expect('[');
            List<Object> result = new ArrayList<>();
            skipWhitespace();
            if (peek() == ']') { pos++; return result; }
            while (true) {
                skipWhitespace();
                result.add(parseValue());
                skipWhitespace();
                char c = next();
                if (c == ']') return result;
                if (c != ',') throw new IllegalArgumentException("Expected ',' or ']' in catalog JSON at position " + (pos - 1));
            }
        }

        private String parseString() {
            expect('"');
            StringBuilder out = new StringBuilder();
            while (true) {
                char c = next();
                if (c == '"') return out.toString();
                if (c != '\\') { out.append(c); continue; }
                char escape = next();
                switch (escape) {
                    case '"' -> out.append('"');
                    case '\\' -> out.append('\\');
                    case '/' -> out.append('/');
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'u' -> {
                        if (pos + 4 > src.length()) throw new IllegalArgumentException("Truncated \\u escape in catalog JSON");
                        out.append((char) Integer.parseInt(src.substring(pos, pos + 4), 16));
                        pos += 4;
                    }
                    default -> throw new IllegalArgumentException("Unsupported escape '\\" + escape + "' in catalog JSON");
                }
            }
        }

        private Boolean parseBoolean() {
            if (src.startsWith("true", pos)) { pos += 4; return Boolean.TRUE; }
            if (src.startsWith("false", pos)) { pos += 5; return Boolean.FALSE; }
            throw new IllegalArgumentException("Invalid literal at position " + pos);
        }

        private Object parseNull() {
            if (src.startsWith("null", pos)) { pos += 4; return null; }
            throw new IllegalArgumentException("Invalid literal at position " + pos);
        }

        private Number parseNumber() {
            int start = pos;
            while (pos < src.length() && "-+.0123456789eE".indexOf(src.charAt(pos)) >= 0) pos++;
            if (start == pos) throw new IllegalArgumentException("Invalid number at position " + start);
            String text = src.substring(start, pos);
            try {
                return Long.parseLong(text); // integers stay exact; size_bytes and format are integers in the wire schema
            } catch (NumberFormatException notInteger) {
                try {
                    return Double.parseDouble(text);
                } catch (NumberFormatException invalid) {
                    throw new IllegalArgumentException("Invalid number '" + text + "' at position " + start);
                }
            }
        }

        private void skipWhitespace() {
            while (pos < src.length() && Character.isWhitespace(src.charAt(pos))) pos++;
        }

        private char peek() {
            if (pos >= src.length()) throw new IllegalArgumentException("Unexpected end of catalog JSON");
            return src.charAt(pos);
        }

        private char next() {
            if (pos >= src.length()) throw new IllegalArgumentException("Unexpected end of catalog JSON");
            return src.charAt(pos++);
        }

        private void expect(char expected) {
            char actual = next();
            if (actual != expected) throw new IllegalArgumentException("Expected '" + expected + "' at position " + (pos - 1) + ", got '" + actual + "'");
        }
    }
}