package org.eurorig.app;

import org.eurorig.routing.LocalRestrictionOverrides;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * File-backed persistence of the driver's local restriction overrides in
 * &lt;filesDir&gt;/local_overrides.tsv, written atomically so a crash mid-save
 * never leaves a half-written file.
 */
public final class LocalOverrideStore {

    private static final String FILE_NAME = "local_overrides.tsv";

    private final File filesDir;
    private LocalRestrictionOverrides state;

    public LocalOverrideStore(File filesDir) {
        this.filesDir = filesDir;
        this.state = load();
    }

    /** Load persisted overrides; a missing or unreadable file yields an empty store. */
    public LocalRestrictionOverrides load() {
        Path target = filesDir.toPath().resolve(FILE_NAME);
        if (!Files.exists(target)) return new LocalRestrictionOverrides();
        try {
            String tsv = new String(Files.readAllBytes(target), StandardCharsets.UTF_8);
            return LocalRestrictionOverrides.fromTsv(tsv);
        } catch (IOException | RuntimeException e) {
            return new LocalRestrictionOverrides(); // persistence must never crash navigation
        }
    }

    /** Persist the current state atomically: write to a temp file, then move into place. */
    public void save() throws IOException {
        Path target = filesDir.toPath().resolve(FILE_NAME);
        Files.createDirectories(filesDir.toPath());
        Path tmp = filesDir.toPath().resolve(FILE_NAME + ".tmp");
        Files.write(tmp, state.toTsv().getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicFailed) {
            // some filesystems reject ATOMIC_MOVE; fall back to a plain replace
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public void add(LocalRestrictionOverrides.Entry entry) throws IOException {
        state.add(entry);
        save();
    }

    public void remove(String id) throws IOException {
        state.remove(id);
        save();
    }

    /** Current in-memory overrides (already loaded from disk at construction). */
    public LocalRestrictionOverrides current() {
        return state;
    }
}
