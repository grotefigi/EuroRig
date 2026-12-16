package org.eurorig.app;

import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;
import org.eurorig.routing.RegionTileIndex;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;

/**
 * European Map Manager for Pack v3: installed packs with build_id, OSM date and tile counts,
 * free storage, one-tap uninstall that respects shared border-tile reference counting (and refuses
 * removing europe-base while country packs remain), plus .eurorig3 import through the document picker.
 */
final class EuropeMapManagerUi {
    private EuropeMapManagerUi() {}

    /** The manager dialog, reachable straight from the app's Offline maps page. */
    static void show(MainActivity activity) {
        List<RegionTileIndex.InstalledPack> packs = installedPacks(activity);
        StringBuilder summary = new StringBuilder();
        if (packs.isEmpty()) {
            summary.append("No Pack v3 packs installed yet.\n\n")
                   .append("Install europe-base first, then any country pack. ")
                   .append("All packs must share one continental build_id.");
        } else {
            for (RegionTileIndex.InstalledPack pack : packs) {
                summary.append(pack.name.isEmpty() ? pack.id : pack.name)
                       .append(" (").append(pack.packKind).append(")\n")
                       .append("  build: ").append(pack.buildId).append("\n")
                       .append("  OSM data: ").append(pack.osmTimestamp.isEmpty() ? "unknown" : pack.osmTimestamp).append("\n")
                       .append("  tiles: ").append(pack.tiles.size()).append("\n\n");
            }
        }
        summary.append("Free storage: ").append(formatBytes(activity.getFilesDir().getUsableSpace()));
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle("Europe packs (v3)")
                .setMessage(summary.toString())
                .setPositiveButton("Import .eurorig3 pack", (dialog, which) -> {
                    if (activity.canChangeMap())
                        activity.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                                .setType("*/*").addCategory(Intent.CATEGORY_OPENABLE), 204);
                })
                .setNegativeButton("Close", null);
        if (!packs.isEmpty())
            builder.setNeutralButton("Uninstall a pack", (dialog, which) -> uninstallFlow(activity, packs));
        builder.show();
    }

    /** One-tap uninstall with confirmation; shared border tiles needed by other countries are kept. */
    private static void uninstallFlow(MainActivity activity, List<RegionTileIndex.InstalledPack> packs) {
        String[] labels = new String[packs.size()];
        for (int i = 0; i < packs.size(); i++) {
            RegionTileIndex.InstalledPack pack = packs.get(i);
            labels[i] = (pack.name.isEmpty() ? pack.id : pack.name) + " (" + pack.packKind + ")";
        }
        new AlertDialog.Builder(activity).setTitle("Uninstall pack").setItems(labels, (dialog, index) -> {
            RegionTileIndex.InstalledPack chosen = packs.get(index);
            new AlertDialog.Builder(activity)
                    .setTitle("Uninstall " + (chosen.name.isEmpty() ? chosen.id : chosen.name) + "?")
                    .setMessage("Border tiles still referenced by other installed countries are kept. Routing state will be rebuilt.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Uninstall", (confirm, which) -> performUninstall(activity, chosen.id))
                    .show();
        }).setNegativeButton("Close", null).show();
    }

    private static void performUninstall(MainActivity activity, String packId) {
        if (!activity.canChangeMap() || !Store.beginInstall()) return;
        activity.busy = true;
        activity.refresh();
        Store.worker.execute(() -> {
            try {
                Store.regionStore.uninstallPack(packId);
                Store.reloadV3(activity.getApplicationContext());
                activity.main.post(() -> {
                    if (activity.isDestroyed()) return;
                    activity.cartographyInstalled();
                    Toast.makeText(activity, "Pack uninstalled. Shared tiles kept where other countries still need them.", Toast.LENGTH_LONG).show();
                });
            } catch (Exception failure) {
                final String message = failure.getMessage() == null ? "" : failure.getMessage();
                activity.main.post(() -> {
                    if (!activity.isDestroyed()) {
                        activity.busy = false;
                        activity.refresh();
                        activity.error("Uninstall failed: " + message);
                    }
                });
            } finally {
                Store.installing = false;
            }
        });
    }

    /** Installed pack metadata straight from the persisted index, so no RegionStore state is required. */
    static List<RegionTileIndex.InstalledPack> installedPacks(MainActivity activity) {
        File indexFile = new File(activity.getFilesDir(), "v3/index.tsv");
        if (!indexFile.isFile()) return List.of();
        try {
            String tsv = new String(Files.readAllBytes(indexFile.toPath()), StandardCharsets.UTF_8);
            return RegionTileIndex.fromTsv(tsv).packs();
        } catch (Exception unusable) {
            return List.of();
        }
    }

    /** Installs a picked .eurorig3 on Store.worker, then refreshes engine, federated search and the map. */
    static void installFromUri(MainActivity activity, Uri uri) {
        if (!activity.canChangeMap() || !Store.beginInstall()) return;
        activity.busy = true;
        activity.refresh();
        Store.worker.execute(() -> {
            try {
                File temporary = new File(activity.getFilesDir(), "v3-import.tmp");
                boolean installed = false;
                String failure = "";
                try (java.io.InputStream in = activity.getContentResolver().openInputStream(uri);
                     java.io.OutputStream out = new java.io.FileOutputStream(temporary)) {
                    if (in == null) throw new java.io.IOException("Cannot open the selected file");
                    byte[] buffer = new byte[65536];
                    long total = 0;
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        total += n;
                        if (total > 2L * 1024 * 1024 * 1024) throw new java.io.IOException("Pack exceeds the 2 GB limit");
                        out.write(buffer, 0, n);
                    }
                } catch (Exception copyFailed) {
                    failure = copyFailed.getMessage();
                }
                if (failure.isEmpty()) {
                    try (java.io.InputStream in = new java.io.FileInputStream(temporary)) {
                        Store.regionStore.installPack(in);
                        installed = true;
                    } catch (Exception installFailed) {
                        failure = installFailed.getMessage();
                    }
                }
                temporary.delete();
                if (installed) {
                    Store.reloadV3(activity.getApplicationContext());
                    activity.main.post(() -> {
                        if (activity.isDestroyed()) return;
                        activity.cartographyInstalled();
                        Toast.makeText(activity, "Europe pack installed. Routing and search now cover every installed country.", Toast.LENGTH_LONG).show();
                    });
                } else {
                    final String message = failure == null ? "" : failure;
                    activity.main.post(() -> {
                        if (activity.isDestroyed()) return;
                        activity.busy = false;
                        activity.refresh();
                        activity.error("Pack v3 install failed: " + message);
                    });
                }
            } finally {
                Store.installing = false; // never leak the install lock, even on unexpected failures
            }
        });
    }

    private static String formatBytes(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) return String.format(Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024 * 1024));
        if (bytes >= 1024L * 1024) return String.format(Locale.ROOT, "%.0f MB", bytes / (1024.0 * 1024));
        return bytes + " B";
    }
}