package com.dbadmin.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Auto-saved scripts: their names, and the limit per connection. */
class AutoSavesTest {

    @TempDir
    Path tmp;
    private final List<Path> open = new ArrayList<>();
    private ScriptBindings bindings;
    private AutoSaves saves;

    @BeforeEach
    void create() {
        bindings = new ScriptBindings(tmp.resolve("scripts.json"), tmp.resolve("Script"));
        saves = new AutoSaves(tmp.resolve("Script"), bindings, () -> open);
    }

    /** Saves a new script as if last changed {@code minute} minutes after some start. */
    private Path script(String connection, int minute) throws Exception {
        Path f = saves.save(null, saves.nextName(List.of()), "select " + minute, connection);
        Files.setLastModifiedTime(f, FileTime.fromMillis(1_000_000_000_000L + minute * 60_000L));
        return f;
    }

    @Test
    void namesCountOnAndNeverOverwrite() throws Exception {
        assertEquals("Auto-1", saves.nextName(List.of()));
        assertEquals("Auto-5", saves.nextName(List.of("Auto-4", "fix.sql")));
        Path first = saves.save(null, "Auto-1", "a", "c1");
        Path second = saves.save(null, "Auto-1", "b", "c1");
        assertEquals("Auto-2.sql", second.getFileName().toString());
        assertEquals("a", Files.readString(first));
        assertEquals(first, saves.save(first, "Auto-1", "a2", "c1"));
        assertEquals("a2", Files.readString(first));
        assertEquals("c1", bindings.connectionFor(first));
    }

    @Test
    void eachConnectionKeepsItsTenLastChanged() throws Exception {
        List<Path> c1 = new ArrayList<>();
        Path other = script("c2", 0);
        Path none = script(null, 0);
        for (int i = 1; i <= 10; i++) c1.add(script("c1", i));
        assertTrue(c1.stream().allMatch(Files::exists));
        Files.setLastModifiedTime(c1.get(0), FileTime.fromMillis(1_100_000_000_000L)); // the first one was changed again
        script("c1", 11);
        assertTrue(Files.exists(c1.get(0)));
        assertFalse(Files.exists(c1.get(1)), "the one changed longest ago goes");
        assertNull(bindings.connectionFor(c1.get(1)));
        assertTrue(Files.exists(other) && Files.exists(none), "other connections are not counted");
    }

    @Test
    void openScriptsStayUntilClosedAndOtherFilesAreNeverDeleted() throws Exception {
        Path mine = Files.writeString(Files.createDirectories(saves.dir()).resolve("mine.sql"), "x");
        bindings.bind(mine, "c1");
        Files.setLastModifiedTime(mine, FileTime.fromMillis(0));
        for (int i = 1; i <= 10; i++) open.add(script("c1", i));
        script("c1", 11);
        assertTrue(open.stream().allMatch(Files::exists));
        Path oldest = open.remove(0);
        saves.prune("c1");
        assertFalse(Files.exists(oldest));
        assertTrue(Files.exists(mine));
    }
}
