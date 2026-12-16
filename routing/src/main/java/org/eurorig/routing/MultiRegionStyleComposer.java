package org.eurorig.routing;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Composes a MapLibre style JSON so every installed Pack v3 `.pmtiles` archive renders as its own
 * native `pmtiles://file://` vector source, with per-pack clones of every cartographic layer kept
 * in the template's z-order. Pure JVM: no Android classes, no external JSON library — a compact
 * recursive-descent parser and writer live in this file so the routing module stays dependency-free.
 */
public final class MultiRegionStyleComposer {

    /** One installed pack: its id (folder name) and the native pmtiles URI MapLibre reads directly. */
    public record PackSource(String packId, String pmtilesUri) {}

    private MultiRegionStyleComposer() {}

    /** Source id for a pack at position {@code index}: "omt" for the base pack, "omt-<id>" beyond it. */
    public static String sourceIdForIndex(int index, String packId) {
        return index == 0 ? "omt" : "omt-" + packId;
    }

    /**
     * Rewrites the template style so the base pack replaces the placeholder "omt" source with a
     * native pmtiles URL, every further pack gets its own "omt-<id>" source, and every layer bound
     * to "omt" is cloned per extra pack immediately after the original (z-order across borders
     * stays intact). Background layers are never duplicated. Empty or null sources leave the
     * template untouched.
     */
    public static String compose(String templateStyleJson, List<PackSource> sources) {
        if (sources == null || sources.isEmpty()) return templateStyleJson;
        Map<String, Object> style = asObject(parseJson(templateStyleJson), "style root");
        Map<String, Object> sourcesMap = asObject(style.get("sources"), "style.sources");

        PackSource base = sources.get(0);
        Map<String, Object> baseSource = new LinkedHashMap<>();
        baseSource.put("type", "vector");
        baseSource.put("url", base.pmtilesUri());
        sourcesMap.put("omt", baseSource);

        for (int k = 1; k < sources.size(); k++) {
            PackSource extra = sources.get(k);
            Map<String, Object> extraSource = new LinkedHashMap<>();
            extraSource.put("type", "vector");
            extraSource.put("url", extra.pmtilesUri());
            sourcesMap.put(sourceIdForIndex(k, extra.packId()), extraSource);
        }

        List<Object> layers = asList(style.get("layers"), "style.layers");
        List<Object> composed = new ArrayList<>(layers.size() * (sources.size()));
        for (Object item : layers) {
            Map<String, Object> layer = asObject(item, "style.layers[]");
            composed.add(layer);
            if (!"omt".equals(layer.get("source")) || "background".equals(layer.get("type"))) continue;
            String originalId = String.valueOf(layer.get("id"));
            for (int k = 1; k < sources.size(); k++) {
                PackSource extra = sources.get(k);
                Map<String, Object> clone = new LinkedHashMap<>(layer);
                clone.put("id", originalId + "__" + extra.packId());
                clone.put("source", sourceIdForIndex(k, extra.packId()));
                composed.add(clone);
            }
        }
        style.put("layers", composed);
        return writeJson(style);
    }

    /** Minimal JSON parser: objects -> LinkedHashMap, arrays -> ArrayList, numbers -> Double/Long. */
    public static Object parseJson(String json) {
        JsonReader reader = new JsonReader(json);
        Object value = reader.parseValue();
        reader.skipWhitespace();
        if (reader.hasMore()) throw new IllegalArgumentException("Trailing JSON content at index " + reader.position());
        return value;
    }

    /** Minimal JSON writer preserving insertion order and integral numbers as integers. */
    public static String writeJson(Object value) {
        StringBuilder out = new StringBuilder();
        JsonWriter.write(out, value);
        return out.toString();
    }

