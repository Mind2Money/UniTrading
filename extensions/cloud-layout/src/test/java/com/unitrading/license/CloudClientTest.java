package com.unitrading.license;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Map;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import javax.swing.SwingUtilities;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

public class CloudClientTest {
    @Rule public TemporaryFolder directory = new TemporaryFolder();
    private final AtomicInteger installs = new AtomicInteger();
    private String selected = "main";
    private static byte[] bytes(String value) { return value.getBytes(UTF_8); }

    @Before public void setUp() throws Exception {
        Snapshot.startup(directory.newFolder().toPath());
        Live.start(new Live.Host() {
            public String selectedTab() { return selected; }
            public boolean dark(boolean systemDark) { return systemDark; }
            public void save() { assertFalse(SwingUtilities.isEventDispatchThread()); }
            public void install(String tab, Map<String,byte[]> previous, Map<String,byte[]> next) {
                assertEquals(selected,tab);
                installs.incrementAndGet();
                assertArrayEquals(bytes("EMA"), next.get(Tab.scoped("t2","indicators-v1.json")));
                assertArrayEquals(bytes("RSI"), next.get(Tab.scoped("t2s1","indicators-v1.json")));
                assertArrayEquals(bytes("untouched"), next.get("indicators-v1.json"));
                assertArrayEquals(bytes("tree"), next.get(Tab.scoped("t2","chart-object-layers-v1.json")));
                assertArrayEquals(bytes("lines"), next.get(Tab.scoped("t2","chart-drawings-v1.json")));
            }
        });
    }
    @After public void cleanUp() throws Exception { SwingUtilities.invokeAndWait(Live::stop); }
    private static void put(String key,String value) throws Exception {
        Files.writeString(Snapshot.root.resolve(key+".json"),value);
    }
    @Test public void layoutMenuUsesButtonAndStaysOnItsMonitor() {
        var monitor = new java.awt.Rectangle(-1920, 0, 1920, 1080);
        var button = new java.awt.Rectangle(-900, 50, 100, 32);
        var expected = new java.awt.Point(-900,86);
        assertEquals(expected,Layouts.menuOrigin(button,monitor,274,384));
        assertEquals(expected,Layouts.menuOrigin(button,monitor,274,504));
        var corner = new java.awt.Rectangle(-125, 1000, 100, 32);
        assertEquals(new java.awt.Point(-274, 612), Layouts.menuOrigin(corner,monitor,274,384));
    }

    @Test public void aPendingTestReloadCannotReplaceTheEsTabEvenWithAnIdenticalRevision() {
        Community.token="local-test";
        long session=LayoutTabs.activeSession();
        var es=new Layouts.Item("ES挂单","a".repeat(24),"",0);
        var test=new Layouts.Item("TEST",es.revision(),"",0);
        var original=new Layouts.Binding(test,0,false);
        Layouts.bound.put("main",new Layouts.Binding(es,0,false));
        Layouts.bound.put("c1",original);
        selected="c1";
        assertTrue(Layouts.accepts("c1",test,original,session));
        assertFalse(Layouts.accepts("c1",es,original,session));
        selected="main";
        assertFalse(Layouts.accepts("c1",test,original,session));
        selected="c1";
        Layouts.bound.put("c1",new Layouts.Binding(test,0,false));
        assertFalse(Layouts.accepts("c1",test,original,session));
    }

    @Test public void savingAndReloadingTestDoesNotTouchEsOrCreateAnotherTab() throws Exception {
        put("chart-v1","""
          {"lastSymbols":{"demo":"ES"},"lastTimeframeSeconds":300,"priceAxis":{"bidAskLines":true},
           "extraCharts":[{"id":"c1","symbols":{"demo":"MNQ"},"timeframeSeconds":60}],
           "workspaceOrder":["main","c1"],"selectedWorkspace":"c1","workspaceLayouts":{"c1":"TWO_COLUMNS"},
           "workspaceCells":[{"id":"c1s1","symbols":{"demo":"NQ"},"timeframeSeconds":60}],
           "workspaceAxes":{"c1":{"bidAskLines":false},"c1s1":{"bidAskLines":true}},"drawingLayoutEpochs":{"c1":7}}
          """);
        String views="""
          {"views":[{"key":"@ES|5","view":{"count":71}},{"key":"c1:7/@MNQ|5","view":{"count":42}},
          {"key":"c1s1:7/@NQ|1","view":{"count":38}}],"count":38}
          """;
        put("chart-views-v1",views);
        var es=Tab.pack(0,"main");
        var test=Tab.pack(0,"c1");
        var download=Snapshot.decode(test);
        String saved=new String(download.files().get("chart-views-v1.json"),UTF_8);
        assertFalse(saved.contains("@ES"));
        assertTrue(saved.contains("split1:7/@NQ|1"));
        assertTrue(saved.contains("\"@MNQ|5\""));
        put("chart-views-v1",views.replace("42","92").replace("38","84"));
        assertArrayEquals(es,Tab.pack(0,"main"));
        put("chart-views-v1",views.replace("71","103"));
        assertArrayEquals(test,Tab.pack(0,"c1"));
        put("chart-views-v1",views.replace("71","103").replace("42","92").replace("38","84"));
        var after=Tab.transplant(download.files(),Snapshot.capture(0),"c1");
        var prefs=Tab.prefs(after);
        assertEquals("[\"main\",\"c1\"]",prefs.get("workspaceOrder").toString());
        assertEquals(1,Tab.array(prefs.get("extraCharts")).size());
        assertEquals("ES",Tab.str(Tab.obj(prefs.get("lastSymbols")).get("demo"),""));
        assertEquals("c1",Tab.str(prefs.get("selectedWorkspace"),""));
        assertEquals("true",Tab.str(Tab.obj(prefs.get("priceAxis")).get("bidAskLines"),""));
        assertEquals("false",Tab.str(Tab.obj(Tab.obj(prefs.get("workspaceAxes")).get("c1")).get("bidAskLines"),""));
        String result=new String(after.get("chart-views-v1.json"),UTF_8);
        assertTrue(result.contains("@ES|5")&&result.contains("103"));
        assertTrue(result.contains("c1:7/@MNQ|5")&&result.contains("42"));
        assertTrue(result.contains("c1s1:7/@NQ|1")&&result.contains("38"));
        assertFalse(result.contains("92"));
    }

