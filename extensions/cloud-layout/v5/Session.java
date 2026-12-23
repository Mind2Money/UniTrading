package com.unitrading.license;
import com.sun.jna.platform.win32.Crypt32Util;
import java.nio.file.*;
import static java.nio.charset.StandardCharsets.UTF_8;
final class Session {
 static Snapshot.LoginVault vault;
 static Path path(){return Snapshot.root.resolve(vault==null?"community-login.dpapi":"community-login.keychain");}
 static void clear(){
   try{if(Files.deleteIfExists(path()) && vault!=null)vault.forget();}catch(Exception e){javax.swing.JOptionPane.showMessageDialog(null,"未能清除本机登录记录，请检查文件权限");}
 }
 static boolean remember(String user,String token){
   clear();
   try{Files.createDirectories(Snapshot.root);var plain=(user+"\n"+token).getBytes(UTF_8);
     try{Snapshot.atomic(path(),vault==null?Crypt32Util.cryptProtectData(plain):vault.seal(plain));return true;}
     finally{java.util.Arrays.fill(plain,(byte)0);}}
   catch(Throwable ex){return false;}
 }
 static void start(){
   if(!Files.isRegularFile(path()))return;
   try{
    var bytes=Files.readAllBytes(path());
    var plain=vault==null?Crypt32Util.cryptUnprotectData(bytes):vault.open(bytes);
    String[] pair;
    try{pair=new String(plain,UTF_8).split("\n");}finally{java.util.Arrays.fill(plain,(byte)0);}
    if(pair.length==2 && pair[1].matches("[A-Za-z0-9_-]{43}")){
     Community.account=pair[0];Community.token=pair[1];
    }
   }catch(Throwable ignored){}
 }
}
