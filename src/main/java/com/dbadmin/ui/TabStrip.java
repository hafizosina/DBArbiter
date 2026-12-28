package com.dbadmin.ui;

import javafx.collections.ListChangeListener;
import javafx.event.Event;
import javafx.scene.control.Alert;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.MenuItem;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.stage.Window;

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * The window's tabs: showing one, the right-click menu (Close, Close Others / to the Left / to the Right, Close All),
 * closing a tab the way its ✕ does (so unsaved work asks first), and asking every tab with unsaved work
 * ({@link UnsavedWork}) before the window closes.
 */
final class TabStrip {

    private final TabPane tabs;
    /** Reopen Closed Tab in the menu (set by the window): what it opens, and the closed tab's title or null. */
    private Runnable reopen;
    private java.util.function.Supplier<String> lastClosed = () -> null;

    TabStrip(TabPane tabs) {
        this.tabs = tabs;
        tabs.getTabs().addListener((ListChangeListener<Tab>) change -> {
            while (change.next()) {
                for (Tab t : change.getAddedSubList()) {
                    if (t.getContextMenu() == null) t.setContextMenu(menu(t));
                }
            }
        });
    }

    /** Adds Reopen Closed Tab (Ctrl+Shift+T) to the tabs' menu. */
    void setReopen(Runnable reopen, java.util.function.Supplier<String> lastClosed) {
        this.reopen = reopen;
        this.lastClosed = lastClosed;
    }

    /** Adds the tab and selects it. */
    void show(Tab tab) {
        tabs.getTabs().add(tab);
        tabs.getSelectionModel().select(tab);
    }

    /** Closes a tab the way its ✕ button does, so unsaved work still asks first. */
    void close(Tab tab) {
        if (tab == null || !tab.isClosable()) return;
        if (tab.getOnCloseRequest() != null) {
            Event request = new Event(Tab.TAB_CLOSE_REQUEST_EVENT);
            tab.getOnCloseRequest().handle(request);
            if (request.isConsumed()) return;
        }
        tabs.getTabs().remove(tab);
        if (tab.getOnClosed() != null) tab.getOnClosed().handle(new Event(Tab.CLOSED_EVENT));
    }

    /**
     * Before the window closes: asks every tab with unsaved cell edits or compares, then about all unsaved scripts
     * together. {@code ask} gets those and returns the ones to save (the others are discarded), or null for Cancel.
     * False if something was cancelled. Nothing is saved before every question is answered.
     */
    boolean confirmCloseAll(UnaryOperator<List<ScriptTab>> ask) {
        List<ScriptTab> unsaved = new ArrayList<>();
        for (Tab t : List.copyOf(tabs.getTabs())) {
            if (t instanceof ScriptTab script) {
                if (!script.prepareClose()) return false;
                if (script.isDirty()) unsaved.add(script);
            } else if (t instanceof UnsavedWork w && !w.confirmClose()) {
                return false;
            }
        }
        if (unsaved.isEmpty()) return true;
        List<ScriptTab> save = ask.apply(unsaved);
        return save != null && save.stream().allMatch(ScriptTab::save); // stops at one that could not be saved
    }

    /**
     * Asks about the unsaved scripts: Discard All, or Save…, which then goes through them one by one (Save / Don't
     * Save). A single script is asked about once. Returns the scripts to save, null for Cancel.
     */
    List<ScriptTab> askAboutScripts(Window owner, List<ScriptTab> scripts) {
        if (scripts.size() > 1) {
            ButtonType choose = new ButtonType("Save…", ButtonBar.ButtonData.YES);
            ButtonType discard = new ButtonType("Discard All", ButtonBar.ButtonData.NO);
            String names = scripts.stream().limit(10).map(s -> "• " + s.displayName()).collect(Collectors.joining("\n"));
            if (scripts.size() > 10) names += "\n… and " + (scripts.size() - 10) + " more";
            ButtonType answer = ask(owner, scripts.size() + " scripts have unsaved changes",
                    names + "\n\nSave… asks for each one.", choose, discard);
            if (answer == discard) return List.of();
            if (answer != choose) return null;
        }
        List<ScriptTab> save = new ArrayList<>();
        for (int i = 0; i < scripts.size(); i++) {
            ScriptTab script = scripts.get(i);
            tabs.getSelectionModel().select(script); // to see what it is about
            ButtonType yes = new ButtonType("Save", ButtonBar.ButtonData.YES);
            ButtonType no = new ButtonType("Don't Save", ButtonBar.ButtonData.NO);
            String count = scripts.size() == 1 ? "" : " (" + (i + 1) + " of " + scripts.size() + ")";
            ButtonType answer = ask(owner, "Save changes?" + count, "\"" + script.displayName() + "\" has unsaved changes.", yes, no);
            if (answer == yes) save.add(script);
            else if (answer != no) return null;
        }
        return save;
    }

    private static ButtonType ask(Window owner, String header, String text, ButtonType yes, ButtonType no) {
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION, text, yes, no, ButtonType.CANCEL);
        alert.initOwner(owner);
        alert.setHeaderText(header);
        return InAppDialogs.showAndWait(alert).orElse(ButtonType.CANCEL);
    }

    private ContextMenu menu(Tab tab) {
        MenuItem close = new MenuItem("Close");
        close.setOnAction(e -> close(tab));
        MenuItem others = new MenuItem("Close Others");
        others.setOnAction(e -> closeAll(tabs.getTabs().stream().filter(t -> t != tab).toList()));
        MenuItem left = new MenuItem("Close Tabs to the Left");
        left.setOnAction(e -> closeAll(List.copyOf(tabs.getTabs().subList(0, tabs.getTabs().indexOf(tab)))));
        MenuItem right = new MenuItem("Close Tabs to the Right");
        right.setOnAction(e -> {
            int i = tabs.getTabs().indexOf(tab);
            closeAll(List.copyOf(tabs.getTabs().subList(i + 1, tabs.getTabs().size())));
        });
        MenuItem all = new MenuItem("Close All");
        all.setOnAction(e -> closeAll(List.copyOf(tabs.getTabs())));
        MenuItem reopenItem = new MenuItem("Reopen Closed Tab");
        reopenItem.setAccelerator(javafx.scene.input.KeyCombination.keyCombination("Shortcut+Shift+T"));
        reopenItem.setOnAction(e -> {
            if (reopen != null) reopen.run();
        });
        ContextMenu menu = new ContextMenu(close, others, left, right, new SeparatorMenuItem(), all, new SeparatorMenuItem(), reopenItem);
        menu.setOnShowing(e -> {
            String last = lastClosed.get();
            reopenItem.setText(last == null ? "Reopen Closed Tab" : "Reopen " + last);
            reopenItem.setDisable(last == null);
            int i = tabs.getTabs().indexOf(tab);
            others.setDisable(tabs.getTabs().size() < 2);
            left.setDisable(i <= 0);
            right.setDisable(i < 0 || i == tabs.getTabs().size() - 1);
        });
        return menu;
    }

    /** Closes the tabs one by one, each as its ✕ would; stops at the first one the user keeps open (Cancel). */
    private void closeAll(List<Tab> list) {
        for (Tab t : list) {
            close(t);
            if (tabs.getTabs().contains(t) && t.isClosable()) return;
        }
    }
}
