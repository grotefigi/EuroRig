package org.eurorig.app;

import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import org.eurorig.routing.CatalogV3;
import org.eurorig.routing.RegionTileIndex;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * European Map Manager for Pack v3: installed packs with build_id, OSM date and tile counts,
 * free storage, one-tap uninstall that respects shared border-tile reference counting (and refuses
 * removing europe-base while country packs remain), .eurorig3 import through the document picker,
 * and one-tap European catalog downloads with automatic europe-base resolution, SHA-256
 * verification and live progress on a 11-inch cab tablet.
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

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(activity, 20), dp(activity, 12), dp(activity, 20), dp(activity, 16));
        TextView heading = new TextView(activity);
        heading.setText(summary.toString());
        heading.setTextSize(13);
        heading.setPadding(0, 0, 0, dp(activity, 14));
        box.addView(heading, new LinearLayout.LayoutParams(-1, -2));
        box.addView(actionButton(activity, "Download European countries", () -> downloadCountriesFlow(activity)));
        box.addView(actionButton(activity, "Import .eurorig3 file", () -> {
            if (activity.canChangeMap())
                activity.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .setType("*/*").addCategory(Intent.CATEGORY_OPENABLE), 204);
        }));
        if (!packs.isEmpty()) box.addView(actionButton(activity, "Uninstall a pack", () -> uninstallFlow(activity, packs)));
        box.addView(actionButton(activity, "Catalog URL", () -> catalogUrlDialog(activity)));

        new AlertDialog.Builder(activity).setTitle("Europe packs (v3)").setView(scroll(box)).create().show();
    }

    /** One-tap European catalog download: fetch, pick a country, resolve dependencies, install with SHA-256 proof. */
    private static void downloadCountriesFlow(MainActivity activity) {
        if (!activity.canChangeMap() || !Store.beginInstall()) return;
        activity.busy = true;
        activity.refresh();
        Store.worker.execute(() -> {
            try {
                CatalogV3 catalog = EuropeCatalogDownloader.fetchCatalog(EuropeCatalogDownloader.catalogUrl(activity.getApplicationContext()));
                RegionTileIndex currentIndex = currentIndex(activity);
                activity.main.post(() -> {
                    if (activity.isDestroyed()) return;
                    activity.busy = false;
                    activity.refresh();
                    showCountryPicker(activity, catalog, currentIndex);
                });
            } catch (Exception failure) {
                final String message = failure.getMessage() == null ? "" : failure.getMessage();
                activity.main.post(() -> {
                    if (activity.isDestroyed()) return;
                    activity.busy = false;
                    activity.refresh();
                    activity.error("Catalog download failed: " + message);
                });
            } finally {
                Store.installing = false; // never leak the install lock, even on unexpected failures
            }
        });
    }

    /** Clean country picker with base status and per-country installed state. */
    private static void showCountryPicker(MainActivity activity, CatalogV3 catalog, RegionTileIndex currentIndex) {
        List<CatalogV3.PackEntry> options = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        options.add(catalog.basePack);
        labels.add(baseLabel(catalog, currentIndex));
        for (CatalogV3.PackEntry region : catalog.regions) {
            options.add(region);
            labels.add(countryLabel(catalog, currentIndex, region));
        }
        new AlertDialog.Builder(activity).setTitle("Download European countries")
                .setItems(labels.toArray(new String[0]), (dialog, index) -> {
                    CatalogV3.PackEntry chosen = options.get(index);
                    try {
                        List<CatalogV3.PackEntry> plan = catalog.installPlan(chosen.id, currentIndex);
                        if (plan.isEmpty()) {
                            Toast.makeText(activity, chosen.name + " is already installed with the current build.", Toast.LENGTH_LONG).show();
                            return;
                        }
                        if (catalog.requiresBuildMigration(currentIndex)) {
                            new AlertDialog.Builder(activity)
                                    .setTitle("Continental build migration")
                                    .setMessage("Installed packs come from a different continental build. Installing these packs will replace them so all countries share one coherent Valhalla graph. Continue?")
                                    .setNegativeButton("Cancel", null)
                                    .setPositiveButton("Continue", (confirm, which) -> runInstallPlan(activity, plan))
                                    .show();
                        } else {
                            runInstallPlan(activity, plan);
                        }
                    } catch (IllegalArgumentException unknownRegion) {
                        activity.error(unknownRegion.getMessage());
                    }
                })
                .setNegativeButton("Close", null).show();
    }

    private static String baseLabel(CatalogV3 catalog, RegionTileIndex currentIndex) {
        boolean installed = currentIndex != null && currentIndex.packs().stream()
                .anyMatch(pack -> "base".equals(pack.packKind) && catalog.buildId.equals(pack.buildId));
        return catalog.basePack.name + " · " + formatBytes(catalog.basePack.sizeBytes) + (installed ? " · Installed" : " · Not installed");
    }

    private static String countryLabel(CatalogV3 catalog, RegionTileIndex currentIndex, CatalogV3.PackEntry region) {
        boolean installed = currentIndex != null && currentIndex.packs().stream()
                .anyMatch(pack -> pack.id.equals(region.id) && catalog.buildId.equals(pack.buildId));
        return (region.name.isEmpty() ? region.id : region.name) + " · " + formatBytes(region.sizeBytes) + (installed ? " · Installed" : "");
    }

    /** Sequential download + SHA-256 verification + RegionStore install for the whole plan, with live progress. */
    private static void runInstallPlan(MainActivity activity, List<CatalogV3.PackEntry> plan) {
        if (!activity.canChangeMap() || !Store.beginInstall()) return;
        activity.busy = true;
        activity.refresh();

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(activity, 24), dp(activity, 16), dp(activity, 24), dp(activity, 16));
        TextView label = new TextView(activity);
        label.setTextSize(14);
        label.setPadding(0, 0, 0, dp(activity, 12));
        box.addView(label);
        ProgressBar progress = new ProgressBar(activity); // default horizontal style, sized to fill the dialog
        box.addView(progress, new LinearLayout.LayoutParams(-1, -2));
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("Downloading European packs")
                .setView(box).setCancelable(false).create();
        dialog.show();

        Store.worker.execute(() -> {
            try {
                for (CatalogV3.PackEntry entry : plan) {
                    final CatalogV3.PackEntry current = entry;
                    activity.main.post(() -> {
                        if (activity.isDestroyed()) return;
                        label.setText("Downloading " + (current.name.isEmpty() ? current.id : current.name) + "…");
                        progress.setIndeterminate(true);
                    });
                    File temporary = new File(activity.getFilesDir(), "v3-download-" + current.id + ".tmp");
                    EuropeCatalogDownloader.downloadAndVerify(current, temporary, (bytesRead, totalBytes) -> activity.main.post(() -> {
                        if (activity.isDestroyed()) return;
                        label.setText("Downloading " + (current.name.isEmpty() ? current.id : current.name)
                                + " · " + formatBytes(bytesRead) + " / " + formatBytes(totalBytes));
                        progress.setIndeterminate(false);
                        progress.setMax((int) Math.min(totalBytes, Integer.MAX_VALUE));
                        progress.setProgress((int) Math.min(bytesRead, Integer.MAX_VALUE));
                    }));
                    try (FileInputStream in = new FileInputStream(temporary)) {
                        Store.regionStore.installPack(in);
                    }
                    temporary.delete();
                }
                Store.reloadV3(activity.getApplicationContext());
                activity.main.post(() -> {
                    if (activity.isDestroyed()) return;
                    dialog.dismiss();
                    activity.cartographyInstalled();
                    Toast.makeText(activity, "European packs installed. Routing and search now cover every installed country.", Toast.LENGTH_LONG).show();
                });
            } catch (Exception failure) {
                final String message = failure.getMessage() == null ? "" : failure.getMessage();
                activity.main.post(() -> {
                    if (activity.isDestroyed()) return;
                    dialog.dismiss();
                    activity.busy = false;
                    activity.refresh();
                    activity.error("Pack download failed: " + message);
                });
            } finally {
                Store.installing = false; // never leak the install lock, even on unexpected failures
            }
        });
    }

    /** Configurable catalog URL editor with https validation. */
    private static void catalogUrlDialog(MainActivity activity) {
        EditText field = new EditText(activity);
        field.setSingleLine();
        field.setText(EuropeCatalogDownloader.catalogUrl(activity.getApplicationContext()));
        field.setContentDescription("European Pack v3 catalog URL");
        new AlertDialog.Builder(activity).setTitle("Catalog URL")
                .setMessage("URL of the catalog_v3.json served over HTTPS (GitHub Releases or a community mirror).")
                .setView(field)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", (dialog, which) -> {
                    try {
                        EuropeCatalogDownloader.setCatalogUrl(activity.getApplicationContext(), field.getText().toString());
                        Toast.makeText(activity, "Catalog URL saved.", Toast.LENGTH_SHORT).show();
                    } catch (IllegalArgumentException invalid) {
                        field.setError(invalid.getMessage());
                    }
                })
                .show();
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

    /** The persisted index as a RegionTileIndex, for catalog install-plan and migration checks. */
    private static RegionTileIndex currentIndex(MainActivity activity) {
        RegionTileIndex index = new RegionTileIndex();
        try {
            for (RegionTileIndex.InstalledPack pack : installedPacks(activity)) index.registerPack(pack);
        } catch (IllegalStateException incoherentIndex) {
            return new RegionTileIndex(); // a corrupt persisted index must not block the download flow
        }
        return index;
    }

    private static Button actionButton(MainActivity activity, String label, Runnable action) {
        Button button = new Button(activity);
        button.setText(label);
        button.setTextSize(14);
        button.setAllCaps(false);
        button.setMinHeight(dp(activity, 52));
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private static ScrollView scroll(android.view.View content) {
        ScrollView scroll = new ScrollView(content.getContext());
        scroll.addView(content, new LinearLayout.LayoutParams(-1, -2));
        return scroll;
    }

    private static int dp(MainActivity activity, float value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    private static String formatBytes(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) return String.format(Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024 * 1024));
        if (bytes >= 1024L * 1024) return String.format(Locale.ROOT, "%.0f MB", bytes / (1024.0 * 1024));
        return bytes + " B";
    }
}