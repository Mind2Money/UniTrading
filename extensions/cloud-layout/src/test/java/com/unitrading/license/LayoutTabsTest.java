package com.unitrading.license;
import org.junit.Test;
import java.util.*;
import java.io.IOException;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

public class LayoutTabsTest {
    private byte[] data(String s){return s.getBytes(UTF_8);}
    @Test public void appendKeepsSourceTabsAndSharedPreferences() throws Exception {
        var before=Map.of(Tab.PREF,data("""
            {"lastSymbols":{"demo":"ES"},"workspaceOrder":["c1","main"],"selectedWorkspace":"main",
             "extraCharts":[{"id":"c1","symbols":{"demo":"GC"},"timeframeSeconds":60}],
             "chartTimeZone":"UTC","priceAxis":{"left":true},"workspaceLayouts":{"c1":"SINGLE"}}
            """),"chart-views-v1.json",data("local views"),"chart-drawings-v1.json",data("local drawings"));
        var template=Map.of(Tab.PREF,data("""
            {"lastSymbols":{"demo":"MNQ"},"lastTimeframeSeconds":300,"workspaceLayouts":{"main":"TWO_COLUMNS"},
             "workspaceCells":[{"id":"split1","symbols":{"demo":"NQ"},"timeframeSeconds":60}],
             "workspaceSelections":{"main":"split1"},"chartTimeZone":"CHICAGO","priceAxis":{"inverted":true}}
            """),"chart-views-v1.json",data("remote views"),"theme-v1.json",data("foreign theme"),
            "chart-drawings-v1.json",data("cloud lines"),Tab.scoped("split1","indicators-v1.json"),data("chart 2"));
        var result=Tab.append(template,before,"c2");
        var prefs=Tab.prefs(result);
        assertEquals("c2",Tab.str(prefs.get("selectedWorkspace"),""));
        assertEquals("[\"c1\",\"main\",\"c2\"]",prefs.get("workspaceOrder").toString());
        assertEquals("UTC",Tab.str(prefs.get("chartTimeZone"),""));
        assertEquals("{\"left\":true}",prefs.get("priceAxis").toString());
        assertEquals("{\"inverted\":true}",Tab.obj(prefs.get("workspaceAxes")).get("c2").toString());
        assertEquals("c2s1",Tab.str(Tab.obj(prefs.get("workspaceSelections")).get("c2"),""));
        assertEquals("SINGLE",Tab.str(Tab.obj(prefs.get("workspaceLayouts")).get("c1"),""));
        assertEquals(2,Tab.array(prefs.get("extraCharts")).size());
        assertArrayEquals(data("chart 2"),result.get(Tab.scoped("c2s1","indicators-v1.json")));
        assertArrayEquals(data("cloud lines"),result.get(Tab.scoped("c2","chart-drawings-v1.json")));
        assertArrayEquals(data("local drawings"),result.get("chart-drawings-v1.json"));
        assertArrayEquals(data("local views"),result.get("chart-views-v1.json"));
        assertFalse(result.containsKey("theme-v1.json"));
        assertThrows(IOException.class,()->Tab.append(template,before,"c1"));
        assertThrows(IOException.class,()->Tab.append(template,before,"main"));
    }
    @Test public void closedMainStaysClosedAndMaxTabsIsEnforced() throws Exception {
        var files=Map.of(Tab.PREF,data("{\"workspaceOrder\":[\"c1\"],\"extraCharts\":[{\"id\":\"c1\"}]}"));
        var tmpl=Map.of(Tab.PREF,data("{\"lastTimeframeSeconds\":60}"));
        var output=Tab.append(tmpl,files,"c2");
        for(int i=3;i<=8;i++)output=Tab.append(tmpl,output,"c"+i);
        assertFalse(Tab.prefs(output).get("workspaceOrder").toString().contains("main"));
        var full=output;
        assertThrows(IOException.class,()->Tab.append(tmpl,full,"c9"));
    }
    @Test public void favoriteThenRecentAndNoShareCodes() throws Exception{
        var entries=LayoutTabs.parse("UT4\n"+"A\t"+"1".repeat(24)+"\t1\t5\t\tsecret\t0\t0\n"+
            "B\t"+"2".repeat(24)+"\t1\t5\t\tsecret\t1\t0\n"+
            "C\t"+"3".repeat(24)+"\t1\t5\t\tsecret\t0\t0\n",List.of("C"),0);
        assertEquals(List.of("B","C","A"),entries.stream().map(LayoutTabs.Entry::title).toList());
        assertFalse(entries.toString().contains("secret"));
    }
    @Test public void closeAndReusedIdNeverRetainAnAutoSaveTarget(){
        Layouts.reset();
        try{
            LayoutTabs.attach("main",new Layouts.Item("Trend","a","",0),0,true);
            LayoutTabs.copied("main","c1");
            assertFalse(Layouts.bound.containsKey("c1"));
            assertFalse(LayoutTabs.copies.containsKey("c1"));
            assertEquals("Trend",Layouts.bound.get("main").item().title());
            LayoutTabs.closed("main");
            LayoutTabs.template("main","Gold");
            assertFalse(Layouts.bound.containsKey("main"));
            assertEquals("模板 · Gold",LayoutTabs.copies.get("main"));
            LayoutTabs.closed("main");
            assertFalse(LayoutTabs.copies.containsKey("main"));
        }finally{Layouts.reset();}
    }
}
