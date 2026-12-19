package com.unitrading.license;
import com.unitrading.app.*;
import androidx.compose.runtime.*;
import java.lang.reflect.*;
import java.io.*;
import java.util.*;
import javax.swing.*;
import kotlin.*;
import kotlin.coroutines.*;
import kotlinx.coroutines.*;
import kotlin.jvm.functions.Function1;

public final class Live {
 static volatile TradingRuntime runtime;
 public static volatile MutableState<String> selected;
 static final MutableState<Integer> generation=SnapshotStateKt.mutableStateOf(0,SnapshotStateKt.structuralEqualityPolicy());
 public static void begin(TradingRuntime rt,Composer c){
    runtime=rt;
    c.startMovableGroup(12882155,generation.getValue());
 }
 static String id(){
    String id=selected!=null?selected.getValue():runtime.getChartPreferences().getPreferences().getValue().getSelectedWorkspace();
    return id==null?"main":id;
 }
 static void flush()throws Exception{
    TradingRuntime r=runtime;
    if(r==null || r.getDesktopWorkspaceSaver()==null)throw new IOException("请先打开交易图表并等待加载完成");
    var saver=r.getDesktopWorkspaceSaver();
    if(!Boolean.TRUE.equals(BuildersKt.runBlocking(Dispatchers.getMain(),(scope,cont)->saver.invoke((Continuation)cont))))throw new IOException("工作区未能保存");
    if(!Boolean.TRUE.equals(BuildersKt.runBlocking(Dispatchers.getMain(),(scope,cont)->r.flushChartDrawings((Continuation)cont))))throw new IOException("绘图未能保存");
 }
 static Field field(String name)throws Exception{
    Field f=TradingRuntime.class.getDeclaredField(name); f.setAccessible(true);return f;
 }
 static void reload()throws Exception{
    TradingRuntime rt=runtime;
    for(String key:"chartPreferences indicators indicatorLibrary chartViews drawingLibrary globalDrawings drawings chartTemplates marketWatch desktopLayout".split(" ")){
        var method=TradingRuntime.class.getDeclaredMethod(key+"_delegate$lambda$0",TradingRuntime.class);
        method.setAccessible(true);
        field(key+"$delegate").set(rt,LazyKt.lazy(()->{
            try{return method.invoke(null,rt);}catch(Exception e){throw new IllegalStateException(e);}
        }));
    }
    for(String key:"chartIndicatorControllers chartDrawingControllers layoutDrawingLibraries chartObjectLayers chartUndoControllers".split(" "))
        ((Map<?,?>)field(key).get(rt)).clear();
    if(rt.getChartPreferences().getError().getValue()!=null)throw new IOException("布局设置格式不兼容");
    var store=(SnapshotStore)field("store").get(rt);
    rt.getTheme().getSettings().setValue(new ThemeController(store).getSettings().getValue());
    selected=null;generation.setValue(generation.getValue()+1);
 }
 static void apply(Snapshot.Data data)throws Exception{
    var original=Snapshot.capture(data.flags());
    try{
        Snapshot.replace(data);
        reload();
    }catch(Exception ex){
        Snapshot.replace(new Snapshot.Data(data.flags(),original));
        reload();throw ex;
    }
 }
}
