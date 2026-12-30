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
 static String toolCell(String id,String src,String dst){
    if(!id.startsWith("orderflow-"))return cell(id,src,dst);
    String raw=id.substring("orderflow-".length()).split("-",2)[0];
    if(!id.equals("orderflow-"+raw+"-"+raw))return null;
    String next=cell(raw,src,dst);
    return next==null?null:"orderflow-"+next+"-"+next;
 }
 static String file(String key,String src,String dst){
    if(key.equals("indicators-v1.json")||key.equals("chart-object-layers-v1.json")||key.equals("chart-drawings-v1.json")||key.startsWith("chart-drawing-image-"))
        return !src.equals("main")?null:dst.equals("main")?key:scoped(dst,key);
    if(!key.matches("chart-[a-f0-9]+-.*"))return null;
    int i=key.indexOf('-',6);
    String id=new String(HexFormat.of().parseHex(key.substring(6,i)),UTF_8);
    String name=key.substring(i+1);
    String target=toolCell(id,src,dst);
    if(target==null){
        for(String prefix:List.of("drawing-sync-layout-","drawing-chart-")){
            if(!id.startsWith(prefix))continue;
            int dash=id.lastIndexOf('-');
            if(dash<=prefix.length())continue;
            String sub=toolCell(id.substring(prefix.length(),dash),src,dst);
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
 static final List<String> DISPLAY=List.of("showChartWatermark","chartTimeZone","tradingDayDivider","axisColors","candleColors");
 static JsonObject display(Map<String,JsonElement> prefs,String id){
    var override=obj(prefs.get("workspaceDisplays")).get(id);
    if(!id.equals("main") && override!=null)prefs=obj(override);
    var values=new LinkedHashMap<String,JsonElement>();
    for(String key:DISPLAY)if(prefs.containsKey(key))values.put(key,prefs.get(key));
    return new JsonObject(values);
 }
 // A portable layout is one root. Missing fields in that root mean defaults, not
 // values left over from the recipient. Freeze legacy siblings before replacing main.
 static void installDisplay(Map<String,JsonElement> a,String src,Map<String,JsonElement> b,String dst){
    var incoming=display(a,src);
    var others=map(b.get("workspaceDisplays"));
    if(dst.equals("main")){
        var old=display(b,"main");
        for(var e:array(b.get("extraCharts"))){
            var id=str(obj(e).get("id"),"");
            if(!id.isEmpty())others.putIfAbsent(id,old);
        }
        for(String key:DISPLAY)b.remove(key);
        b.putAll(incoming);
    }else others.put(dst,incoming);
    if(!others.isEmpty())b.put("workspaceDisplays",new JsonObject(others));
 }
 static JsonObject axis(Map<String,JsonElement> prefs,String id){
    var own=obj(prefs.get("workspaceAxes")).get(id);
    if(own!=null)return obj(own);
    var fallback=map(prefs.get("priceAxis"));
    if(!id.equals("main"))fallback.remove("bidAskLines");
    return new JsonObject(fallback);
 }
 static void installAxes(Map<String,JsonElement> a,String src,Map<String,JsonElement> b,String dst){
    var incoming=axis(a,src);
    var previous=obj(b.get("priceAxis"));
    maps(a,b,src,dst,"workspaceAxes");
    var axes=map(b.get("workspaceAxes"));
    if(dst.equals("main")){
        axes.remove(dst);
        // An unconfigured sibling currently inherits the outgoing main scale.
        for(var e:array(b.get("extraCharts"))){
            var id=str(obj(e).get("id"),"");
            if(!id.isBlank()&&!axes.containsKey(id)){
                var fallback=map(previous);fallback.remove("bidAskLines");
                axes.put(id,new JsonObject(fallback));
            }
        }
        b.put("priceAxis",incoming);
    }else axes.put(dst,incoming);
    if(axes.isEmpty())b.remove("workspaceAxes");else b.put("workspaceAxes",new JsonObject(axes));
 }
 static void installSessions(Map<String,JsonElement> a,Map<String,JsonElement> b,String dst,boolean packing){
    if(packing){
        if(a.containsKey("chartSession"))b.put("chartSession",a.get("chartSession"));
        return;
    }
    String session=str(a.get("chartSession"),"ELECTRONIC");
    if(session.equals(str(b.get("chartSession"),"ELECTRONIC")))return;
    var sessions=map(b.get("chartSessions"));
    sessions.putIfAbsent(dst,val(session));
    for(var row:array(b.get("workspaceCells"))){
        String id=str(obj(row).get("id"),"");
        if(cell(id,dst,dst)!=null)sessions.putIfAbsent(id,val(session));
    }
    b.put("chartSessions",new JsonObject(sessions));
 }

 static final String VIEWS="chart-views-v1.json";
 static final java.util.regex.Pattern VIEW_PREFIX=java.util.regex.Pattern.compile("^(main|split[0-9]+|c[0-9]+(?:s[0-9]+)?)(?::([0-9]+))?/(.+)$");
 static JsonObject views(byte[] raw){
    if(raw!=null)try{return obj(Json.Default.parseToJsonElement(new String(raw,UTF_8)));}
    catch(IllegalArgumentException malformed){/* Ignore legacy data that cannot be imported. */}
    return new JsonObject(Map.of());
 }
 // The original chart has bare series keys. All other roots and split panes use id:epoch/series.
 static String moveView(String key,String src,String dst,String epoch){
    var match=VIEW_PREFIX.matcher(key);
    boolean scoped=match.matches();
    String id=cell(scoped?match.group(1):"main",src,dst);
    if(id==null||key.isBlank())return null;
    String series=scoped?match.group(3):key;
    if(id.equals("main"))return series;
    return id+":"+(scoped&&match.group(2)!=null?match.group(2):epoch)+"/"+series;
 }
 static void installViews(Map<String,byte[]> source,Map<String,byte[]> result,String src,String dst,String epoch,boolean packing){
    if(!source.containsKey(VIEWS))return;
    var incoming=new LinkedHashMap<String,JsonElement>();
    JsonElement count=null;
    for(var item:array(views(source.get(VIEWS)).get("views"))){
        var row=map(item);
        if(!(row.get("key") instanceof JsonPrimitive name) || !name.isString())continue;
        String key=moveView(str(row.get("key"),""),src,dst,epoch);
        if(key==null)continue;
        var bars=obj(row.get("view")).get("count");
        if(!(bars instanceof JsonPrimitive number) || number.isString())continue;
        try{
            double n=Double.parseDouble(str(bars,""));
            if(!Double.isFinite(n)||n<=0)continue;
        }catch(NumberFormatException ignored){continue;}
        row.put("key",val(key));
        incoming.remove(key); // If older epochs mapped to the same series, keep the last view.
        incoming.put(key,new JsonObject(row));count=bars;
    }
    if(incoming.isEmpty())return;
    var old=map(views(result.get(VIEWS)));
    var entries=new ArrayList<JsonElement>();
    for(var item:array(old.get("views"))){
        if(moveView(str(obj(item).get("key"),""),dst,dst,epoch)==null)entries.add(item);
    }
    entries.addAll(incoming.values());
    old.put("views",new JsonArray(entries));
    if(packing)old.put("count",count);
    result.put(VIEWS,new JsonObject(old).toString().getBytes(UTF_8));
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
    for(String k:"workspaceLayouts workspaceSelections workspaceRatios workspaceSync chartLegendCollapsed chartIndicatorListCollapsed indicatorPaneFractions chartStudyPanes chartOrderFlows chartMargins chartSessions chartStyles chartRangeTicks drawingLayoutEpochs".split(" "))maps(a,b,src,dst,k);
    var flowTabs=new ArrayList<>(array(b.get("orderFlowWorkspaces")));
    flowTabs.removeIf(v->v.equals(val(dst)));
    if(array(a.get("orderFlowWorkspaces")).contains(val(src)))flowTabs.add(val(dst));
    if(flowTabs.isEmpty())b.remove("orderFlowWorkspaces");else b.put("orderFlowWorkspaces",new JsonArray(flowTabs));
    for(String k:"favoriteMinutes customMinutes favoriteSeconds customSeconds legendCollapsed".split(" "))
        if(a.containsKey(k))b.put(k,a.get(k));
    installDisplay(a,src,b,dst);
    installAxes(a,src,b,dst);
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
        Snapshot.require(extras.stream().anyMatch(e->str(obj(e).get("id"),"").equals(dst)));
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
    boolean packing=!target.containsKey(PREF);
    installSessions(a,b,dst,packing);
    installViews(source,result,src,dst,str(obj(a.get("drawingLayoutEpochs")).get(src),"0"),packing);
    for(String key:List.of(scoped("drawing-sync-global","chart-drawings-v1.json"))){
        if(source.containsKey(key))result.put(key,source.get(key));
    }
    for(var e:source.entrySet())if(e.getKey().startsWith(scoped("drawing-sync-global","chart-drawing-image-")))result.put(e.getKey(),e.getValue());
    result.put(PREF,new JsonObject(b).toString().getBytes(UTF_8));
    return result;
 }
 // A new tab imports only the template's chart-specific state. Existing charts,
 // global drawing libraries, user preferences and accounts stay local.
 static Map<String,byte[]> append(Map<String,byte[]> source,Map<String,byte[]> target,String dst)throws IOException{
    var base=prefs(target);
    var order=new ArrayList<JsonElement>(array(base.get("workspaceOrder")));
    var extras=new ArrayList<JsonElement>(array(base.get("extraCharts")));
    Snapshot.require(dst.matches("c[1-9][0-9]*") && extras.size()<8 && target.containsKey(PREF));
    if(order.isEmpty()){
        order.add(val("main"));
        for(var e:extras)order.add(obj(e).get("id"));
    }
    for(var e:order)Snapshot.require(!dst.equals(str(e,"")));
    for(var e:extras)Snapshot.require(!dst.equals(str(obj(e).get("id"),"")));
    order.add(val(dst));
    extras.add(new JsonObject(Map.of("id",val(dst))));
    base.put("workspaceOrder",new JsonArray(order));
    base.put("extraCharts",new JsonArray(extras));
    var seed=new TreeMap<>(target);
    seed.put(PREF,new JsonObject(base).toString().getBytes(UTF_8));
    var src=prefs(source);
    String root=str(src.get("selectedWorkspace"),"main");
    Snapshot.require(root.equals("main")||root.matches("c[1-9][0-9]*"));
    var scoped=new TreeMap<String,byte[]>();
    for(var e:source.entrySet())
        if(e.getKey().equals(PREF)||e.getKey().equals(VIEWS)||file(e.getKey(),root,dst)!=null)scoped.put(e.getKey(),e.getValue());
    var result=transplant(scoped,seed,dst);
    var prefs=prefs(result);
    for(String global:"favoriteMinutes customMinutes favoriteSeconds customSeconds legendCollapsed".split(" ")){
        if(base.containsKey(global))prefs.put(global,base.get(global));else prefs.remove(global);
    }
    result.put(PREF,new JsonObject(prefs).toString().getBytes(UTF_8));
    return result;
 }
 static byte[] pack(int flags,String id)throws Exception{
    var all=Snapshot.capture(flags);
    Snapshot.require(all.containsKey(PREF));var prefs=prefs(all);
    var order=array(prefs.get("workspaceOrder"));
    Snapshot.require(order.isEmpty()||order.stream().anyMatch(e->id.equals(str(e,""))));
    prefs.put("selectedWorkspace",val(id));all.put(PREF,new JsonObject(prefs).toString().getBytes(UTF_8));
    var tab=transplant(all,Map.of(),"main");
    return Snapshot.encode(flags,tab);
 }
}
