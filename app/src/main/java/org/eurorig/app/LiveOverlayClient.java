package org.eurorig.app;

import android.content.Context;
import android.util.Log;

import org.eurorig.routing.LiveOverlay;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Offline-first live-overlay client for optional EU NAP / DATEX II feeds.
 *
 * Rules baked in:
 *  - Network is OPTIONAL. Any failure (offline, timeout, bad JSON) degrades to an
 *    empty overlay; navigation itself never depends on this class.
 *  - Cache is served only while fresh (generated_at_epoch + ttl_seconds > now).
 *  - Stale or corrupt cache entries are discarded, never shown as "no closures".
 */
public final class LiveOverlayClient {

    private static final String TAG = "LiveOverlayClient";
    private static final int CONNECT_TIMEOUT_MS = 4000;
    private static final int READ_TIMEOUT_MS = 6000;
    private static final long MAX_CACHE_AGE_SECONDS = 3600;

    private final Context context;
    private final ExecutorService executor = Executors.newCachedThreadPool();

    public LiveOverlayClient(Context context) {
        this.context = context.getApplicationContext();
    }

    /** Fire-and-forget background refresh; never throws, never blocks the caller. */
    public void refreshAsync(String country, String url) {
        executor.submit(() -> {
            try {
                String body = httpGet(url);
                if (body != null && !body.isBlank()) {
                    writeCache(country, body);
                }
            } catch (Exception e) {
                Log.w(TAG, "refresh failed for " + country + ": " + e.getMessage());
            }
        });
    }

    /** Synchronous overlay load meant to be called off the main thread. Never throws. */
    public List<LiveOverlay.Closure> closuresFor(String country) {
        JSONObject bundle = loadBundle(country);
        if (bundle == null) return List.of();
        long now = System.currentTimeMillis() / 1000L;
        List<LiveOverlay.Closure> out = new ArrayList<>();
        JSONArray arr = bundle.optJSONArray("closures");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            try {
                LiveOverlay.Closure c = new LiveOverlay.Closure(
                        o.optString("id", ""),
                        o.optString("road", ""),
                        o.optString("reason", ""),
                        o.optDouble("lat", Double.NaN),
                        o.optDouble("lon", Double.NaN),
                        o.optDouble("radius_m", 0.0),
                        o.optBoolean("hgv_only", false),
                        o.optLong("expires_epoch", 0L));
                if (c.isFresh(now)) out.add(c);
            } catch (Exception ignored) {
                // corrupt entry: skip, never fabricate
            }
        }
        return out;
    }

    /** Synchronous parking load off the main thread. Never throws. */
    public List<LiveOverlay.ParkingStatus> parkingFor(String country) {
        JSONObject bundle = loadBundle(country);
        if (bundle == null) return List.of();
        long now = System.currentTimeMillis() / 1000L;
        long ttl = bundle.optLong("ttl_seconds", 1800L);
        List<LiveOverlay.ParkingStatus> out = new ArrayList<>();
        JSONArray arr = bundle.optJSONArray("parking");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            try {
                LiveOverlay.ParkingStatus p = new LiveOverlay.ParkingStatus(
                        o.optString("id", ""),
                        o.optString("name", ""),
                        o.optDouble("lat", Double.NaN),
                        o.optDouble("lon", Double.NaN),
                        o.optInt("free_spaces", -1),
                        o.optInt("total_spaces", 0),
                        o.optLong("measured_epoch", 0L));
                if (p.isFresh(now, ttl)) out.add(p);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /** Fresh cache only; returns null when missing/stale/corrupt. Never throws. */
    private JSONObject loadBundle(String country) {
        File f = cacheFile(country);
        if (!f.exists()) return null;
        try (InputStream in = new java.io.FileInputStream(f)) {
            String text = readUtf8(in);
            JSONObject bundle = new JSONObject(text);
            long generated = bundle.optLong("generated_at_epoch", 0L);
            long ttl = bundle.optLong("ttl_seconds", 1800L);
            long now = System.currentTimeMillis() / 1000L;
            if (generated <= 0 || (now - generated) > Math.min(ttl, MAX_CACHE_AGE_SECONDS)) {
                return null; // stale: treat as no data, never as "all clear"
            }
            return bundle;
        } catch (Exception e) {
            Log.w(TAG, "cache unreadable for " + country + ": " + e.getMessage());
            return null;
        }
    }

    private void writeCache(String country, String body) {
        File f = cacheFile(country);
        f.getParentFile().mkdirs();
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "cache write failed for " + country + ": " + e.getMessage());
        }
    }

    private File cacheFile(String country) {
        return new File(context.getFilesDir(), "live_overlays/" + country + ".json");
    }

    private String httpGet(String urlStr) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("Accept", "application/json, application/xml");
            int code = conn.getResponseCode();
            if (code / 100 != 2) return null;
            try (InputStream in = conn.getInputStream()) {
                return readUtf8(in);
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String readUtf8(InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        return out.toString(StandardCharsets.UTF_8.name());
    }

    /** Shut down the background pool (call from Application#onTerminate or service stop). */
    public void shutdown() {
        executor.shutdown();
        try {
            executor.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}