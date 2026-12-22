package com.unitrading.license;
import com.unitrading.app.*;
import com.unitrading.DesktopSnapshotStore;
import java.nio.file.*;
import java.util.*;
public class VerifyLive{
 static void check(boolean b){if(!b)throw new AssertionError();}
 public static void main(String[] args)throws Exception{
    Path dir=Files.createTempDirectory("ut-live");
    Snapshot.startup(dir);
    var store=new DesktopSnapshotStore(dir);
    Live.start(new Live.Host() {
        public String selectedTab() {
            return Tab.str(Tab.prefs(Map.of(Tab.PREF,store.read("chart-v1").getBytes(java.nio.charset.StandardCharsets.UTF_8))).get("selectedWorkspace"),"main");
        }
        public boolean dark(boolean systemDark) { return systemDark; }
        public void save() {}
        public void install(String tab,Map<String,byte[]> before,Map<String,byte[]> after) throws Exception {
            Snapshot.replace(new Snapshot.Data(0,after));
        }
    });
    String a="""
    {"lastSymbols":{"demo":"ES"},"lastTimeframeSeconds":300,"workspaceLayouts":{"main":"TWO_COLUMNS"},"workspaceCells":[{"id":"split1","symbols":{"demo":"NQ"},"timeframeSeconds":60}],"selectedWorkspace":"main"}
    """;
    String b="""
    {"lastSymbols":{"demo":"CL"},"extraCharts":[{"id":"t2","symbols":{"demo":"GC"},"timeframeSeconds":120}],"selectedWorkspace":"t2"}
    """;
    store.write("chart-v1",a);
    Live.flush();
    System.out.println(Live.id());
    store.write("indicators-v1","EMA");
    store.write(Tab.scoped("split1","indicators-v1"),"RSI");
    store.write("chart-drawings-v1","two lines");
    store.write("chart-object-layers-v1","tree");
    var data=Snapshot.decode(Tab.pack(0,"main"));
    store.write("chart-v1",b);store.write("indicators-v1","CL-original");
    var target=Tab.transplant(data.files(),Snapshot.capture(0),"t2");
    Live.apply("t2",Snapshot.capture(0),new Snapshot.Data(0,target));
    check(Tab.str(Tab.obj(Tab.prefs(target).get("lastSymbols")).get("demo"),"").equals("CL"));
    check(Live.id().equals("t2"));check(store.read("indicators-v1").equals("CL-original"));
    check(store.read(Tab.scoped("t2s1","indicators-v1")).equals("RSI"));
    check(store.read(Tab.scoped("t2","chart-object-layers-v1")).equals("tree"));
    check(store.read(Tab.scoped("t2","chart-drawings-v1")).equals("two lines"));
    var round=Snapshot.decode(Tab.pack(0,"t2"));
    check(new String(round.files().get("indicators-v1.json")).equals("EMA"));
    System.out.println("LIVE OK");
 }
}
