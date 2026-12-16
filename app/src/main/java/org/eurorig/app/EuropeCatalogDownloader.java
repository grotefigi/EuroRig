package org.eurorig.app;

import android.content.Context;
import android.content.SharedPreferences;
import org.eurorig.routing.CatalogV3;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * Fetches the European Pack v3 catalog and downloads `.eurorig3` packs with streaming SHA-256
 * verification before anything reaches RegionStore. Redirects are followed manually up to five
 * hops so cross-host GitHub Releases CDN redirects (github.com -> objects.githubusercontent.com)
 * work, responses are capped at 2 MB for the catalog and 2 GB per pack, and progress is reported
 * in chunks of at least 256 KB so the cab UI never floods.
 */
final class EuropeCatalogDownloader {
    static final String DEFAULT_CATALOG_URL = "https://github.com/grotefigi/EuroRig/releases/download/maps-v3-2026-12-16/catalog_v3.json";
    private static final long CATALOG_CAP_BYTES = 2L * 1024 * 1024;
    private static final long PACK_CAP_BYTES = 2L * 1024 * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 30_000;
    private static final int MAX_REDIRECTS = 5;

    /** Live download progress for the cab UI: bytes received so far and the catalog's total. */
    interface ProgressListener {
        void onProgress(long bytesRead, long totalBytes);
    }

    private EuropeCatalogDownloader() {}

    /** The configured catalog URL, or the project default when nothing was saved. */
    static String catalogUrl(Context context) {
        return context.getSharedPreferences("maps", 0).getString("catalog_v3_url", DEFAULT_CATALOG_URL);
    }

    /** Saves a custom catalog URL; only https:// addresses are accepted. */
    static void setCatalogUrl(Context context, String url) {
        if (url == null || !url.trim().startsWith("https://"))
            throw new IllegalArgumentException("The catalog URL must start with https://");
        context.getSharedPreferences("maps", 0).edit().putString("catalog_v3_url", url.trim()).apply();
    }

    /** Downloads and parses catalog_v3.json, following up to five redirects across hosts. */
    static CatalogV3 fetchCatalog(String url) throws IOException {
        String current = url;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection connection = open(current, false);
            try {
                int status = connection.getResponseCode();
                if (status >= 300 && status < 400) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || location.isBlank())
                        throw new IOException("Redirect without Location header from " + current);
                    current = new URL(new URL(current), location.trim()).toString();
                    continue;
                }
                if (status != 200) throw new IOException("Catalog request failed with HTTP " + status + " from " + current);
                byte[] body = readCapped(connection.getInputStream(), CATALOG_CAP_BYTES, "catalog");
                return CatalogV3.parse(new String(body, StandardCharsets.UTF_8));
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Too many redirects (more than " + MAX_REDIRECTS + ") while fetching " + url);
    }

    /** Streams a pack to `destination`, verifies its SHA-256 exactly, and deletes the file on mismatch. */
    static void downloadAndVerify(CatalogV3.PackEntry entry, File destination, ProgressListener listener) throws IOException {
        long limit = entry.sizeBytes > 0 ? Math.min(entry.sizeBytes, PACK_CAP_BYTES) : PACK_CAP_BYTES;
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IOException("SHA-256 is unavailable on this device", unavailable);
        }
        File parent = destination.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) throw new IOException("Cannot create " + parent);
        long total = 0;
        long lastReported = -1; // the first chunk is reported immediately, later ones are throttled to >= 256 KB
        try (InputStream in = openStream(entry.url); OutputStream out = new FileOutputStream(destination)) {
            byte[] buffer = new byte[65536];
            int n;
            while ((n = in.read(buffer)) != -1) {
                total += n;
                if (total > limit) throw new IOException("Download of " + entry.id + " exceeds the size limit (" + limit + " bytes)");
                digest.update(buffer, 0, n);
                out.write(buffer, 0, n);
                if (listener != null && (lastReported < 0 || total - lastReported >= 256L * 1024)) {
                    lastReported = total;
                    listener.onProgress(total, entry.sizeBytes);
                }
            }
        }
        if (entry.sizeBytes > 0 && total != entry.sizeBytes)
            throw new IOException("Downloaded " + total + " bytes for " + entry.id + ", catalog declares " + entry.sizeBytes);
        String actual = toHex(digest.digest());
        if (!actual.equalsIgnoreCase(entry.sha256)) {
            destination.delete(); // a corrupt pack must never survive into RegionStore
            throw new IOException("SHA-256 mismatch for " + entry.id + ": expected " + entry.sha256 + ", downloaded " + actual);
        }
    }

    private static HttpURLConnection open(String url, boolean followRedirects) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setInstanceFollowRedirects(followRedirects);
        connection.setRequestProperty("User-Agent", "EuroRig/3.0");
        return connection;
    }

    private static InputStream openStream(String url) throws IOException {
        HttpURLConnection connection = open(url, true); // pack downloads may redirect to the CDN host
        try {
            int status = connection.getResponseCode();
            if (status != 200) throw new IOException("Pack download failed with HTTP " + status + " from " + url);
            return connection.getInputStream();
        } catch (IOException failure) {
            connection.disconnect();
            throw failure;
        }
    }

    private static byte[] readCapped(InputStream in, long capBytes, String label) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        int n;
        while ((n = in.read(buffer)) != -1) {
            total += n;
            if (total > capBytes) throw new IOException(label + " response exceeds the " + capBytes + " byte cap");
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    private static String toHex(byte[] bytes) {
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) hex.append(String.format(Locale.ROOT, "%02x", b & 255));
        return hex.toString();
    }
}