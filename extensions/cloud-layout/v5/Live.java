package com.unitrading.license;

import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import javax.swing.SwingUtilities;

/** Source-level desktop integration. No reflection into Compose, app controllers or generated lambdas. */
public final class Live {
    private Live() {}

    public interface Host {
        String selectedTab();
        boolean dark(boolean systemDark);
        // Called by a SwingWorker. The host dispatches the suspend save to the UI thread.
        void save() throws Exception;
        void install(String tab, Map<String, byte[]> before, Map<String, byte[]> after) throws Exception;
    }

    private static volatile Host host;

    public static void start(Host application) {
        if (host != null) throw new IllegalStateException("Community already initialized");
        host = Objects.requireNonNull(application);
    }

    public static void stop() {
        host = null;
        Layouts.reset();
        if (Layouts.current != null) Layouts.current.dispose();
        if (Community.window != null) Community.window.dispose();
        Community.token = null;
        Community.account = null;
    }

    public static void openCommunity() {
        SwingUtilities.invokeLater(() -> { if (host != null) Community.open(); });
    }

    public static void openLayouts(String tab) {
        SwingUtilities.invokeLater(() -> { if (host != null) Layouts.open(tab); });
    }

    static boolean dark(boolean systemDark) {
        Host active = host;
        return active != null && active.dark(systemDark);
    }

    static String id() {
        Host active = host;
        return active == null ? "" : active.selectedTab();
    }

    static void flush() throws Exception {
        if (SwingUtilities.isEventDispatchThread()) throw new IllegalStateException("Use a layout worker");
        Host active = host;
        if (active == null) throw new IOException("请先打开交易图表");
        active.save();
    }

    // Keep account data outside the import, even when the payload came from a share code.
    static void apply(String tab, Map<String, byte[]> before, Snapshot.Data data) throws Exception {
        Host active = host;
        if (active == null || !tab.equals(active.selectedTab())) throw new IOException("标签页已改变，请重新打开布局");
        var after = data.files();
        for (String name : after.keySet()) Snapshot.require(Snapshot.allowed(name, data.flags()));
        for (String name : before.keySet()) Snapshot.require(Snapshot.allowed(name, data.flags()));
        Snapshot.require(after.containsKey(Tab.PREF));
        active.install(tab, before, after);
    }
}
