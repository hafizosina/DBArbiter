package com.dbadmin.ui;

import com.dbadmin.model.ConnectionConfig;
import com.dbadmin.model.DbType;
import com.dbadmin.service.AutoSaves;
import com.dbadmin.service.ScriptBindings;
import javafx.collections.FXCollections;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A new script saves itself until it is saved under a name. */
class ScriptTabAutoSaveTest {

    @TempDir
    Path tmp;
    private final ConnectionConfig dev = connection("c1", "01 Dev");
    private final ConnectionConfig uat = connection("c2", "02 Uat");
    private ScriptBindings bindings;
    private AutoSaves saves;

    private static ConnectionConfig connection(String id, String name) {
        ConnectionConfig c = new ConnectionConfig();
        c.setId(id);
        c.setName(name);
        c.setType(DbType.SQLITE);
        return c;
    }

    @BeforeEach
    void create() {
        bindings = new ScriptBindings(tmp.resolve("scripts.json"), tmp.resolve("Script"));
        saves = new AutoSaves(tmp.resolve("Script"), bindings, List::of);
    }

    private ScriptTab tab(Path file, String text) {
        return new ScriptTab("Auto-1", file, text, FXCollections.observableArrayList(dev, uat), dev, null,
                new SqlCompleter(), bindings, saves);
    }

    private static void type(ScriptTab tab, String text) {
        ((SqlEditor) ((javafx.scene.control.SplitPane) ((javafx.scene.layout.BorderPane) tab.getContent()).getCenter())
                .getItems().get(0)).area().replaceText(text);
    }

    @Test
    void savesItselfAfterAPauseAndFollowsItsConnection() throws Exception {
        ScriptTab tab = Fx.call(() -> {
            ScriptTab t = tab(null, "");
            type(t, "select 1");
            assertEquals("Auto-1 · 01 D", t.getText());
            return t;
        });
        Thread.sleep(1600);
        Fx.run(() -> {
            Path file = tab.file();
            assertEquals("Auto-1.sql", file.getFileName().toString());
            assertEquals("select 1", read(file));
            assertEquals("c1", bindings.connectionFor(file));
            assertFalse(tab.isDirty());
        });
    }

    @Test
    void closingSavesWithoutAskingAndAnEmptyScriptLeavesNoFile() throws Exception {
        Fx.run(() -> {
            ScriptTab t = tab(null, "");
            assertTrue(t.confirmClose());
            assertNull(t.file());
            type(t, "select 2");
            assertTrue(t.confirmClose());
            Path file = t.file();
            assertEquals("select 2", read(file));
            type(t, " \n");
            assertTrue(t.confirmClose());
            assertFalse(Files.exists(file));
        });
    }

    @Test
    void savingUnderANameMakesItAManualScript() throws Exception {
        Path named = tmp.resolve("Script/fix.sql");
        ScriptTab tab = Fx.call(() -> {
            ScriptTab t = tab(null, "select 3");
            assertTrue(t.confirmClose()); // written
            Path auto = t.file();
            assertTrue(t.saveTo(new SaveScriptDialog.Target(named, uat)));
            assertFalse(Files.exists(auto));
            assertNull(bindings.connectionFor(auto));
            assertEquals(named, t.file());
            assertEquals("c2", bindings.connectionFor(named));
            assertEquals("fix.sql · 02 U", t.getText());
            type(t, "select 4");
            assertEquals("*fix.sql · 02 U", t.getText());
            return t;
        });
        Thread.sleep(1600);
        Fx.run(() -> {
            assertEquals("select 3", read(named), "saved only when asked now");
            assertTrue(tab.isDirty());
            assertTrue(tab.save());
            assertEquals("select 4", read(named));
        });
    }

    @Test
    void exitAsksOnceAboutAllUnsavedScripts() throws Exception {
        Fx.run(() -> {
            Path a = write("a.sql");
            Path b = write("b.sql");
            ScriptTab one = tab(a, "old");
            ScriptTab two = tab(b, "old");
            javafx.scene.control.TabPane pane = new javafx.scene.control.TabPane(one, two, tab(null, "select 1"), tab(write("c.sql"), "old"));
            TabStrip strip = new TabStrip(pane);
            type(one, "new a");
            type(two, "new b");
            List<List<ScriptTab>> asked = new java.util.ArrayList<>();
            assertFalse(strip.confirmCloseAll(s -> {
                asked.add(s);
                return null; // Cancel
            }));
            assertEquals(List.of(List.of(one, two)), asked, "once, without the auto-saved and the unchanged script");
            assertTrue(strip.confirmCloseAll(s -> List.of()));
            assertEquals("old", read(a));
            assertTrue(strip.confirmCloseAll(s -> List.of(two)));
            assertEquals("old", read(a), "not chosen");
            assertEquals("new b", read(b));
            assertTrue(strip.confirmCloseAll(s -> s));
            assertEquals("new a", read(a));
            assertTrue(strip.confirmCloseAll(s -> {
                throw new AssertionError("nothing left to ask about");
            }));
        });
    }

    private Path write(String name) {
        try {
            return Files.writeString(Files.createDirectories(tmp.resolve("Script")).resolve(name), "old");
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
