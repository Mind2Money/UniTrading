package com.unitrading.license;
import java.nio.file.*;
import java.util.*;
import com.unitrading.DesktopSnapshotStore;
class Round {
 static String login(String user)throws Exception{
    String data="name="+user+"&password=example12345678";
    check(Community.post("activate","name="+user+"&password=temporary-sample&new_password=example12345678",null).length()==43);
    return Community.post("login",data,null);
 }
 static byte[] call(String op,String token)throws Exception{return Layouts.call(op,token,new byte[0]);}
 static void check(boolean good){if(!good)throw new AssertionError();}
 public static void main(String[] args)throws Exception{
   var a=Files.createTempDirectory("NQ");
   var b=Files.createTempDirectory("ES");
   var store=new DesktopSnapshotStore(a);
   var target=new DesktopSnapshotStore(b);
   Snapshot.startup(a);
   for(String k:List.of("chart-v1","chart-6162-chart-object-layers-v1","chart-6162-chart-drawings-v1","chart-drawing-tools-v1","chart-views-v1","indicators-v1","indicator-library-v1","chart-templates-v1","theme-v1","market-watch-v1","desktop-layout-v1"))store.write(k,"{\"order\":[\"NQ\",\"ES\"]}");
   store.write("credentials-v1","excluded");
   store.write("workspace-accounts-v1","excluded");
   store.write("trading-preferences-v1","excluded");
   var files=Snapshot.capture(3);
   check(files.size()==11 && Snapshot.capture(0).size()==7);
   byte[] data=Snapshot.encode(3,files);
   String x=login("seller1"),y=login("seller2");
   var item=new Layouts.Item("多品种 NQ","", "",0);
   check(new String(Layouts.call("save"+item.query(),x,data)).equals("SAVED"));
   check(new String(call("list",y)).equals("UT2\n"));
   String rev=new String(call("list",x)).split("\t")[1];
   item=new Layouts.Item(item.title(),rev,"",0);
   try{call("get"+item.query(),y);throw new AssertionError();}catch(java.io.IOException ok){}
   Snapshot.startup(b);
   target.write("credentials-v1","untouched");target.write("chart-v1","previous");
   Snapshot.atomic(Snapshot.pending(),call("get"+item.query(),x));Snapshot.apply();
   for(String k:files.keySet())check(Arrays.equals(files.get(k),Files.readAllBytes(b.resolve(k))));
   check(target.read("credentials-v1").equals("untouched"));
   Snapshot.atomic(Snapshot.pending(),Files.readAllBytes(Snapshot.backup()));Snapshot.apply();
   check(target.read("chart-v1").equals("previous") && Snapshot.capture(3).size()==1);
   check(new String(Layouts.call("save"+item.query(),x,data)).equals("SAVED"));
   try{Layouts.call("save"+item.query(),x,data);throw new AssertionError();}catch(java.io.IOException ok){}
   rev=new String(call("list",x)).split("\t")[1];
   check(new String(call("delete"+new Layouts.Item(item.title(),rev,"",0).query(),x)).equals("DELETED"));
   check(new String(call("list",x)).equals("UT2\n"));
   data[8]^=1;
   try{Snapshot.decode(data);throw new AssertionError();}catch(java.io.IOException ok){}
   System.out.println("ROUND TRIP OK");
 }
}
