package com.unitrading.license;

import javax.swing.*;
import java.awt.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import static java.nio.charset.StandardCharsets.UTF_8;

public final class Layouts extends JDialog {
    static Layouts current;

    static void open(String selected, Window owner, Rectangle anchor) {
        if (current != null && current.isDisplayable()) {
            if(current.editing && busy)return;
            boolean toggle = java.util.Objects.equals(current.token,Community.token) && current.tab.equals(selected);
            current.dispose();
            if (toggle) return;
        }
        current = new Layouts(selected, owner, anchor);
        current.setVisible(true);
        current.reload("云端布局");
    }
    final Look ui=new Look();
    final String token=Community.token;
    final String account=Community.account==null?"":Community.account.toLowerCase(java.util.Locale.ROOT);
    final java.util.Set<String> archived=new java.util.HashSet<>();
    final JTextField name=new JTextField(22);
    final JCheckBox library=ui.option("指标收藏、模板和自编 Pine 源码",true);
    final JCheckBox theme=ui.option("自选列表与主题配色",true);
    final java.util.Set<String> favorites=new java.util.HashSet<>();
    Path stars(){return Snapshot.root.resolve("ut-stars-"+account+".txt");}
    void favorite(){
        Item item=list.getSelectedValue();if(item==null)return;
        boolean add=!favorites.contains(item.title);
        String value=add?"1":"0";
        work(()->new String(call("favorite"+item.query()+"&on="+value,token,new byte[0]),UTF_8),result->{
            if(!value.equals(result)){status.setText("操作未完成，收藏状态不明");return;}
            if(add)favorites.add(item.title);else favorites.remove(item.title);
            status.setText(add?"已收藏":"已取消收藏");renderMenu();
        });
    }
    static String fetchIndex(String token,Path legacy)throws Exception{
        if(Files.isRegularFile(legacy)){
            var reply=call("migrate-stars",token,Files.readAllBytes(legacy));
            if(!"OK".equals(new String(reply,UTF_8)))throw new IOException("收藏迁移未完成");
            Files.move(legacy,legacy.resolveSibling(legacy.getFileName()+".migrated"),StandardCopyOption.REPLACE_EXISTING);
        }
        return new String(call("index",token,new byte[0]),UTF_8);
    }
    final JLabel status=new JLabel(" ");
    final DefaultListModel<Item> model=new DefaultListModel<>();
    final JList<Item> list=new JList<>(model);
    final JPanel content=new JPanel(new BorderLayout(10,10));
    record Item(String title,String revision,String date,int bytes){
        public String toString(){return title+"     ·     "+date+"     ·     "+(bytes+1023)/1024+" KB";}
        String query(){return "?name="+URLEncoder.encode(title,UTF_8)+"&rev="+revision;}
    }
    static byte[] call(String op,String token,byte[] body)throws Exception{
        return send("layout-"+op,token,body);
    }
    static byte[] send(String route,String token,byte[] body)throws Exception{
        var c=(HttpURLConnection)URI.create(Community.BASE+route).toURL().openConnection();
        try{
            c.setInstanceFollowRedirects(false);c.setRequestMethod("POST");
            c.setRequestProperty("Authorization","Bearer "+token);
            c.setRequestProperty("Content-Type","application/octet-stream");
            c.setConnectTimeout(9000);c.setReadTimeout(35000);c.setDoOutput(true);
            c.setFixedLengthStreamingMode(body.length);
            try(var out=c.getOutputStream()){out.write(body);}
            int code=c.getResponseCode();
            if(code!=200 && route.equals("drawing-templates"))throw new LayoutTabs.TemplateError(code);
            if(code!=200 && route.startsWith("pine-"))throw new LayoutTabs.PineError(code);
            if(code!=200)throw new IOException(switch(code){
                case 401 -> "登录已过期，请在社区重新登录";
                case 404 -> "分享码无效、布局已删除或服务端未升级";
                case 409 -> "名称已存在或云端布局已更新";
                case 413,422 -> "超过云端限额，单份 8 MB，共 20 份 / 32 MB";
                case 429 -> route.startsWith("layout-save-now?") && c.getHeaderFieldInt("Retry-After",0)>0
                    ? "保存已达上限，"+c.getHeaderFieldInt("Retry-After",60)+" 秒后再试" : "请求较多，请稍后再试";
                default -> "请检查服务端升级和模板名称（HTTP "+code+"）";
            });
            try(var in=c.getInputStream()){
                byte[] b=in.readNBytes(Snapshot.CLOUD+1);Snapshot.require(b.length<=Snapshot.CLOUD);return b;
            }
        }finally{c.disconnect();}
    }
    void enableAll(Container p,boolean enabled){
        for(var child:p.getComponents()){
            child.setEnabled(enabled);
            if(child instanceof Container sub)enableAll(sub,enabled);
        }
        status.setEnabled(true);
    }
    <T> void work(Callable<T> task,Consumer<T> done){
        if(!java.util.Objects.equals(token,Community.token)){dispose();Community.open();return;}
        if(busy)return;busy=true;if(!full)enableAll(content,false);status.setText("正在同步，请稍候…");
        new SwingWorker<T,Void>(){
            protected T doInBackground()throws Exception{return task.call();}
            protected void done(){
                busy=false;enableAll(content,true);
                if(!isDisplayable()||!java.util.Objects.equals(token,Community.token)){dispose();return;}
                try{dialog(()->{try{done.accept(get());}catch(Exception ex){throw new RuntimeException(ex.getCause()==null?ex:ex.getCause());}});}
                catch(Exception e){if(e.getCause()!=null&&"登录已过期，请在社区重新登录".equals(e.getCause().getMessage())){Community.token=null;Session.clear();reset();dispose();Community.open();return;}status.setText("操作未完成  ·  "+(e.getCause()==null?e:e.getCause()).getMessage());}
            }
        }.execute();
    }
    record Binding(Item item,int flags,boolean auto){}
    static final java.util.Map<String,Binding> bound=new java.util.concurrent.ConcurrentHashMap<>();
    static final Timer timer=new Timer(1800000,e->automatic());
    static volatile boolean busy;
    static final java.util.Map<String,String> hashes=new java.util.concurrent.ConcurrentHashMap<>();
    static void reset(){cachedText=null;timer.stop();bound.clear();hashes.clear();LayoutTabs.reset();}
    static void schedule(){
        if(Community.token!=null && Community.account!=null && bound.values().stream().anyMatch(Binding::auto)){
            if(!timer.isRunning())timer.start();
        }else timer.stop();
    }
    static boolean setAutomatic(String id,Binding expected,boolean enabled){
        if(Community.token==null||Community.account==null||expected==null||bound.get(id)!=expected)return false;
        if(!bound.replace(id,expected,new Binding(expected.item,expected.flags,enabled)))return false;
        if(!enabled)hashes.remove(id);
        Live.linksChanged();
        return true;
    }
    static boolean permitted(String id,Binding b,String key,long epoch){
        return key!=null && key.equals(Community.token) && Community.account!=null &&
            epoch==LayoutTabs.activeSession() && b!=null && b.auto && bound.get(id)==b;
    }
    static String digest(byte[] data)throws Exception{
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(data));
    }
    interface Push { Item send(Item item,byte[] payload)throws Exception; }
    static boolean sendIfChanged(String id, Binding b,String key,long epoch,byte[] data,Push push)throws Exception{
        String hash=digest(data);
        if(!permitted(id,b,key,epoch)||hash.equals(hashes.get(id)))return false;
        Item next=push.send(b.item,data);
        if(!permitted(id,b,key,epoch)||!bound.replace(id,b,new Binding(next,b.flags,true)))return false;
        hashes.put(id,hash);
        return true;
    }
    static void automatic(){
        if(busy||Community.token==null||Community.account==null||bound.values().stream().noneMatch(Binding::auto))return;
        var batch=java.util.Map.copyOf(bound);
        var key=Community.token;
        long epoch=LayoutTabs.activeSession();
        busy=true;
        new SwingWorker<Void,Void>(){
            protected Void doInBackground()throws Exception{
                Live.flush();
                for(var entry:batch.entrySet()){
                    var id=entry.getKey();var b=entry.getValue();
                    if(!permitted(id,b,key,epoch))continue;
                    try{
                        var data=Tab.pack(b.flags,id);
                        sendIfChanged(id,b,key,epoch,data,(item,bytes)->{
                            Live.localHost().layoutSaving(id,item.title,epoch,"saving");
                            var next=sendPacked(item,key,bytes,()->permitted(id,b,key,epoch));
                            Live.localHost().layoutSaving(id,item.title,epoch,"");
                            return next;
                        });
                    }catch(Exception failure){
                        if(permitted(id,b,key,epoch))Live.localHost().layoutSaving(id,b.item.title,epoch,"failed");
                        if(permitted(id,b,key,epoch))bound.replace(id,b,new Binding(b.item,b.flags,false));
                    }
                }
                return null;
            }
            protected void done(){
                busy=false;
                if(!key.equals(Community.token)||epoch!=LayoutTabs.activeSession())return;
                try{get();}catch(Exception ignored){return;}
                Live.linksChanged();
                if(current!=null&&current.isDisplayable()&&!current.editing)current.reload("云端状态已更新");
            }
        }.execute();
    }
    static Item sendPacked(Item item,String token,byte[] data,java.util.function.BooleanSupplier authorized)throws Exception{
        return sendPacked(item,token,data,authorized,false);
    }
    static Item sendPacked(Item item,String token,byte[] data,java.util.function.BooleanSupplier authorized,boolean immediate)throws Exception{
        if(data.length>Snapshot.CLOUD)throw new IOException("单份布局超过 8 MB");
        if(!java.util.Objects.equals(token,Community.token))throw new IOException("已退出");
        var prefs=Tab.prefs(Snapshot.decode(data).files());
        var sym=Tab.obj(prefs.get("lastSymbols")).values().stream().map(o->Tab.str(o,"")).filter(t->!t.isEmpty()).findFirst().orElse("");
        int seconds=Integer.parseInt(Tab.str(prefs.get("lastTimeframeSeconds"),"0"));
        String caption=sym.isEmpty()?"":sym+", "+(seconds%60==0?Integer.toString(seconds/60):seconds+"s");
        if(token==null||!authorized.getAsBoolean())throw new IOException("自动保存已关闭或标签页已改变");
        String rev=new String(call((immediate?"save-now":"save")+item.query()+"&v=3&caption="+URLEncoder.encode(caption,UTF_8),token,data),UTF_8);
        if(!rev.matches("[0-9a-f]{24}"))throw new IOException("请升级到 v3 服务端");
        if(authorized.getAsBoolean())try{Live.localHost().uploaded(rev,data);}catch(RuntimeException ignored){}
        return new Item(item.title,rev,"",data.length);
    }

    final JLabel active=new JLabel();
    final Timer poll=new Timer(15000,e->{if(isShowing()&&!busy&&!this.asking)reload("列表已同步");});
    String tab;
    void sync(){
        Live.linksChanged();
        Binding b=bound.get(tab);
        active.setText("当前标签页    /    "+(b==null?"尚未绑定布局":b.item.title));

        if(b!=null){name.setText(b.item.title);library.setSelected((b.flags&1)>0);theme.setSelected((b.flags&2)>0);}
    }
    void bind(Item item,int flags,boolean enabled){
        LayoutTabs.attach(tab,item,flags,false);
        if(enabled)setAutomatic(tab,bound.get(tab),true);
        touch(item.title);

        sync();
    }
    static volatile long cachedSession=-1;
    static volatile String cachedText;
    int menuHeight;
    boolean indexed;
    void reload(String message){
        if(token==null){status.setText("本机布局");return;}
        if(busy)return;
        String selected=list.getSelectedValue()==null?"":list.getSelectedValue().title;
        long epoch=LayoutTabs.activeSession();
        var starting=bound.get(tab);
        new SwingWorker<String,Void>(){
            protected String doInBackground()throws Exception{return fetchIndex(token,stars());}
            protected void done(){
                if(!isDisplayable()||editing||busy||starting!=bound.get(tab)||epoch!=LayoutTabs.activeSession()||!token.equals(Community.token))return;
                try{populate(get(),selected,message);}
                catch(Exception ex){status.setText("操作未完成  ·  云端列表读取失败");}
            }
        }.execute();
    }
    void populate(String text,String selected,String message){
            model.clear();
            if(!text.startsWith("UT4\n")){status.setText("请先升级社区服务端");return;}
            captions.clear();codes.clear();favorites.clear();archived.clear();String typed=name.getText();
            Binding b=bound.get(tab);
            boolean changed=b!=null;
            for(String line:text.substring(4).split("\n")){
                if(line.isBlank())continue;
                String[] f=line.split("\t",-1);
                if(f.length>4&&!f[4].isBlank())captions.put(f[0],f[4]);
                if(f.length>5&&!f[5].isBlank())codes.put(f[0],f[5]);
                if(f.length>6&&f[6].equals("1"))favorites.add(f[0]);
                if(f.length>7&&Integer.parseInt(f[7])>0)archived.add(f[0]);
                String date=Instant.ofEpochSecond(Long.parseLong(f[2])).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm"));
                model.addElement(new Item(f[0],f[1],date,Integer.parseInt(f[3])));
                if(f[0].equals(selected))list.setSelectedIndex(model.size()-1);
                if(b!=null&&f[0].equals(b.item.title)&&f[1].equals(b.item.revision))changed=false;
            }
            cachedText=text;cachedSession=LayoutTabs.activeSession();indexed=true;name.setText(typed);this.message=changed?"云端已更新，请重新打开或另存":"";renderMenu();
            status.setText(changed?"云端布局已更新或删除，本地图表未改变。请重新加载或另存。":full?" ":message+"    ·    "+model.size()+" / 20");
    }
    // Anchor prompts to the chart window even when the menu is under the cursor.
    Window promptOwner() {
        Window w=getOwner();
        return w!=null && w.isShowing() ? w : null;
    }
    boolean confirm(String text){return LayoutSheet.ask(promptOwner(),"布局设置",text,null,true,"确认");}
    // The server enforces one shared rolling window across all devices. Local debouncing
    // suppresses rapid repeat clicks without charging unrelated, automatic uploads.
    static final java.util.Map<String,java.util.ArrayDeque<Long>> attempts=new java.util.HashMap<>();
    static synchronized long reserve(String owner,long now){
        var times=attempts.computeIfAbsent(owner,ignored->new java.util.ArrayDeque<>());
        while(!times.isEmpty() && now-times.peekFirst()>=60000L)times.removeFirst();
        if(times.size()>=2)return 60000L-(now-times.peekFirst());
        times.addLast(now);return 0;
    }
    void saveNow(){
        Binding b=bound.get(tab);
        if(token==null||b==null||busy||editing||!token.equals(Community.token))return;
        if(indexed&&(selectedItem()==null||!selectedItem().revision.equals(b.item.revision))){
            message="云端已更新，请重新打开或另存";renderMenu();return;
        }
        message="正在保存…";renderMenu();
        saveLinked(tab,b,token,this,promptOwner());
    }
    static void saveLinked(String tab,Binding b,String token,Layouts menu,Window owner){
        if(busy || token==null || !token.equals(Community.token) || bound.get(tab)!=b || !tab.equals(Live.id()))return;
        var epoch=LayoutTabs.activeSession();
        String account=Community.account.toLowerCase(java.util.Locale.ROOT);
        busy=true;
        Live.localHost().layoutSaving(tab,b.item.title,epoch,"saving");
        new SwingWorker<java.util.Map.Entry<Item,String>,Void>(){
            boolean valid(){return epoch==LayoutTabs.activeSession()&&token.equals(Community.token)&&bound.get(tab)==b&&Live.id().equals(tab);}
            protected java.util.Map.Entry<Item,String> doInBackground()throws Exception{
                Live.flush();
                if(!valid())throw new IOException("请重新选择标签页");
                var data=Tab.pack(b.flags,tab);
                long wait=reserve(account,System.nanoTime()/1000000L);
                if(wait>0)throw new IOException("保存已达上限，"+((wait+999)/1000)+" 秒后再试");
                Item next=sendPacked(b.item,token,data,this::valid,true);
                return java.util.Map.entry(next,digest(data));
            }
            protected void done(){
                busy=false;
                if(epoch!=LayoutTabs.activeSession()||!token.equals(Community.token))return;
                try{
                    var result=get();Item saved=result.getKey();
                    Live.localHost().layoutSaving(tab,b.item.title,epoch,"");
                    if(!bound.replace(tab,b,new Binding(saved,b.flags,b.auto)))return;
                    hashes.put(tab,result.getValue());
                    Live.linksChanged();
                    cachedText=null;
                    if(menu==null)return;
                    menu.codes.remove(saved.title);menu.archived.add(saved.title);
                    for(int i=0;i<menu.model.size();i++)if(menu.model.get(i).title.equals(saved.title))menu.model.set(i,saved);
                    menu.message="已保存到云端";
                }catch(Exception ex){
                    var cause=ex.getCause();
                    String failure=cause instanceof IOException?cause.getMessage():"保存失败，请重试";
                    Live.localHost().layoutSaving(tab,b.item.title,epoch,"failed");
                    if(menu==null){LayoutSheet.notice(owner,failure);return;}
                    menu.message=failure;
                }
                if(menu.isDisplayable())menu.renderMenu();
            }
        }.execute();
    }
    void save(){
        if(!editing || busy || !consent.isSelected())return;
        String title=name.getText().strip();
        if(!title.matches("[\\p{L}\\p{N} _+.()（）-]{1,48}")){formError.setText("请输入 1–48 字的布局名称");return;}
        String rev="";
        for(int i=0;i<model.size();i++)if(model.get(i).title.equals(title))rev=model.get(i).revision;
        Binding b=bound.get(tab);
        if(!creating&&(b==null||!b.item.title.equals(title))){formError.setText("布局已切换，请重新打开");return;}
        if(b!=null&&b.item.title.equals(title)&&!b.item.revision.equals(rev)){formError.setText("云端版本已变化，请另存或重新加载");return;}

        if(creating&&!rev.isEmpty()){formError.setText("名称已存在，请使用其他名称");return;}
        if(!rev.isEmpty()&&!confirm("覆盖云端布局「"+title+"」？已有分享码将失效。"))return;
        int flags=(library.isSelected()?1:0)+(theme.isSelected()?2:0);
        var item=new Item(title,rev,"",0);
        if(!consent.isSelected()||Community.account==null||token==null||!token.equals(Community.token))return;
        long epoch=LayoutTabs.activeSession();
        work(()->{
            Live.flush();
            if(!Live.id().equals(tab))throw new IOException("标签页已改变，请重新打开布局");
            var data=Tab.pack(flags,tab);
            var saved=sendPacked(item,token,data,()->epoch==LayoutTabs.activeSession()&&bound.get(tab)==b&&Live.id().equals(tab));
            return java.util.Map.entry(saved,digest(data));
        },result->{
            editing=false;
            if(epoch==LayoutTabs.activeSession()&&bound.get(tab)==b&&Live.id().equals(tab)){
                bind(result.getKey(),flags,true);
                hashes.put(tab,result.getValue());
            }
            poll.start();reload("已上传并开启自动保存");
        });
    }
    void choose(Item item,boolean delete){
        // A refresh can leave JList pointing at a different row from the one pressed.
        if(item==null||!model.contains(item)){status.setText("布局列表已更新，请重新选择");return;}
        if(token==null||!token.equals(Community.token)||!tab.equals(Live.id())){dispose();return;}
        Binding original=bound.get(tab);
        long session=LayoutTabs.activeSession();
        if(delete){
            if(confirm("删除云端布局「"+item.title+"」？"))work(()->new String(call("delete"+item.query(),token,new byte[0]),UTF_8),s->{
              bound.entrySet().removeIf(e->e.getValue().item.title.equals(item.title));sync();reload("已删除");});
        }else if (bound.entrySet().stream().anyMatch(e -> !tab.equals(e.getKey()) && e.getValue().item.title.equals(item.title))) {
            var other = bound.entrySet().stream().filter(e -> e.getValue().item.title.equals(item.title)).findFirst().orElseThrow().getKey();
            if (Live.focusTab(other)) dispose();
            else status.setText("此布局已打开，请先完成当前操作再切换");
        }else work(()->Snapshot.decode(call("get"+item.query(),token,new byte[0])),data->{
            if(!confirm("立即将「"+item.title+"」加载到当前标签页？\n请先保存当前修改。加载会重建图表界面。\n仅替换当前标签页的视图。全局绘图及工具收藏会同步。"+
             ((data.flags()&1)>0?"\n全局指标收藏和脚本将同步。":"")+((data.flags()&2)>0?"\n全局自选和主题将同步。":"")))return;
            if(!accepts(tab,item,original,session)){status.setText("布局已改变，请重新选择");return;}
            apply(data,item);
        });
    }
    record Change(java.util.Map<String,byte[]> original, Snapshot.Data next) {}
    static boolean accepts(String id,Item item,Binding expected,long session){
        return session>=0 && session==LayoutTabs.activeSession() && id.equals(Live.id()) && bound.get(id)==expected &&
            bound.entrySet().stream().noneMatch(e->!id.equals(e.getKey())&&e.getValue().item.title.equals(item.title));
    }
    void apply(Snapshot.Data data,Item item){
        Binding initial=bound.get(tab);
        long session=LayoutTabs.activeSession();
        work(()->{
            Live.flush();
            if(!accepts(tab,item,initial,session))throw new IOException("标签页已改变，请重新打开");

            var original = Snapshot.capture(data.flags());
            var files = Tab.transplant(data.files(),original,tab);
            return new Change(original, new Snapshot.Data(data.flags(),files));
        },next->{
            try{
                if(!accepts(tab,item,initial,session))throw new IOException("请重新选择标签页");
                Live.apply(tab,next.original(),next.next());
                if(item.title.isEmpty())LayoutTabs.closed(tab);else bind(item,data.flags(),false);
                dispose();
            }catch(Exception e){status.setText("加载失败："+e.getMessage());}
        });
    }
    final java.util.Map<String,String> captions=new java.util.HashMap<>(), codes=new java.util.HashMap<>();
    final Rectangle anchor;
    static Point menuOrigin(Rectangle button, Rectangle screen, int width, int height) {
        int x = Math.max(screen.x, Math.min(screen.x + screen.width - width, button.x));
        int y = button.y + button.height + 4;
        if (y + height > screen.y + screen.height && button.y - height - 4 >= screen.y)
            y = button.y - height - 4;
        return new Point(x,Math.max(screen.y,Math.min(screen.y+screen.height-height,y)));
    }
    private void outside(java.awt.AWTEvent event) {
        if(editing && busy)return;
        if (full || asking || !isShowing() || !(event instanceof java.awt.event.MouseEvent mouse)
                || mouse.getID()!=java.awt.event.MouseEvent.MOUSE_PRESSED) return;
        Window target = SwingUtilities.getWindowAncestor(mouse.getComponent());
        for (Window w=target;w!=null;w=w.getOwner()) if (w==this) return;
        // A click back on the chip must be handled exactly once by the toolbar toggle.
        if (target!=getOwner() || !anchor.contains(mouse.getLocationOnScreen())) dispose();
    }
    final java.awt.event.AWTEventListener outsidePress = this::outside;
    boolean full=false,asking=false;
    String selectedTitle(){
        Binding b=bound.get(tab);return b==null?"":b.item.title;
    }
    Item selectedItem(){
        for(int i=0;i<model.size();i++)if(model.get(i).title.equals(selectedTitle()))return model.get(i);
        return null;
    }
    void dialog(Runnable r){boolean old=asking;asking=true;try{r.run();}finally{asking=old;}}
    void entry(JPanel p,String s,String icon,String note,Boolean on,Runnable r){
        ui.add(p,ui.row(s,icon,note,on,false,false,()->dialog(r)),36);
    }
    void divider(JPanel p){p.add(Box.createVerticalStrut(5));ui.line(p);p.add(Box.createVerticalStrut(5));}
    void roundWindow(int arc){
        try{setShape(new java.awt.geom.RoundRectangle2D.Double(0,0,getWidth(),getHeight(),arc,arc));}
        catch(UnsupportedOperationException ignored){ /* Keep the painted border on unshaped desktops. */ }
    }
    void renderMenu(){
        if(editing)return;
        if(full){refreshPicker();return;}
        JPanel menu=ui.box();
        ui.menuTitle(menu);
        divider(menu);
        Item now=selectedItem();
        var linked=bound.get(tab);
        boolean on=linked!=null && linked.auto;
        entry(menu,"自动保存到云端","history","",on,()->{
            if(token==null){dispose();Community.open();return;}
            if(on){setAutomatic(tab,linked,false);renderMenu();}
            else saveMenu(false);
        });
        String saveKey=Session.vault==null?"Ctrl + S":"⌘ S";
        if(token!=null&&linked!=null)entry(menu,"立即保存","save",saveKey,null,this::saveNow);
        String localTitle=Live.localHost().localTitle(tab);
        if(localTitle!=null&&!localTitle.isBlank())entry(menu,"覆盖本地 · "+localTitle,"save",linked==null?saveKey:"",null,()->localAction(localTitle,"replace"));
        if(now!=null){
        entry(menu,"分享布局","link","",now!=null&&codes.containsKey(now.title),()->share(now));
        if(now!=null&&codes.containsKey(now.title))entry(menu,"查看分享码","link","",null,()->showCode(codes.get(now.title)));
        if(now!=null&&archived.contains(now.title))entry(menu,"版本历史…","history","",null,()->history(now));
        entry(menu,"复制…","copy","",null,()->change(now,false));
        entry(menu,"重命名…","pen","",null,()->change(now,true));

        divider(menu);
        }
        if(token!=null)entry(menu,"新建并开启自动保存…","new","",null,()->saveMenu(true));
        divider(menu);
        if(token!=null)ui.label(menu,"  最近使用",12,ui.muted,23);
        var recent=new java.util.ArrayList<Item>();
        for(int i=0;i<model.size();i++)recent.add(model.get(i));
        recent.sort(java.util.Comparator.comparingInt(it->it.title.equals(selectedTitle())?-2:favorites.contains(it.title)?-1:100+order.indexOf(it.title)+(order.contains(it.title)?0:1000)));
        for(var item:recent.stream().limit(4).toList()){
            var button=ui.row(item.title,"recent",captions.getOrDefault(item.title,item.date),null,item.title.equals(selectedTitle()),favorites.contains(item.title),()->{});
            for(var a:button.getActionListeners())button.removeActionListener(a);
            button.addActionListener(e->{
                if(busy)return;
                list.setSelectedValue(item,false);
                var pt=button.getMousePosition();
                if(pt!=null&&pt.x>button.getWidth()-45){favorite();renderMenu();}
                else dialog(()->choose(item,false));
            });
            ui.add(menu,button,49);
        }
        if(token!=null&&recent.isEmpty())ui.label(menu,"  "+(!indexed?"正在同步…":"暂无云端布局"),12,ui.muted,30);
        divider(menu);entry(menu,"打开布局…","open","",null,this::all);
        if(!message.isEmpty()){var line=ui.label(menu," "+message,12,ui.muted,25);line.setToolTipText(message);}
        var gc=getOwner()==null?getGraphicsConfiguration():getOwner().getGraphicsConfiguration();Rectangle area=gc.getBounds();Insets in=Toolkit.getDefaultToolkit().getScreenInsets(gc);
        area.x+=in.left;area.y+=in.top;area.width-=in.left+in.right;area.height-=in.top+in.bottom;
        var frame=ui.menuFrame(menu);
        // Allocate the final menu once. Later network results only update its scrollable body.
        if(menuHeight==0)menuHeight=Math.min(area.height,frame.getPreferredSize().height+
            (!indexed&&token!=null?(linked==null?78:205):0));
        int height=menuHeight;
        if(frame.getPreferredSize().height>height){
            var scroll=new JScrollPane(menu,ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                    ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
            scroll.setBorder(null);scroll.getViewport().setBackground(ui.bg);
            scroll.getVerticalScrollBar().setUnitIncrement(18);
            frame=ui.menuFrame(scroll);
        }
        setContentPane(frame);
        if(getHeight()!=height || getWidth()!=Math.min(274,area.width))setSize(Math.min(274,area.width),height);
        roundWindow(Look.MENU_ARC);
        setLocation(menuOrigin(anchor,area,getWidth(),height));
        revalidate();repaint();
    }
    String message="";
    java.util.List<String> order=new java.util.ArrayList<>();
    Path recentPath(){return Snapshot.root.resolve("ut-recent-"+account+".txt");}
    void touch(String title){
        order.remove(title);order.add(0,title);
        if(order.size()>20)order.remove(order.size()-1);
        try{Snapshot.atomic(recentPath(),String.join("\n",order).getBytes(UTF_8));}catch(IOException ignored){}
    }
    Picker picker;
    void refreshPicker(){
        var local=Live.localHost();
        picker.current=selectedTitle();
        var titles=new java.util.ArrayList<>(local.localTitles());
        titles.sort(java.util.Comparator.comparingLong((String title)->
            Snapshot.root.resolve("device-layout-v1-"+title+".json").toFile().lastModified()).reversed());
        picker.sources(titles,local.localTitle(tab),token==null?"登录社区后查看云端布局":indexed?"":"尚未读取云端列表",
            (title,op)->dialog(()->localAction(title,op)));
    }
    void localAction(String selected,String op){
        if(busy)return;
        var local=Live.localHost();
        if(op.equals("delete")){
            if(confirm("仅删除本地布局「"+selected+"」？云端副本不受影响。")){
                try{local.deleteLocal(selected);refreshPicker();status.setText("已删除本地布局");}
                catch(Exception ex){LayoutSheet.notice(promptOwner(),"本地布局删除失败");}
            }
            return;
        }
        boolean saving=op.equals("save")||op.equals("replace");
        String input=op.equals("save")?LayoutSheet.input(promptOwner(),"保存到本地","布局名称",local.localTitle(tab)):selected;
        if(input==null)return;
        String title=input.strip();
        if(!title.matches("[\\p{L}\\p{N} _+.()（）-]{1,48}")){LayoutSheet.notice(promptOwner(),"请输入有效的布局名称");return;}
        var duplicate=local.localTitles().stream().filter(t->t.equalsIgnoreCase(title)).findFirst();
        if(op.equals("replace")&&duplicate.isEmpty())return;
        boolean replace=saving&&duplicate.isPresent();
        String name=replace?duplicate.get():title;
        if(replace&&!confirm("覆盖本地布局「"+name+"」？云端副本不受影响。"))return;
        if(!saving&&!confirm("打开本地布局「"+title+"」并替换当前图表？请先保存当前修改。"))return;
        work(()->{Live.flush();return local.prepareLocal(tab,name,saving,replace);},apply->{
            if(Live.localHost()!=local||!tab.equals(Live.id())){dispose();return;}
            apply.run();
            if(saving){if(full)refreshPicker();else{message="已保存到本地";renderMenu();}status.setText("已保存到本地");}else dispose();
        });
    }
    void all(){
        full=true;
        picker=new Picker(ui,model,captions,favorites,selectedTitle(),(item,op)->{
            if(op.equals("close")){dispose();return;}
            if(busy)return;
            list.setSelectedValue(item,false);
            if(op.equals("star")){favorite();picker.refresh(false);}
            else dialog(()->choose(item,op.equals("delete")));
        });
        content.removeAll();content.setLayout(new BorderLayout());content.setOpaque(false);
        content.add(picker);
        var footer=new JPanel(new BorderLayout());footer.setBackground(ui.bg);
        status.setFont(Look.font(12,false));status.setForeground(ui.muted);footer.add(status);
        footer.add(token==null?picker.flat("登录社区",()->{dispose();Community.open();}):
            picker.flat("输入分享码",()->{if(!busy)dialog(this::receive);}),BorderLayout.EAST);
        if(indexed || token==null)status.setText(" ");
        refreshPicker();
        picker.add(footer,BorderLayout.SOUTH);setContentPane(content);
        var area=getGraphicsConfiguration().getBounds();setSize(Math.min(602,area.width-50),Math.min(647,area.height-90));
        setLocationRelativeTo(getOwner());
        roundWindow(32);
        revalidate();repaint();picker.query.requestFocusInWindow();
    }
    boolean editing,creating;
    final JCheckBox consent=ui.option("自动保存到云端 · 每 30 分钟",false);
    JLabel formError;
    JPanel saveForm(Binding binding){
        JPanel panel=ui.box();
        panel.setBorder(BorderFactory.createEmptyBorder(6,10,6,10));
        ui.label(panel,creating?"新建云布局":"同步当前布局",16,ui.fg,34);
        divider(panel);
        name.setText(creating?"":binding.item.title);
        name.setEditable(creating);
        ui.field(panel,name,"布局名称");
        ui.label(panel,"图表、分屏、绘图和指标随布局保存",12,ui.muted,23);
        ui.label(panel,"包含共享视图、全局绘图与工具收藏",12,ui.muted,23);
        consent.setSelected(true);
        ui.add(panel,consent,36);
        ui.label(panel,"确认后立即上传，后续仅同步变更",12,ui.muted,23);
        divider(panel);
        library.setSelected(!creating&&(binding.flags&1)!=0);
        theme.setSelected(!creating&&(binding.flags&2)!=0);
        ui.add(panel,library,36);ui.add(panel,theme,36);
        formError=ui.label(panel," ",12,ui.muted,26);
        var buttons=new JPanel(new GridLayout(1,2,8,0));buttons.setOpaque(false);
        var back=ui.button("返回",false);var ok=ui.button(creating?"开启并上传":"确认同步",true);
        for(var a:consent.getActionListeners())consent.removeActionListener(a);
        consent.addActionListener(e->ok.setEnabled(consent.isSelected()));
        back.addActionListener(e->{if(!busy){editing=false;sync();renderMenu();poll.start();}});
        ok.addActionListener(e->dialog(this::save));buttons.add(back);buttons.add(ok);ui.add(panel,buttons,36);
        return panel;
    }
    void saveMenu(boolean fresh){
        if(busy)return;
        if(editing){save();return;}
        var b=bound.get(tab);
        creating=fresh||b==null;
        editing=true;
        poll.stop();
        var frame=ui.menuFrame(saveForm(b));
        var area=getGraphicsConfiguration().getBounds();
        setContentPane(frame);
        setSize(Math.min(338,area.width),Math.min(area.height,frame.getPreferredSize().height));
        roundWindow(Look.MENU_ARC);
        setLocation(menuOrigin(anchor,area,getWidth(),getHeight()));
        revalidate();repaint();
        if(creating)name.requestFocusInWindow();
    }
    void change(Item now,boolean rename){
        if(now==null){LayoutSheet.notice(promptOwner(),"请先打开或保存一个布局");return;}
        String dest=LayoutSheet.input(promptOwner(),rename?"重命名布局":"复制布局",rename?"将当前云端布局重命名为":"复制已保存版本为",rename?now.title:now.title+" 副本");
        if(dest==null||dest.strip().equals(now.title))return;
        String t=dest.strip();
        if(!t.matches("[\\p{L}\\p{N} _+.()（）-]{1,48}")){LayoutSheet.notice(promptOwner(),"请输入有效的布局名称");return;}
        work(()->new String(call((rename?"rename":"copy")+now.query()+"&dest="+URLEncoder.encode(t,UTF_8),token,new byte[0]),UTF_8),rev->{
            if(rename){
                Binding old=bound.get(tab);
                if(old!=null && old.item.title.equals(now.title) && old.item.revision.equals(now.revision))bind(new Item(t,rev,now.date,now.bytes),old.flags,old.auto);
                else {bound.remove(tab);sync();}
                if(favorites.remove(now.title))favorites.add(t);
            }
            touch(t);reload(rename?"名称已修改":"已创建副本");
        });
    }
    void history(Item item){
        work(()->new String(call("history"+item.query(),token,new byte[0]),UTF_8),data->{
            if(!data.startsWith("UTH1\n")){status.setText("操作未完成，请检查服务端版本");return;}
            var choices=new java.util.LinkedHashMap<String,String>();
            for(String line:data.substring(5).split("\n")){
                if(line.isBlank())continue;
                String[] f=line.split("\t");
                if(f.length!=3||!f[0].matches("[a-f0-9]{24}"))throw new IllegalArgumentException();
                var date=Instant.ofEpochSecond(Long.parseLong(f[1])).atZone(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                choices.put((choices.size()+1)+"  ·  "+date+"    "+(Integer.parseInt(f[2])+1023)/1024+" KB",f[0]);
            }
            if(choices.isEmpty())return;
            String choice=LayoutSheet.version(promptOwner(),choices.keySet());
            if(choice==null||!confirm("恢复云端布局「"+item.title+"」？原分享码将失效。当前图表不变，请重新打开布局。"))return;
            work(()->call("restore"+item.query()+"&source="+choices.get(choice),token,new byte[0]),reply->{
                bound.entrySet().removeIf(e->e.getValue().item.title.equals(item.title));
                sync();reload("已恢复，请重新打开布局");
                LayoutSheet.notice(promptOwner(),"已恢复云端版本。请从布局列表重新打开。");
            });
        });
    }
    void showCode(String code){
        dialog(()->{
            var txt=new JTextField(code,32);txt.setEditable(false);txt.selectAll();
            LayoutSheet.ask(promptOwner(),"布局分享码","复制给可信用户。重新保存或关闭分享后失效。",txt,false,"完成");
        });
    }
    void share(Item now){
        if(now==null){LayoutSheet.notice(promptOwner(),"请先打开或保存一个布局");return;}
        boolean on=codes.containsKey(now.title);
        if(!confirm(on?"立即停用分享码？已下载的副本仍会保留。":"允许持码的社区用户下载「"+now.title+"」的完整云端副本？\n可能包含绘图、图片、自选和私人 Pine 源码。仅向可信用户提供分享码。"))return;
        work(()->new String(call((on?"unshare":"share")+now.query(),token,new byte[0]),UTF_8),code->{
            if(!on)showCode(code);
            reload(on?"分享已关闭":"分享已开启");
        });
    }
    void receive(){
        String code=LayoutSheet.input(promptOwner(),"导入布局","仅打开可信用户的布局。","");
        if(code==null||code.isBlank())return;
        work(()->Snapshot.decode(call("import",token,code.strip().getBytes(UTF_8))),d->{
            if(!confirm("仅加载分享的图表、指标参数与绘图到当前标签页？\n不安装对方的脚本库、主题和自选。请先保存自己的布局。"))return;
            var f=new java.util.TreeMap<>(d.files());
            f.keySet().removeIf(k->!Snapshot.allowed(k,0)||k.startsWith(Tab.scoped("drawing-sync-global",""))||k.equals("chart-views-v1.json"));
            apply(new Snapshot.Data(0,f),new Item("","", "",0));
        });
    }
    void button(JPanel p,String title,Runnable action){
        JButton b=new JButton(title);b.addActionListener(e->action.run());p.add(b);
    }
    public void dispose(){
        Toolkit.getDefaultToolkit().removeAWTEventListener(outsidePress);
        poll.stop();
        if(current==this)current=null;
        super.dispose();
    }
    Layouts(String selected, Window owner, Rectangle bounds){
        super(owner,"布局设置",ModalityType.MODELESS);
        anchor=new Rectangle(bounds);
        setUndecorated(true);
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        getRootPane().registerKeyboardAction(e->{if(!editing||!busy)dispose();},KeyStroke.getKeyStroke("ESCAPE"),JComponent.WHEN_IN_FOCUSED_WINDOW);
        addWindowFocusListener(new java.awt.event.WindowAdapter(){
            public void windowLostFocus(java.awt.event.WindowEvent e){
                if (asking || (editing && busy) || full || e.getOppositeWindow()==getOwner()) return;
                for(Window w=e.getOppositeWindow();w!=null;w=w.getOwner()) if(w==Layouts.this)return;
                dispose();
            }
        });
        try{order=new java.util.ArrayList<>(Files.readAllLines(recentPath()));}catch(Exception ignored){}
        status.addPropertyChangeListener("text",e->{
            String t=status.getText();
            if(editing){formError.setText(t);return;}
            if(full&&(t.startsWith("操作未完成")||t.startsWith("加载失败")))dialog(()->LayoutSheet.notice(promptOwner(),t));
            if(!full&&(t.startsWith("操作未完成")||t.startsWith("加载失败")||t.startsWith("请输入")||t.contains("版本已变化")||t.contains("升级社区"))){
                message=t;renderMenu();
            }
        });
        tab=selected;
        getRootPane().registerKeyboardAction(e->{if(!busy&&!full){if(editing)dialog(this::save);else if(bound.get(tab)!=null)saveNow();else if(!Live.localHost().localTitle(tab).isBlank())localAction(Live.localHost().localTitle(tab),"replace");}},KeyStroke.getKeyStroke(Session.vault==null?"control S":"meta S"),JComponent.WHEN_IN_FOCUSED_WINDOW);
        if(token!=null && cachedSession==LayoutTabs.activeSession() && cachedText!=null)
            populate(cachedText,"","");else renderMenu();
        if(token!=null)poll.start();
        Toolkit.getDefaultToolkit().addAWTEventListener(outsidePress, AWTEvent.MOUSE_EVENT_MASK);
    }
}
