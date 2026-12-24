package com.unitrading.license;

import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import javax.swing.SwingUtilities;

/** Source-level desktop integration. No reflection into Compose, app controllers or generated lambdas. */
public final class Live {
    private Live() {}

    public record Link(String title, String revision, int flags, boolean automatic) {}
    public interface Host {
        default Map<String,Link> readLinks(String user) { return Map.of(); }
        default void saveLinks(String user, Map<String,Link> links) {}
        default void forgetTab(String tab) {}
        default java.util.List<String> localTitles(){return java.util.List.of();}
        default String localTitle(String tab){return "";}
        default Runnable prepareLocal(String id,String title,boolean save,boolean replace)throws Exception {throw new IOException("本地布局不可用");}
        default void deleteLocal(String title)throws Exception {throw new IOException("本地布局不可用");}
        default void layoutSaving(String tab,String title,long epoch,String status) {}
        default void uploaded(String revision,byte[] archive) {}
        default int aliases(boolean save,long session)throws Exception {throw new IOException("不可用");}
        String selectedTab();
        default boolean focusTab(String tab) { return false; }
        default void layoutNames(Map<String,String> labels) {}
        boolean dark(boolean systemDark);
        // Called by a SwingWorker. The host dispatches the suspend save to the UI thread.
        void save() throws Exception;
        void install(String tab, Map<String, byte[]> before, Map<String, byte[]> after) throws Exception;
    }

    private static volatile Host host;
    static Host localHost() { return Objects.requireNonNull(host); }

    public static void start(Host application) {
        if (host != null) throw new IllegalStateException("Community already initialized");
        host = Objects.requireNonNull(application);
        restoreLinks();
    }

    public static void stop() {
        host = null;
        Layouts.reset();
        if (Layouts.current != null) Layouts.current.dispose();
        if (Community.window != null) Community.window.dispose();
        Community.token = null;
        Community.account = null;
    }

    static boolean focusTab(String tab) {
        return SwingUtilities.isEventDispatchThread() && host != null && host.focusTab(tab);
    }

    public static void openCommunity() {
        SwingUtilities.invokeLater(() -> { if (host != null) Community.open(); });
    }

    /** Invoked only by the focused chart. Do not redirect a queued press to a newly selected tab. */
    public static void saveLayout(String tab) {
        Host source = host;
        var link = Layouts.bound.get(tab);
        String local = source == null ? "" : source.localTitle(tab);
        SwingUtilities.invokeLater(() -> {
            if (source == null || source != host || !tab.equals(id()) || Layouts.busy ||
                link != Layouts.bound.get(tab) || !Objects.equals(local,source.localTitle(tab))) return;
            var owner = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow();
            if (link != null) {
                if (Community.token != null) Layouts.saveLinked(tab, link, Community.token, null, owner);
                return;
            }
            boolean replace = !local.isBlank();
            String input = replace ? local : LayoutSheet.input(owner,"保存到本地","布局名称","");
            if (input == null) return;
            String title = input.strip();
            if (!title.matches("[\\p{L}\\p{N} _+.()（）-]{1,48}")) {
                LayoutSheet.notice(owner,"请输入有效的布局名称"); return;
            }
            if (!replace && source.localTitles().stream().anyMatch(title::equalsIgnoreCase)) {
                LayoutSheet.notice(owner,"同名布局已存在，请另选名称"); return;
            }
            if (Layouts.busy || !tab.equals(id()) || source != host) return;
            Layouts.busy = true;
            new javax.swing.SwingWorker<Runnable,Void>() {
                boolean valid() {
                    return source == host && tab.equals(id()) && !Layouts.bound.containsKey(tab)
                        && Objects.equals(local,source.localTitle(tab));
                }
                protected Runnable doInBackground() throws Exception {
                    flush();
                    if (!valid()) throw new IOException("布局已切换");
                    return source.prepareLocal(tab,title,true,replace);
                }
                protected void done() {
                    Layouts.busy = false;
                    if (!valid()) return;
                    try { get().run(); }
                    catch (Exception ex) { LayoutSheet.notice(owner,"本地布局保存失败，请重试"); }
                }
            }.execute();
        });
    }

    public static void openLayouts(String tab) {
        openLayoutsAt(tab, 0, 0, 0, 0);
    }

    public static void openLayoutsAt(String tab, float left, float top, float right, float bottom) {
        SwingUtilities.invokeLater(() -> {
            if (host == null) return;
            var owner = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow();
            if (owner instanceof Layouts) owner = owner.getOwner();
            var bounds = new java.awt.Rectangle();
            if (owner != null && owner.isShowing()) {
                var origin = owner instanceof javax.swing.RootPaneContainer root
                    ? root.getContentPane().getLocationOnScreen() : owner.getLocationOnScreen();
                var scale = owner.getGraphicsConfiguration().getDefaultTransform();
                bounds.setBounds(origin.x + (int)Math.round(left / scale.getScaleX()),
                    origin.y + (int)Math.round(top / scale.getScaleY()),
                    (int)Math.round((right - left) / scale.getScaleX()),
                    (int)Math.round((bottom - top) / scale.getScaleY()));
            }
            Layouts.open(tab, owner, bounds);
        });
    }

    static boolean dark(boolean systemDark) {
        Host active = host;
        return active != null && active.dark(systemDark);
    }

    static void restoreLinks() {
        if (host == null || Community.token == null || Community.account == null) return;
        Layouts.reset();
        host.readLinks(Community.account).forEach((id, link) -> Layouts.bound.put(id, new Layouts.Binding(
                new Layouts.Item(link.title(),link.revision(),"",0),link.flags(),link.automatic())));
        Layouts.schedule();

        namesChanged();
    }

    static void forgetTab(String id) {
        if (host != null) host.forgetTab(id);
    }

    static void linksChanged() {
        Layouts.schedule();
        namesChanged();
        if (host == null || Community.token == null || Community.account == null) return;
        var save = new java.util.HashMap<String,Link>();
        Layouts.bound.forEach((id,b) -> save.put(id,new Link(b.item().title(), b.item().revision(),b.flags(),b.auto())));
        host.saveLinks(Community.account,Map.copyOf(save));
    }

    static void namesChanged() {
        Host current = host;
        if(current == null)return;
        var names = new java.util.HashMap<>(LayoutTabs.copies);
        Layouts.bound.forEach((tab,b) -> names.put(tab,b.item().title()));
        current.layoutNames(Map.copyOf(names));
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