    @Test public void tabRoundTripKeepsOtherTabs() throws Exception {
        Live.flush();
        put("chart-v1","""
          {"lastSymbols":{"demo":"ES"},"lastTimeframeSeconds":300,"workspaceLayouts":{"main":"TWO_COLUMNS"},
           "workspaceCells":[{"id":"split1","symbols":{"demo":"NQ"},"timeframeSeconds":60}],"selectedWorkspace":"main"}
          """);
        put("indicators-v1","EMA");
        put("chart-drawings-v1","lines");
        put("chart-object-layers-v1","tree");
        Files.writeString(Snapshot.root.resolve(Tab.scoped("split1","indicators-v1.json")),"RSI");
        var download=Snapshot.decode(Tab.pack(0,"main"));
        put("chart-v1","""
          {"lastSymbols":{"demo":"CL"},"extraCharts":[{"id":"t2","symbols":{"demo":"GC"},"timeframeSeconds":120}],"selectedWorkspace":"t2"}
          """);
        put("indicators-v1","untouched");
        selected="t2";
        var old=Snapshot.capture(0);
        var result=Tab.transplant(download.files(),old,selected);
        Live.apply(selected,old,new Snapshot.Data(0,result));
        assertEquals(1,installs.get());
        assertEquals("CL",Tab.str(Tab.obj(Tab.prefs(result).get("lastSymbols")).get("demo"),""));
        var restored=Tab.transplant(result,Map.of(),"main");
        assertArrayEquals(bytes("EMA"), restored.get("indicators-v1.json"));
    }
    @Test public void snapshotNeverContainsAccountOrTradeData() throws Exception {
        for (String name : Arrays.asList("credentials-v1","account-risk-v1","workspace-accounts-v1","trading-preferences-v1",
                "positions","community-login","api-budget","chart-v1","theme-v1","indicator-library-v1")) put(name,"{}");
        assertEquals(1,Snapshot.capture(0).size());
        assertEquals(3,Snapshot.capture(3).size());
        assertFalse(Snapshot.allowed("../chart-v1.json",3));
        assertFalse(Snapshot.allowed("community-login.dpapi",3));
        assertThrows(IOException.class,()->Snapshot.decode(Snapshot.encode(3,Map.of("credentials-v1.json",bytes("{}")))));
    }
    @Test public void malformedOrStaleLayoutCannotInstall() throws Exception {
        var valid=Map.of(Tab.PREF,bytes("{}"));
        var blob=Snapshot.encode(0,valid);
        blob[12]^=1;
        assertThrows(IOException.class,()->Snapshot.decode(blob));
        assertThrows(IOException.class,()->Live.apply("main",valid,new Snapshot.Data(0,Map.of("theme-v1.json",bytes("{}")))));
        selected="t2";
        assertThrows(IOException.class,()->Live.apply("main",valid,new Snapshot.Data(0,valid)));
        assertEquals(0,installs.get());
    }
    @Test public void signOutClearsAutoSaveAndSession() {
        assertFalse(Layouts.timer.isRunning());
        assertEquals(1_800_000,Layouts.timer.getDelay());
        Layouts.bound.put("main",new Layouts.Binding(new Layouts.Item("name","revision","",1),0,true));
        Layouts.timer.start();
        Live.stop();
        assertNull(Community.token);
        assertFalse(Layouts.timer.isRunning());
        assertTrue(Layouts.bound.isEmpty());
    }
}