    private static Map<String, Object> asObject(Object value, String where) {
        if (!(value instanceof Map)) throw new IllegalArgumentException("Expected JSON object at " + where);
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) value;
        return map;
    }

    private static List<Object> asList(Object value, String where) {
        if (!(value instanceof List)) throw new IllegalArgumentException("Expected JSON array at " + where);
        @SuppressWarnings("unchecked")
        List<Object> list = (List<Object>) value;
        return list;
    }

    /** Recursive-descent JSON reader over the input string. */
    private static final class JsonReader {
        private final String input;
        private int cursor;

        JsonReader(String input) { this.input = input; }

        boolean hasMore() { return cursor < input.length(); }
        int position() { return cursor; }

        void skipWhitespace() {
            while (cursor < input.length() && Character.isWhitespace(input.charAt(cursor))) cursor++;
        }

        Object parseValue() {
            skipWhitespace();
            if (!hasMore()) throw new IllegalArgumentException("Unexpected end of JSON at index " + cursor);
            char c = input.charAt(cursor);
            switch (c) {
                case '{': return parseObject();
                case '[': return parseArray();
                case '"': return parseString();
                case 't': expectLiteral("true"); return Boolean.TRUE;
                case 'f': expectLiteral("false"); return Boolean.FALSE;
                case 'n': expectLiteral("null"); return null;
                default: return parseNumber();
            }
        }

        private void expectLiteral(String literal) {
            if (!input.startsWith(literal, cursor)) throw new IllegalArgumentException("Invalid JSON literal at index " + cursor);
            cursor += literal.length();
        }

        private Map<String, Object> parseObject() {
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (peek() == '}') { cursor++; return map; }
            while (true) {
                skipWhitespace();
                String key = parseString();
                skipWhitespace();
                expect(':');
                map.put(key, parseValue());
                skipWhitespace();
                char c = next();
                if (c == '}') return map;
                if (c != ',') throw new IllegalArgumentException("Expected ',' or '}' at index " + (cursor - 1));
            }
        }

        private List<Object> parseArray() {
            expect('[');
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (peek() == ']') { cursor++; return list; }
            while (true) {
                list.add(parseValue());
                skipWhitespace();
                char c = next();
                if (c == ']') return list;
                if (c != ',') throw new IllegalArgumentException("Expected ',' or ']' at index " + (cursor - 1));
            }
        }

        private String parseString() {
            expect('"');
            StringBuilder text = new StringBuilder();
            while (true) {
                char c = next();
                if (c == '"') return text.toString();
                if (c != '\\') { text.append(c); continue; }
                char escape = next();
                switch (escape) {
                    case '"': text.append('"'); break;
                    case '\\': text.append('\\'); break;
                    case '/': text.append('/'); break;
                    case 'b': text.append('\b'); break;
                    case 'f': text.append('\f'); break;
                    case 'n': text.append('\n'); break;
                    case 'r': text.append('\r'); break;
                    case 't': text.append('\t'); break;
                    case 'u': {
                        int code = Integer.parseInt(input.substring(cursor, cursor + 4), 16);
                        cursor += 4;
                        char parsed = (char) code;
                        if (Character.isHighSurrogate(parsed) && hasMore() && peek() == '\\' && input.charAt(cursor + 1) == 'u') {
                            cursor += 2;
                            int low = Integer.parseInt(input.substring(cursor, cursor + 4), 16);
                            cursor += 4;
                            text.append(parsed).append((char) low);
                        } else {
                            text.append(parsed);
                        }
                        break;
                    }
                    default: throw new IllegalArgumentException("Invalid escape '\\" + escape + "' at index " + (cursor - 2));
                }
            }
        }

        private Object parseNumber() {
            int start = cursor;
            while (hasMore() && "-+.eE0123456789".indexOf(input.charAt(cursor)) >= 0) cursor++;
            String token = input.substring(start, cursor);
            if (token.isEmpty()) throw new IllegalArgumentException("Invalid JSON number at index " + start);
            double value = Double.parseDouble(token);
            if (value == Math.rint(value) && Math.abs(value) < 9.0e15) return (long) value;
            return value;
        }

        private char peek() {
            if (!hasMore()) throw new IllegalArgumentException("Unexpected end of JSON at index " + cursor);
            return input.charAt(cursor);
        }

        private char next() {
            if (!hasMore()) throw new IllegalArgumentException("Unexpected end of JSON at index " + cursor);
            return input.charAt(cursor++);
        }

        private void expect(char expected) {
            char actual = next();
            if (actual != expected) throw new IllegalArgumentException("Expected '" + expected + "' but got '" + actual + "' at index " + (cursor - 1));
        }
    }

    /** Recursive-descent JSON writer emitting compact, valid JSON. */
    private static final class JsonWriter {
        static void write(StringBuilder out, Object value) {
            if (value == null) { out.append("null"); return; }
            if (value instanceof Boolean) { out.append((Boolean) value); return; }
            if (value instanceof Long) { out.append((Long) value); return; }
            if (value instanceof Double) {
                double d = (Double) value;
                if (d == Math.rint(d) && Math.abs(d) < 9.0e15) out.append((long) d);
                else out.append(d);
                return;
            }
            if (value instanceof String) { writeString(out, (String) value); return; }
            if (value instanceof Map) {
                out.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                    if (!first) out.append(',');
                    first = false;
                    writeString(out, String.valueOf(entry.getKey()));
                    out.append(':');
                    write(out, entry.getValue());
                }
                out.append('}');
                return;
            }
            if (value instanceof List) {
                out.append('[');
                boolean first = true;
                for (Object item : (List<?>) value) {
                    if (!first) out.append(',');
                    first = false;
                    write(out, item);
                }
                out.append(']');
                return;
            }
            throw new IllegalArgumentException("Unsupported JSON value type: " + value.getClass());
        }

        private static void writeString(StringBuilder out, String text) {
            out.append('"');
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                switch (c) {
                    case '"': out.append("\\\""); break;
                    case '\\': out.append("\\\\"); break;
                    case '\n': out.append("\\n"); break;
                    case '\r': out.append("\\r"); break;
                    case '\t': out.append("\\t"); break;
                    default:
                        if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                        else out.append(c);
                }
            }
            out.append('"');
        }
    }
}