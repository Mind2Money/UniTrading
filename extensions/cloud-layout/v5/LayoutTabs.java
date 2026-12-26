package com.unitrading.license;

import java.io.IOException;
import java.nio.file.Files;
import java.util.*;
import javax.swing.SwingUtilities;

/** Windows title bar bridge. UI entries never contain login tokens or layout share codes. */
public final class LayoutTabs {
    private LayoutTabs() {}
    public record Entry(String title,String revision,boolean favorite,long session) {}
    static final Map<String,String> copies=new HashMap<>();
    private static volatile long generation;
    public static boolean signedIn(){return Community.token!=null;}

    public static long activeSession(){return signedIn()?generation:-1;}
    public static String owner(){return signedIn()?Community.account:"";}
    public static byte[] aliases(long expected,byte[] body)throws Exception{
        String key=Community.token;
        if(key==null || expected!=generation)throw new IOException("登录已过期");
        byte[] response=Layouts.send("subaccount-aliases",key,body);
        if(expected!=generation || !key.equals(Community.token))throw new IOException("登录已过期");
        return response;
    }
    public static final class TemplateError extends IOException {
        public final int status;
        TemplateError(int status){this.status=status;}
    }
    public static byte[] drawingTemplates(long expected, byte[] body)throws Exception{
        String key=Community.token;
        if(key==null || expected!=generation)throw new TemplateError(401);
        byte[] response=Layouts.send("drawing-templates",key,body);
        if(expected!=generation || !key.equals(Community.token))throw new TemplateError(401);
        return response;
    }
    public static final class PineError extends IOException {
        public final int status;
        PineError(int status){this.status=status;}
    }
    public static byte[] pine(long expected,String op,byte[] body)throws Exception{
        if(!Set.of("pine-social","pine-media","pine-index","pine-get","pine-publish","pine-delete","pine-seal","pine-trust",
            "pine-license","pine-members","pine-grant","pine-revoke").contains(op))throw new PineError(400);
        String key=Community.token;
        if(key==null||expected!=generation)throw new PineError(401);
        return Layouts.send(op,key,body);
    }

    static void reset(){
        generation++;
        copies.clear();
        Live.namesChanged();
    }
    public static void closed(String tab){
        copies.remove(tab);
        Layouts.bound.remove(tab);
        Layouts.hashes.remove(tab);
        Live.forgetTab(tab);
        if(Layouts.bound.values().stream().noneMatch(Layouts.Binding::auto))Layouts.timer.stop();
        Live.namesChanged();
    }
    static void attach(String tab,Layouts.Item item,int flags,boolean auto){
        copies.remove(tab);
        Layouts.bound.entrySet().removeIf(e->{
            if(e.getKey().equals(tab)||!e.getValue().item().title().equals(item.title()))return false;
            copies.remove(e.getKey());
            return true;
        });
        Layouts.hashes.remove(tab);
        Layouts.bound.put(tab,new Layouts.Binding(item,flags,false));
        Live.linksChanged();
    }
    public static void template(String to,String name){
        closed(to);
        copies.put(to,"模板 · "+name);
        Live.namesChanged();
    }
    public static void copied(String from,String to){
        // A duplicate is unbound. Leave its tab unnamed until the user saves it.
        closed(to);
    }

    static List<Entry> parse(String text,List<String> recent,long session)throws IOException{
        Snapshot.require(text.startsWith("UT4\n"));
        var entries=new ArrayList<Entry>();
        for(String line:text.substring(4).split("\n")){
            if(line.isBlank())continue;
            String[] fields=line.split("\t",-1);
            Snapshot.require(fields.length>=4 && fields[1].matches("[0-9a-f]{24}") && !fields[0].isBlank());
            entries.add(new Entry(fields[0],fields[1],fields.length>6&&fields[6].equals("1"),session));
        }
        entries.sort(Comparator.comparing(Entry::favorite).reversed().thenComparingInt(e->{
            int index=recent.indexOf(e.title());return index<0?Integer.MAX_VALUE:index;
        }));
        return entries;
    }
    public static List<Entry> list()throws Exception{
        long session=generation;
        String token=Community.token, user=Community.account;
        if(token==null||user==null)return List.of();
        String name=user.toLowerCase(Locale.ROOT);
        String text=Layouts.fetchIndex(token,Snapshot.root.resolve("ut-stars-"+name+".txt"));
        List<String> recent=List.of();
        try{recent=Files.readAllLines(Snapshot.root.resolve("ut-recent-"+name+".txt"));}catch(IOException ignored){}
        Snapshot.require(session==generation && token.equals(Community.token));
        return parse(text,recent,session);
    }

    public record Prepared(String from,String to,Entry entry,Map<String,byte[]> before,Map<String,byte[]> after,int flags){}
    public static Prepared prepare(String from,String to,Entry entry)throws Exception{
        String token=Community.token;
        Snapshot.require(token!=null && generation==entry.session());
        var item=new Layouts.Item(entry.title(),entry.revision(),"",0);
        var source=Snapshot.decode(Layouts.call("get"+item.query(),token,new byte[0]));
        Snapshot.require(generation==entry.session()&&token.equals(Community.token));
        Live.flush();
        var before=Snapshot.capture(0);
        Snapshot.require(from.equals(Tab.str(Tab.prefs(before).get("selectedWorkspace"),"main")));
        return new Prepared(from,to,entry,before,Tab.append(source.files(),before,to),source.flags());
    }
    public static void install(Prepared p)throws Exception{
        Snapshot.require(SwingUtilities.isEventDispatchThread() && signedIn() && generation==p.entry().session()
            && !Layouts.busy && p.from().equals(Live.id()));
        var item=new Layouts.Item(p.entry().title(),p.entry().revision(),"",0);
        Snapshot.require(Layouts.bound.values().stream().noneMatch(b->b.item().title().equals(item.title())));
        Live.apply(p.from(),p.before(),new Snapshot.Data(0,p.after()));
        attach(p.to(),item,p.flags(),false);
        try{
            var file=Snapshot.root.resolve("ut-recent-"+Community.account.toLowerCase(Locale.ROOT)+".txt");
            var names=new LinkedHashSet<String>();names.add(item.title());
            if(Files.isRegularFile(file))names.addAll(Files.readAllLines(file));
            Snapshot.atomic(file,String.join("\n",names.stream().limit(20).toList()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }catch(IOException ignored){}
    }
}
