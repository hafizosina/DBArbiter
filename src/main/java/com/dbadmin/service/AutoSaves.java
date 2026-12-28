package com.dbadmin.service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Scripts the app saves by itself until the user saves them under a name: Script/AutoSave/Auto-1.sql, Auto-2.sql, ...
 * Each connection keeps its {@link #LIMIT} last changed ones (so do the scripts without a connection); older ones are
 * deleted, except those open in a tab.
 */
public final class AutoSaves {

    /** How many auto-saved scripts a connection keeps. */
    public static final int LIMIT = 10;
    /** Only files with such a name are ever deleted. */
    private static final Pattern NAME = Pattern.compile("Auto-(\\d{1,9})(\\.sql)?");

    private final Path dir;
    private final ScriptBindings bindings;
    private final Supplier<? extends Collection<Path>> open;

    /** @param open the script files open in tabs now */
    public AutoSaves(Path scriptDir, ScriptBindings bindings, Supplier<? extends Collection<Path>> open) {
        this.dir = scriptDir.toAbsolutePath().normalize().resolve("AutoSave");
        this.bindings = bindings;
        this.open = open;
    }

    public Path dir() {
        return dir;
    }

    /** True for a script in the auto-save folder. */
    public boolean contains(Path file) {
        return file != null && file.toAbsolutePath().normalize().startsWith(dir);
    }

    /** The next free name, "Auto-7": after every auto-saved file and the {@code taken} names (open scripts). */
    public String nextName(Collection<String> taken) {
        int max = 0;
        for (String name : taken) max = Math.max(max, number(name));
        for (Path f : files()) max = Math.max(max, number(f.getFileName().toString()));
        return "Auto-" + (max + 1);
    }

    /**
     * Writes a script, then deletes what its connection has over the limit. {@code file} is null the first time: it
     * then gets the name {@code name}, or the next free one if that exists.
     *
     * @param connectionId the script's connection, or null
     * @return the script's file
     */
    public Path save(Path file, String name, String text, String connectionId) throws IOException {
        Files.createDirectories(dir);
        Path target = file;
        if (target == null) {
            target = dir.resolve(name + ".sql");
            if (Files.exists(target)) target = dir.resolve(nextName(List.of()) + ".sql");
        }
        // to a temporary file first: a crash never leaves half a script
        Path temp = Files.createTempFile(dir, "Auto", ".tmp");
        try {
            Files.writeString(temp, text, StandardCharsets.UTF_8);
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
        bind(target, connectionId);
        prune(connectionId, target);
        return target;
    }

    /** The script is for this connection from now on (null: as it was). */
    public void bind(Path file, String connectionId) {
        if (connectionId == null || connectionId.equals(bindings.connectionFor(file))) return;
        try {
            bindings.bind(file, connectionId);
        } catch (UncheckedIOException e) {
            AppLog.get(AutoSaves.class).warning("Could not record the connection of " + file + ": " + e.getMessage());
        }
    }

    /** Deletes an auto-saved script, e.g. once it is saved under a name. */
    public void delete(Path file) {
        if (!contains(file)) return;
        try {
            Files.deleteIfExists(file);
            bindings.unbind(file);
        } catch (IOException | UncheckedIOException e) {
            AppLog.get(AutoSaves.class).warning("Could not delete " + file + ": " + e.getMessage());
        }
    }

    /** Deletes the connection's oldest auto-saved scripts over the limit, but none that is open. */
    public void prune(String connectionId) {
        prune(connectionId, null);
    }

    private void prune(String connectionId, Path keep) {
        List<Path> own = new ArrayList<>();
        for (Path f : files()) {
            if (Objects.equals(connectionId, bindings.connectionFor(f))) own.add(f);
        }
        int over = own.size() - LIMIT;
        if (over <= 0) return;
        own.sort(Comparator.comparing(AutoSaves::modified).thenComparing(f -> number(f.getFileName().toString())));
        Collection<Path> inTabs = open.get();
        for (Path f : own) {
            if (over == 0) return;
            if (f.equals(keep) || inTabs.contains(f)) continue;
            delete(f);
            over--;
        }
    }

    private List<Path> files() {
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> list = Files.list(dir)) {
            return list.filter(f -> f.getFileName().toString().endsWith(".sql") && number(f.getFileName().toString()) > 0)
                    .filter(Files::isRegularFile).toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static int number(String name) {
        Matcher m = NAME.matcher(name);
        return m.matches() ? Integer.parseInt(m.group(1)) : 0;
    }

    private static FileTime modified(Path file) {
        try {
            return Files.getLastModifiedTime(file);
        } catch (IOException e) {
            return FileTime.fromMillis(0);
        }
    }
}
