package com.unitrading.license;
import com.sun.jna.platform.win32.Crypt32Util;
import java.nio.file.*;
import static java.nio.charset.StandardCharsets.UTF_8;
final class Session {
 static Path path(){return Snapshot.root.resolve("community-login.dpapi");}
 static void clear(){
   try{Files.deleteIfExists(path());}catch(Exception e){javax.swing.JOptionPane.showMessageDialog(null,"未能清除本机登录记录，请检查文件权限");}
 }
 static boolean remember(String user,String token){
   clear();
   try{Files.createDirectories(Snapshot.root);Snapshot.atomic(path(),Crypt32Util.cryptProtectData((user+"\n"+token).getBytes(UTF_8)));return true;}
   catch(Throwable ex){return false;}
 }
 static void start(){
   if(!Files.isRegularFile(path()))return;
   try{
    String[] pair=new String(Crypt32Util.cryptUnprotectData(Files.readAllBytes(path())),UTF_8).split("\n");
    if(pair.length==2 && pair[1].matches("[A-Za-z0-9_-]{43}")){
     Community.account=pair[0];Community.token=pair[1];
    }
   }catch(Throwable ignored){}
 }
}
