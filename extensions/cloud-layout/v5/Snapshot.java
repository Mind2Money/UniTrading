package com.unitrading.license;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import java.security.MessageDigest;
import javax.swing.JOptionPane;

public final class Snapshot {
    static Path root;
    static final int MAX=48*1024*1024, CLOUD=8*1024*1024;
    static final String CORE="chart|desktop-layout|indicators|chart-views|chart-drawing-tools|chart-drawings|chart-object-layers";
    static boolean allowed(String file,int flags){
        if(file.length()>240)return false;
        return file.matches("(chart-[0-9a-f]+-)?(("+CORE+")-v1|chart-drawing-image-[a-zA-Z0-9_-]+)\\.json")
            || ((flags&1)!=0 && file.matches("(indicator-library|chart-templates)-v1\\.json"))
            || ((flags&2)!=0 && file.matches("(market-watch|theme)-v1\\.json"));
    }
    static void require(boolean ok)throws IOException{
        if(!ok)throw new IOException("布局损坏、超限或版本不兼容");
    }
    static SortedMap<String,byte[]> capture(int flags)throws IOException{
        var map=new TreeMap<String,byte[]>();
        int left=MAX;
        try(var files=Files.list(root)){
            for(Path p:files.toList()){
                String name=p.getFileName().toString();
                if(!allowed(name,flags))continue;
                require(Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)&&Files.size(p)<=left&&map.size()<2000);
                byte[] b=Files.readAllBytes(p);
                left-=b.length;require(left>=0);map.put(name,b);
            }
        }
        return map;
    }
    static byte[] hash(byte[] b){
        try{return MessageDigest.getInstance("SHA-256").digest(b);}
        catch(Exception e){throw new IllegalStateException(e);}
    }
    static byte[] encode(int flags,Map<String,byte[]> files)throws IOException{
        var buf=new ByteArrayOutputStream();
        buf.writeBytes(new byte[]{85,84,76,51});
        try(var out=new DataOutputStream(new GZIPOutputStream(buf))){
            out.writeInt(flags);out.writeInt(files.size());
            for(var ent:files.entrySet()){
                out.writeUTF(ent.getKey());out.writeInt(ent.getValue().length);out.write(ent.getValue());
            }
        }
        buf.writeBytes(hash(buf.toByteArray()));return buf.toByteArray();
    }
    record Data(int flags,Map<String,byte[]> files){}
    static Data decode(byte[] raw)throws IOException{
        int n=raw.length-32;
        require(n>4 && new String(raw,0,4,java.nio.charset.StandardCharsets.US_ASCII).matches("UTL[23]")
                && MessageDigest.isEqual(hash(Arrays.copyOf(raw,n)),Arrays.copyOfRange(raw,n,raw.length)));
        try(var in=new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(raw,4,n-4)))){
            int flags=in.readInt(), count=in.readInt(),left=MAX;
            require(flags>=0&&flags<=3&&count>=0&&count<=2000);
            var files=new TreeMap<String,byte[]>(String.CASE_INSENSITIVE_ORDER);
            while(count-->0){
                String key=in.readUTF();int size=in.readInt();
                require(allowed(key,flags)&&size>=0&&size<=left&&!files.containsKey(key));
                byte[] b=in.readNBytes(size);require(b.length==size);left-=size;
                files.put(key,b);
            }
            require(in.read()==-1);return new Data(flags,files);
        }
    }
    static void atomic(Path p,byte[] b)throws IOException{
        Path t=Files.createTempFile(root,"ut-layout-",".tmp");
        try{Files.write(t,b);Files.move(t,p,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
        finally{Files.deleteIfExists(t);}
    }
    static Path pending(){return root.resolve("ut-layout.pending");}
    static Path backup(){return root.resolve("ut-layout.previous");}
    static void replace(Data data)throws IOException{
        var old=capture(data.flags());
        for(var e:data.files().entrySet())atomic(root.resolve(e.getKey()),e.getValue());
        for(String k:old.keySet())if(!data.files().containsKey(k))Files.deleteIfExists(root.resolve(k));
    }
    static void apply()throws IOException{
        Path journal=root.resolve("ut-layout.applying");
        if(Files.exists(journal)){
            replace(decode(Files.readAllBytes(backup())));
            Files.deleteIfExists(pending());Files.delete(journal);
            throw new IOException("已撤回上次未完成的恢复");
        }
        if(!Files.exists(pending()))return;
        Data next=decode(Files.readAllBytes(pending()));
        atomic(backup(),encode(next.flags(),capture(next.flags())));
        Files.createFile(journal);
        try{
            replace(next);Files.delete(pending());Files.delete(journal);
        }catch(IOException ex){
            replace(decode(Files.readAllBytes(backup())));Files.deleteIfExists(pending());Files.delete(journal);throw ex;
        }
    }
    public interface LoginVault {
        byte[] seal(byte[] plain);
        byte[] open(byte[] sealed);
        void forget();
    }
    public static void startup(Path dir){ startup(dir,null); }
    public static void startup(Path dir,LoginVault vault){
        Session.vault=vault;
        root=dir;Session.start();
        try{apply();}
        catch(Exception e){
            JOptionPane.showMessageDialog(null,"布局恢复失败，请关闭其他实例并检查数据目录。\n"+e.getMessage()+"\n"+dir,"UniTrading",JOptionPane.ERROR_MESSAGE);
        }
    }
}
