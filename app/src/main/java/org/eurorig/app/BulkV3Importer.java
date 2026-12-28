package org.eurorig.app;

import android.content.Context;
import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/**
 * Validated, low-overhead USB bulk importer for full-Europe Pack v3 trees placed in the
 * app-private external directory {@code v3-import/}. Each tar chunk is SHA-256 verified against
 * {@code bulk_manifest.json}, streamed directly into native internal {@code files/v3/}, and
 * deleted immediately after extraction so peak extra disk usage stays under a single chunk size.
 * {@code index.tsv} is committed atomically only after every chunk succeeds.
 */
final class BulkV3Importer {
    private static final String TAG = "EuroRigImport";

    interface StatusListener {
        void onStatus(String message);
    }

    private BulkV3Importer() {}

    static boolean importIfPresent(Context context, StatusListener listener) {
        File extRoot = context.getExternalFilesDir(null);
        if (extRoot == null) return false;
        File importDir = new File(extRoot, "v3-import");
        File manifestFile = new File(importDir, "bulk_manifest.json");
        if (!manifestFile.isFile()) return false;

        File v3Root = new File(context.getFilesDir(), "v3");
        if (!v3Root.exists() && !v3Root.mkdirs()) {
            Log.e(TAG, "Cannot create " + v3Root);
            return false;
        }
        String canonicalRoot;
        try {
            canonicalRoot = v3Root.getCanonicalPath() + File.separator;
        } catch (IOException e) {
            Log.e(TAG, "Cannot resolve v3 root", e);
            return false;
        }

        try {
            JSONObject manifest = new JSONObject(new String(Files.readAllBytes(manifestFile.toPath()), StandardCharsets.UTF_8));
            JSONArray chunks = manifest.getJSONArray("chunks");
            int total = chunks.length();
            for (int i = 0; i < total; i++) {
                JSONObject item = chunks.getJSONObject(i);
                String fileName = item.getString("file");
                String expectedSha = item.getString("sha256");
                if (fileName.contains("/") || fileName.contains("\\") || fileName.contains("..")) {
                    throw new IOException("Invalid chunk name: " + fileName);
                }
                File chunkFile = new File(importDir, fileName);
                if (!chunkFile.isFile()) {
                    throw new IOException("Missing staged chunk: " + fileName);
                }
                notify(listener, String.format(Locale.ROOT, "Verifying Europe map chunk %d/%d (%s)…", i + 1, total, fileName));
                String actualSha = sha256(chunkFile);
                if (!actualSha.equalsIgnoreCase(expectedSha)) {
                    throw new IOException("SHA-256 mismatch on " + fileName + " (got " + actualSha + ")");
                }
                notify(listener, String.format(Locale.ROOT, "Installing Europe map chunk %d/%d (%s)…", i + 1, total, fileName));
                extractTarSafe(chunkFile, v3Root, canonicalRoot);
                if (!chunkFile.delete()) {
                    Log.w(TAG, "Could not delete consumed chunk " + fileName);
                }
                Log.i(TAG, String.format(Locale.ROOT, "Chunk %d/%d installed & cleaned: %s", i + 1, total, fileName));
            }

            // Atomically commit index.tsv last, only after every chunk verified & extracted.
            File stagedIndex = new File(importDir, "index.tsv");
            if (stagedIndex.isFile()) {
                String indexSha = manifest.optString("index_sha256", "");
                if (!indexSha.isEmpty()) {
                    String actual = sha256(stagedIndex);
                    if (!actual.equalsIgnoreCase(indexSha)) {
                        throw new IOException("SHA-256 mismatch on index.tsv");
                    }
                }
                File tmpIndex = new File(v3Root, "index.tsv.tmp");
                copyFile(stagedIndex, tmpIndex);
                File finalIndex = new File(v3Root, "index.tsv");
                if (!tmpIndex.renameTo(finalIndex)) {
                    throw new IOException("Cannot commit index.tsv atomically");
                }
                stagedIndex.delete();
            }

            manifestFile.delete();
            notify(listener, "Europe offline maps installed.");
            Log.i(TAG, "Bulk Pack v3 import complete (" + total + " chunks)");
            return true;
        } catch (Exception err) {
            Log.e(TAG, "Bulk Pack v3 import failed: " + err.getMessage(), err);
            notify(listener, "Map import error: " + err.getMessage());
            return false;
        }
    }

