package com.unitrading.license;
import java.util.*;
import java.io.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import kotlinx.serialization.json.*;

final class Tab {
 static final String PREF="chart-v1.json";
 static JsonObject obj(Object o){return o instanceof JsonObject j?j:new JsonObject(Map.of());}
 static Map<String,JsonElement> map(Object o){return new LinkedHashMap<>(obj(o));}
 static JsonArray array(Object o){return o instanceof JsonArray a?a:new JsonArray(List.of());}
 static String str(Object o,String d){return o instanceof JsonPrimitive p&&!(p instanceof JsonNull)?p.getContent():d;}
 static JsonElement val(String s){return JsonElementKt.JsonPrimitive(s);}
 static Map<String,JsonElement> prefs(Map<String,byte[]> files){
    return map(Json.Default.parseToJsonElement(new String(files.getOrDefault(PREF,"{}".getBytes(UTF_8)),UTF_8)));
 }
 static String cell(String id,String from,String to){
    if(id.equals(from))return to;
    String prefix=from.equals("main")?"split":from+"s";
    if(id.startsWith(prefix)&&id.substring(prefix.length()).matches("[0-9]+"))
        return (to.equals("main")?"split":to+"s")+id.substring(prefix.length());
    return null;
 }
 static String file(String key,String src,String dst){
    if(key.equals("indicators-v1.json")||key.equals("chart-object-layers-v1.json")||key.equals("chart-drawings-v1.json")||key.startsWith("chart-drawing-image-"))
        return !src.equals("main")?null:dst.equals("main")?key:scoped(dst,key);
    if(!key.matches("chart-[a-f0-9]+-.*"))return null;
    int i=key.indexOf('-',6);
    String id=new String(HexFormat.of().parseHex(key.substring(6,i)),UTF_8);
    String name=key.substring(i+1);
    String target=cell(id,src,dst);
    if(target==null){
        for(String prefix:List.of("drawing-sync-layout-","drawing-chart-")){
            if(!id.startsWith(prefix))continue;
            int dash=id.lastIndexOf('-');
            if(dash<=prefix.length())continue;
            String sub=cell(id.substring(prefix.length(),dash),src,dst);
            if(sub!=null)target=prefix+sub+id.substring(dash);
        }
    }
    if(target==null)return null;
    return target.equals("main")?name:scoped(target,name);
 }
 static String scoped(String id,String key){return "chart-"+HexFormat.of().formatHex(id.getBytes(UTF_8))+"-"+key;}
 static void maps(Map<String,JsonElement> a,Map<String,JsonElement> b,String src,String dst,String key){
    var m=map(b.get(key));
    m.keySet().removeIf(k->cell(k,dst,dst)!=null);
    obj(a.get(key)).forEach((k,v)->{
        String id=cell(k,src,dst);
        if(id!=null){
            String pick=cell(str(v,""),src,dst);
            m.put(id,key.equals("workspaceSelections")&&pick!=null?val(pick):v);
        }
    });
    b.put(key,new JsonObject(m));
 }
 static Map<String,byte[]> transplant(Map<String,byte[]> source,Map<String,byte[]> target,String dst)throws IOException{
    var a=prefs(source);var b=prefs(target);
    String src=str(a.get("selectedWorkspace"),"main");
    Snapshot.require(source.containsKey(PREF)&&!src.isBlank()&&!dst.isBlank());
    var result=new TreeMap<>(target);
    result.keySet().removeIf(k->file(k,dst,dst)!=null);
    source.forEach((k,v)->{
        String name=file(k,src,dst);
        if(name!=null)result.put(name,v);
        else if(k.matches("(chart-drawing-tools|indicator-library|market-watch|theme|chart-templates)-v1.json"))result.put(k,v);
    });
    for(String k:"workspaceLayouts workspaceSelections workspaceRatios workspaceSync chartLegendCollapsed chartIndicatorListCollapsed indicatorPaneFractions chartSessions chartStyles chartRangeTicks drawingLayoutEpochs".split(" "))maps(a,b,src,dst,k);
    for(String k:"favoriteMinutes customMinutes favoriteSeconds customSeconds legendCollapsed priceAxis showChartWatermark chartTimeZone chartSession tradingDayDivider axisColors".split(" "))
        if(a.containsKey(k))b.put(k,a.get(k));
    var head=new LinkedHashMap<String,JsonElement>();
    if(src.equals("main")){
        head.put("symbols",obj(a.get("lastSymbols")));
        int seconds=Integer.parseInt(str(a.get("lastTimeframeSeconds"),"0"));
        if(seconds<=0)seconds=60*Integer.parseInt(str(a.get("lastTimeframeMinutes"),"1"));
        head.put("timeframeSeconds",JsonElementKt.JsonPrimitive(seconds));
    }else for(var e:array(a.get("extraCharts")))if(str(obj(e).get("id"),"").equals(src))head.putAll(obj(e));
    Snapshot.require(!head.isEmpty());
    if(dst.equals("main")){
        b.put("lastSymbols",obj(head.get("symbols")));
        b.put("lastTimeframeSeconds",head.getOrDefault("timeframeSeconds",JsonElementKt.JsonPrimitive(60)));
        b.remove("lastTimeframeMinutes");
    }else{
        var extras=new ArrayList<JsonElement>(array(b.get("extraCharts")));
        head.put("id",val(dst));
        extras.replaceAll(e->str(obj(e).get("id"),"").equals(dst)?new JsonObject(head):e);
        b.put("extraCharts",new JsonArray(extras));
    }
    var cells=new ArrayList<JsonElement>(array(b.get("workspaceCells")));
    cells.removeIf(e->cell(str(obj(e).get("id"),""),dst,dst)!=null);
    for(var e:array(a.get("workspaceCells"))){
        var slot=map(e);String id=cell(str(slot.get("id"),""),src,dst);
        if(id!=null){slot.put("id",val(id));cells.add(new JsonObject(slot));}
    }
    b.put("workspaceCells",new JsonArray(cells));b.put("selectedWorkspace",val(dst));
    for(String key:List.of("chart-views-v1.json",scoped("drawing-sync-global","chart-drawings-v1.json"))){
        if(source.containsKey(key))result.put(key,source.get(key));
    }
    for(var e:source.entrySet())if(e.getKey().startsWith(scoped("drawing-sync-global","chart-drawing-image-")))result.put(e.getKey(),e.getValue());
    result.put(PREF,new JsonObject(b).toString().getBytes(UTF_8));
    return result;
 }
 static byte[] pack(int flags,String id)throws Exception{
    var all=Snapshot.capture(flags);
    Snapshot.require(all.containsKey(PREF));var prefs=prefs(all);prefs.put("selectedWorkspace",val(id));all.put(PREF,new JsonObject(prefs).toString().getBytes(UTF_8));
    var tab=transplant(all,Map.of(),"main");
    return Snapshot.encode(flags,tab);
 }
}