    private static void extractTarSafe(File tarFile, File rootDir, String canonicalRoot) throws IOException {
        byte[] header = new byte[512];
        byte[] buffer = new byte[256 * 1024];
        try (InputStream in = new BufferedInputStream(new FileInputStream(tarFile), 256 * 1024)) {
            while (readFullyOrEof(in, header, 512)) {
                boolean allZero = true;
                for (byte b : header) {
                    if (b != 0) { allZero = false; break; }
                }
                if (allZero) break;

                long storedSum = parseOctal(header, 148, 8);
                long computed = 0;
                for (int i = 0; i < 512; i++) {
                    computed += (i >= 148 && i < 156) ? 32 : (header[i] & 0xff);
                }
                if (storedSum != computed) {
                    throw new IOException("Bad tar checksum in " + tarFile.getName());
                }

                String name = asciiZ(header, 0, 100);
                String prefix = asciiZ(header, 345, 155);
                if (!prefix.isEmpty()) name = prefix + "/" + name;
                byte type = header[156];
                long size = parseOctal(header, 124, 12);
                if (size < 0) throw new IOException("Negative tar entry size for " + name);

                String clean = name.startsWith("./") ? name.substring(2) : name;
                long pad = (512 - (size % 512)) % 512;

                if (type == '5') {
                    // Directory entry
                    File dir = safeTarget(rootDir, canonicalRoot, clean);
                    if (!dir.exists() && !dir.mkdirs()) throw new IOException("Cannot mkdir " + dir);
                    skipFully(in, size + pad);
                } else if (type == 0 || type == '0') {
                    File target = safeTarget(rootDir, canonicalRoot, clean);
                    File parent = target.getParentFile();
                    if (parent != null && !parent.exists() && !parent.mkdirs()) {
                        throw new IOException("Cannot mkdir " + parent);
                    }
                    try (OutputStream out = new FileOutputStream(target)) {
                        long remaining = size;
                        while (remaining > 0) {
                            int n = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                            if (n <= 0) throw new IOException("Truncated tar entry: " + clean);
                            out.write(buffer, 0, n);
                            remaining -= n;
                        }
                    }
                    skipFully(in, pad);
                } else {
                    // Skip metadata/extended headers safely without creating symlinks/devices.
                    skipFully(in, size + pad);
                }
            }
        }
    }

    private static File safeTarget(File rootDir, String canonicalRoot, String relPath) throws IOException {
        if (relPath.isEmpty() || relPath.startsWith("/") || relPath.contains("..") || relPath.contains("\\")) {
            throw new IOException("Rejected unsafe tar path: " + relPath);
        }
        File target = new File(rootDir, relPath).getCanonicalFile();
        String path = target.getPath();
        if (!path.startsWith(canonicalRoot) && !path.equals(rootDir.getCanonicalPath())) {
            throw new IOException("Tar path escapes v3 root: " + relPath);
        }
        return target;
    }

    private static boolean readFullyOrEof(InputStream in, byte[] dst, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(dst, off, len - off);
            if (n < 0) return off == 0 ? false : throwEof();
            off += n;
        }
        return true;
    }

    private static boolean throwEof() throws IOException {
        throw new IOException("Truncated tar header");
    }

    private static void skipFully(InputStream in, long bytes) throws IOException {
        long remaining = bytes;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped > 0) {
                remaining -= skipped;
            } else {
                if (in.read() < 0) throw new IOException("Unexpected EOF while skipping tar padding");
                remaining--;
            }
        }
    }

    private static String asciiZ(byte[] buf, int off, int len) {
        int end = off;
        while (end < off + len && buf[end] != 0) end++;
        return new String(buf, off, end - off, StandardCharsets.US_ASCII);
    }

    private static long parseOctal(byte[] buf, int off, int len) throws IOException {
        String s = asciiZ(buf, off, len).trim();
        if (s.isEmpty()) return 0;
        try {
            return Long.parseLong(s, 8);
        } catch (NumberFormatException e) {
            throw new IOException("Invalid tar octal field: " + s);
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        byte[] buf = new byte[65536];
        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        }
    }

    private static String sha256(File file) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
        byte[] buf = new byte[256 * 1024];
        try (InputStream in = new FileInputStream(file)) {
            int n;
            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder(64);
        for (byte b : md.digest()) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }

    private static void notify(StatusListener listener, String msg) {
        if (listener != null) listener.onStatus(msg);
    }
}
