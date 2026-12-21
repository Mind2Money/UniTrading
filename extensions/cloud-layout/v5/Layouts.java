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
        if (Community.token == null) {
            Community.open();
            Community.notice.setText("请先登录，登录后再次点击布局设置");
            return;
        }
        if (current != null && current.isDisplayable()) {
            boolean toggle = current.token.equals(Community.token) && current.tab.equals(selected);
            current.dispose();
            if (toggle) return;
        }
        current = new Layouts(selected, owner, anchor);
        current.setVisible(true);
        current.reload("云端布局");
    }
    final String token=Community.token;
    final JTextField name=new JTextField(22);
    final JCheckBox library=new JCheckBox("指标收藏、模板和自编 Pine 源码",true);
    final JCheckBox theme=new JCheckBox("自选列表与主题配色",true);
    final java.util.Set<String> favorites=new java.util.HashSet<>();
    Path stars(){return Snapshot.root.resolve("ut-stars-"+Community.account.toLowerCase(java.util.Locale.ROOT)+".txt");}
    void favorite(){
        Item item=list.getSelectedValue();if(item==null)return;
        if(!favorites.add(item.title))favorites.remove(item.title);
        try{Snapshot.atomic(stars(),String.join("\n",favorites).getBytes(UTF_8));list.repaint();}
        catch(IOException e){status.setText("收藏保存失败");}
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
        var c=(HttpURLConnection)URI.create(Community.BASE+"layout-"+op).toURL().openConnection();
        try{
            c.setInstanceFollowRedirects(false);c.setRequestMethod("POST");
            c.setRequestProperty("Authorization","Bearer "+token);
            c.setRequestProperty("Content-Type","application/octet-stream");
            c.setConnectTimeout(9000);c.setReadTimeout(35000);c.setDoOutput(true);
            c.setFixedLengthStreamingMode(body.length);
            try(var out=c.getOutputStream()){out.write(body);}
            int code=c.getResponseCode();
            if(code!=200)throw new IOException(switch(code){
                case 401 -> "登录已过期，请在社区重新登录";
                case 404 -> "分享码无效、布局已删除或服务端未升级";
                case 409 -> "名称已存在或云端布局已更新";
                case 413,422 -> "超过云端限额，单份 8 MB，共 20 份 / 32 MB";
                case 429 -> "请求较多，请稍后再试";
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
        if(!token.equals(Community.token)){dispose();Community.open();return;}
        if(busy)return;busy=true;if(!full)enableAll(content,false);status.setText("正在同步，请稍候…");
        new SwingWorker<T,Void>(){
            protected T doInBackground()throws Exception{return task.call();}
            protected void done(){
                busy=false;enableAll(content,true);
                if(!isDisplayable()||!token.equals(Community.token)){dispose();return;}
                try{dialog(()->{try{done.accept(get());}catch(Exception ex){throw new RuntimeException(ex.getCause()==null?ex:ex.getCause());}});}
                catch(Exception e){if(e.getCause()!=null&&"登录已过期，请在社区重新登录".equals(e.getCause().getMessage())){Community.token=null;Session.clear();reset();dispose();Community.open();return;}status.setText("操作未完成  ·  "+(e.getCause()==null?e:e.getCause()).getMessage());}
            }
        }.execute();
    }
    record Binding(Item item,int flags,boolean auto){}
    static final java.util.Map<String,Binding> bound=new java.util.concurrent.ConcurrentHashMap<>();
    static final Timer timer=new Timer(1800000,e->automatic());
    static volatile boolean busy;
    static void reset(){timer.stop();bound.clear();}
    static void automatic(){
        if(busy){timer.setInitialDelay(60000);timer.restart();return;}timer.setInitialDelay(1800000);if(Community.token==null||bound.values().stream().noneMatch(Binding::auto))return;
        String key=Community.token;
        busy=true;
        new SwingWorker<Void,Void>(){
            protected Void doInBackground()throws Exception{
                Live.flush();
                for(var entry:java.util.Map.copyOf(bound).entrySet()){
                    var b=entry.getValue();
                    if(!b.auto||!key.equals(Community.token))continue;
                    String id=entry.getKey();
                    var p=Tab.prefs(Snapshot.capture(0));
                    if(!id.equals("main")&&Tab.array(p.get("extraCharts")).stream().noneMatch(t->id.equals(Tab.str(Tab.obj(t).get("id"),""))))continue;
                    var next=upload(b.item,b.flags,key,id);
                    bound.replace(id,b,new Binding(next,b.flags,true));
                }
                return null;
            }
            protected void done(){
                busy=false;
                try{get();if(current!=null&&current.isDisplayable())current.reload("自动保存完成");}
                catch(Exception e){if(key.equals(Community.token))JOptionPane.showMessageDialog(current == null ? KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow() : current.promptOwner(),"自动保存未完成，请检查云端版本。\n"+e.getCause().getMessage());}
            }
        }.execute();
    }
    static Item upload(Item item,int flags,String token,String id)throws Exception{
        byte[] data=Tab.pack(flags,id);
        if(data.length>Snapshot.CLOUD)throw new IOException("单份布局超过 8 MB");
        if(!token.equals(Community.token))throw new IOException("已退出");
        var prefs=Tab.prefs(Snapshot.decode(data).files());
        var sym=Tab.obj(prefs.get("lastSymbols")).values().stream().map(o->Tab.str(o,"")).filter(t->!t.isEmpty()).findFirst().orElse("");
        int seconds=Integer.parseInt(Tab.str(prefs.get("lastTimeframeSeconds"),"0"));
        String caption=sym.isEmpty()?"":sym+", "+(seconds%60==0?Integer.toString(seconds/60):seconds+"s");
        String rev=new String(call("save"+item.query()+"&v=3&caption="+URLEncoder.encode(caption,UTF_8),token,data),UTF_8);
        if(!rev.matches("[0-9a-f]{24}"))throw new IOException("请升级到 v3 服务端");
        return new Item(item.title,rev,"",data.length);
    }
    final JCheckBox auto=new JCheckBox("自动保存   ·   每 30 分钟",false);
    final JLabel active=new JLabel();
    final Timer poll=new Timer(15000,e->{if(isShowing()&&!busy&&!this.asking)reload("列表已同步");});
    String tab;
    void sync(){
        Binding b=bound.get(tab);
        active.setText("当前标签页    /    "+(b==null?"尚未绑定布局":b.item.title));
        auto.setSelected(b!=null&&b.auto);
        if(b!=null){name.setText(b.item.title);library.setSelected((b.flags&1)>0);theme.setSelected((b.flags&2)>0);}
    }
    void bind(Item item,int flags,boolean enabled){
        bound.entrySet().removeIf(e->e.getValue().item.title.equals(item.title));
        bound.put(tab,new Binding(item,flags,enabled));touch(item.title);
        if(enabled)timer.start();
        sync();
    }
    void reload(String message){
        if(busy)return;
        String selected=list.getSelectedValue()==null?"":list.getSelectedValue().title;
        work(()->new String(call("index",token,new byte[0]),UTF_8),text->{
            model.clear();
            if(!text.startsWith("UT4\n")){status.setText("请先升级社区服务端");return;}
            captions.clear();codes.clear();String typed=name.getText();
            Binding b=bound.get(tab);
            boolean changed=b!=null;
            for(String line:text.substring(4).split("\n")){
                if(line.isBlank())continue;
                String[] f=line.split("\t",-1);
                if(f.length>4&&!f[4].isBlank())captions.put(f[0],f[4]);
                if(f.length>5&&!f[5].isBlank())codes.put(f[0],f[5]);
                String date=Instant.ofEpochSecond(Long.parseLong(f[2])).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm"));
                model.addElement(new Item(f[0],f[1],date,Integer.parseInt(f[3])));
                if(f[0].equals(selected))list.setSelectedIndex(model.size()-1);
                if(b!=null&&f[1].equals(b.item.revision))changed=false;
            }
            name.setText(typed);this.message=changed?"云端已更新，请重新打开或另存":"";renderMenu();
            status.setText(changed?"云端布局已更新或删除，本地图表未改变。请重新加载或另存。":message+"    ·    "+model.size()+" / 20");
        });
    }
    // Anchor prompts to the chart window even when the menu is under the cursor.
    Window promptOwner() {
        Window w=getOwner();
        return w!=null && w.isShowing() ? w : null;
    }
    boolean confirm(String text){return JOptionPane.showConfirmDialog(promptOwner(),text,"UniTrading",JOptionPane.OK_CANCEL_OPTION)==0;}
    void save(){
        String title=name.getText().strip();
        if(!title.matches("[\\p{L}\\p{N} _+.()（）-]{1,48}")){status.setText("请输入 1–48 字的布局名称");return;}
        String rev="";
        for(int i=0;i<model.size();i++)if(model.get(i).title.equals(title))rev=model.get(i).revision;
        Binding b=bound.get(tab);
        if(b!=null&&b.item.title.equals(title)&&!b.item.revision.equals(rev)){status.setText("云端版本已变化，请另存或重新加载");return;}

        if(JOptionPane.showConfirmDialog(promptOwner(),new Object[]{(rev.isEmpty()?"新建":"覆盖")+"云端布局「"+title+"」？\n已有分享码将在重新保存后失效。\n当前标签页的图表、分屏、绘图和指标会一起保存。\n还包括共享视图、全局绘图及工具收藏。"+"\n请确认附加同步范围。",library,theme},"保存布局",JOptionPane.OK_CANCEL_OPTION)!=JOptionPane.OK_OPTION)return;
        int flags=(library.isSelected()?1:0)+(theme.isSelected()?2:0);
        var item=new Item(title,rev,"",0);
        work(()->{Live.flush();if(!Live.id().equals(tab))throw new IOException("标签页已改变，请重新打开布局");return upload(item,flags,token,tab);},
            saved->{bind(saved,flags,auto.isSelected());reload("已保存");});
    }
    void choose(boolean delete){
        var item=list.getSelectedValue();
        if(item==null){status.setText("请先选中布局");return;}
        if(delete){
            if(confirm("删除云端布局「"+item.title+"」？"))work(()->new String(call("delete"+item.query(),token,new byte[0]),UTF_8),s->{
              bound.entrySet().removeIf(e->e.getValue().item.title.equals(item.title));sync();reload("已删除");});
        }else work(()->Snapshot.decode(call("get"+item.query(),token,new byte[0])),data->{
            if(!confirm("立即将「"+item.title+"」加载到当前标签页？\n请先保存当前修改。加载会重建图表界面。\n共享视图、全局绘图及工具收藏会同步。"+
             ((data.flags()&1)>0?"\n全局指标收藏和脚本将同步。":"")+((data.flags()&2)>0?"\n全局自选和主题将同步。":"")))return;
            apply(data,item);
        });
    }
    record Change(java.util.Map<String,byte[]> original, Snapshot.Data next) {}
    void apply(Snapshot.Data data,Item item){
        work(()->{
            Live.flush();
            if(!Live.id().equals(tab))throw new IOException("标签页已改变，请重新打开");

            var original = Snapshot.capture(data.flags());
            var files = Tab.transplant(data.files(),original,tab);
            return new Change(original, new Snapshot.Data(data.flags(),files));
        },next->{
            try{
                if(!Live.id().equals(tab))throw new IOException("请重新选择标签页");
                Live.apply(tab,next.original(),next.next());
                if(item.title.isEmpty())bound.remove(tab);else bind(item,data.flags(),false);
                dispose();
            }catch(Exception e){status.setText("加载失败："+e.getMessage());}
        });
    }
    final Look ui=new Look();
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
    void dialog(Runnable r){asking=true;try{r.run();}finally{asking=false;}}
    void entry(JPanel p,String s,String icon,String note,Boolean on,Runnable r){
        ui.add(p,ui.row(s,icon,note,on,false,false,()->dialog(r)),36);
    }
    void divider(JPanel p){p.add(Box.createVerticalStrut(5));ui.line(p);p.add(Box.createVerticalStrut(5));}
    void renderMenu(){
        if(full){picker.current=selectedTitle();picker.refresh(false);return;}
        JPanel menu=ui.box();menu.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(ui.edge),BorderFactory.createEmptyBorder(5,5,5,5)));
        ui.label(menu,"   布局设置",14,ui.fg,32);
        divider(menu);
        Item now=selectedItem();
        entry(menu,"保存布局","","Ctrl + S",null,()->saveMenu(false));
        entry(menu,"自动保存","","",auto.isSelected(),()->{
            auto.doClick();if(now==null&&auto.isSelected()){saveMenu(true);if(!busy)auto.setSelected(false);}renderMenu();
        });
        entry(menu,"分享布局","","",now!=null&&codes.containsKey(now.title),()->share(now));
        if(now!=null&&codes.containsKey(now.title))entry(menu,"查看分享码","link","",null,()->showCode(codes.get(now.title)));
        entry(menu,"复制…","copy","",null,()->change(now,false));
        entry(menu,"重命名…","pen","",null,()->change(now,true));

        divider(menu);
        entry(menu,"创建新布局…","new","",null,()->saveMenu(true));
        divider(menu);
        JLabel h=ui.label(menu,"  最近使用",12,ui.muted,23);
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
                else dialog(()->choose(false));
            });
            ui.add(menu,button,49);
        }
        if(recent.isEmpty())ui.label(menu,"  "+(busy?"正在同步…":"暂无云端布局"),12,ui.muted,30);
        divider(menu);entry(menu,"打开布局…","open","",null,this::all);
        if(!message.isEmpty()){var line=ui.label(menu," "+message,12,ui.muted,25);line.setToolTipText(message);}
        var gc=getOwner()==null?getGraphicsConfiguration():getOwner().getGraphicsConfiguration();Rectangle area=gc.getBounds();Insets in=Toolkit.getDefaultToolkit().getScreenInsets(gc);
        area.x+=in.left;area.y+=in.top;area.width-=in.left+in.right;area.height-=in.top+in.bottom;
        int height=Math.min(area.height,menu.getPreferredSize().height);
        if(menu.getPreferredSize().height>height){var scroll=new JScrollPane(menu);scroll.setBorder(null);setContentPane(scroll);}else setContentPane(menu);
        setSize(Math.min(274,area.width),height);
        setLocation(menuOrigin(anchor,area,getWidth(),height));
        revalidate();repaint();
    }
    String message="";
    java.util.List<String> order=new java.util.ArrayList<>();
    Path recentPath(){return Snapshot.root.resolve("ut-recent-"+Community.account.toLowerCase(java.util.Locale.ROOT)+".txt");}
    void touch(String title){
        order.remove(title);order.add(0,title);
        if(order.size()>20)order.remove(order.size()-1);
        try{Snapshot.atomic(recentPath(),String.join("\n",order).getBytes(UTF_8));}catch(IOException ignored){}
    }
    Picker picker;
    void all(){
        full=true;
        picker=new Picker(ui,model,captions,favorites,selectedTitle(),(item,op)->{
            if(op.equals("close")){dispose();return;}
            if(busy)return;
            list.setSelectedValue(item,false);
            if(op.equals("star")){favorite();picker.refresh(false);}
            else dialog(()->choose(op.equals("delete")));
        });
        content.removeAll();content.setLayout(new BorderLayout());content.setOpaque(false);
        content.add(picker);
        var footer=new JPanel(new BorderLayout());footer.setBackground(ui.bg);
        status.setFont(Look.font(12,false));status.setForeground(ui.muted);footer.add(status);
        footer.add(picker.flat("输入分享码",()->{if(!busy)dialog(this::receive);}),BorderLayout.EAST);
        picker.add(footer,BorderLayout.SOUTH);setContentPane(content);
        var area=getGraphicsConfiguration().getBounds();setSize(Math.min(602,area.width-50),Math.min(647,area.height-90));
        setLocationRelativeTo(getOwner());
        try{setShape(new java.awt.geom.RoundRectangle2D.Double(0,0,getWidth(),getHeight(),32,32));}catch(UnsupportedOperationException ignored){}
        revalidate();repaint();picker.query.requestFocusInWindow();
    }
    void saveMenu(boolean fresh){
        var b=bound.get(tab);
        if(fresh||b==null){
            String t=JOptionPane.showInputDialog(promptOwner(),"为当前标签页命名","创建新布局",JOptionPane.PLAIN_MESSAGE);
            if(t==null)return;
            for(int i=0;i<model.size();i++)if(model.get(i).title.equals(t.strip())){JOptionPane.showMessageDialog(promptOwner(),"名称已存在，请使用其他名称");return;}
            name.setText(t);
        }else name.setText(b.item.title);
        save();
    }
    void change(Item now,boolean rename){
        if(now==null){JOptionPane.showMessageDialog(promptOwner(),"请先打开或保存一个布局");return;}
        String dest=JOptionPane.showInputDialog(promptOwner(),rename?"将当前云端布局重命名为":"复制已保存版本为",rename?now.title:now.title+" 副本");
        if(dest==null||dest.strip().equals(now.title))return;
        String t=dest.strip();
        if(!t.matches("[\\p{L}\\p{N} _+.()（）-]{1,48}")){JOptionPane.showMessageDialog(promptOwner(),"请输入有效的布局名称");return;}
        work(()->new String(call((rename?"rename":"copy")+now.query()+"&dest="+URLEncoder.encode(t,UTF_8),token,new byte[0]),UTF_8),rev->{
            if(rename){
                Binding old=bound.get(tab);
                if(old!=null)bind(new Item(t,rev,now.date,now.bytes),old.flags,old.auto);
                if(favorites.remove(now.title)){favorites.add(t);try{Snapshot.atomic(stars(),String.join("\n",favorites).getBytes(UTF_8));}catch(IOException ignored){}}
            }
            touch(t);reload(rename?"名称已修改":"已创建副本");
        });
    }
    void showCode(String code){
        dialog(()->{
            var txt=new JTextField(code,32);txt.setEditable(false);txt.selectAll();
            JOptionPane.showMessageDialog(promptOwner(),new Object[]{"复制分享码给社区用户。重新保存或关闭分享后失效。",txt},"布局分享码",JOptionPane.PLAIN_MESSAGE);
        });
    }
    void share(Item now){
        if(now==null){JOptionPane.showMessageDialog(promptOwner(),"请先打开或保存一个布局");return;}
        boolean on=codes.containsKey(now.title);
        if(!confirm(on?"立即停用分享码？已下载的副本仍会保留。":"允许持码的社区用户下载「"+now.title+"」的完整云端副本？\n可能包含绘图、图片、自选和私人 Pine 源码。仅向可信用户提供分享码。"))return;
        work(()->new String(call((on?"unshare":"share")+now.query(),token,new byte[0]),UTF_8),code->{
            if(!on)showCode(code);
            reload(on?"分享已关闭":"分享已开启");
        });
    }
    void receive(){
        String code=JOptionPane.showInputDialog(promptOwner(),"输入分享码，仅打开可信用户的布局。");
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
        super(owner,"布局   ·   "+Community.account,ModalityType.MODELESS);
        anchor=new Rectangle(bounds);
        setUndecorated(true);
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        getRootPane().registerKeyboardAction(e->dispose(),KeyStroke.getKeyStroke("ESCAPE"),JComponent.WHEN_IN_FOCUSED_WINDOW);
        addWindowFocusListener(new java.awt.event.WindowAdapter(){
            public void windowLostFocus(java.awt.event.WindowEvent e){
                if (asking || full || e.getOppositeWindow()==getOwner()) return;
                for(Window w=e.getOppositeWindow();w!=null;w=w.getOwner()) if(w==Layouts.this)return;
                dispose();
            }
        });
        try{order=new java.util.ArrayList<>(Files.readAllLines(recentPath()));}catch(Exception ignored){}
        status.addPropertyChangeListener("text",e->{
            String t=status.getText();
            if(full&&(t.startsWith("操作未完成")||t.startsWith("加载失败")))dialog(()->JOptionPane.showMessageDialog(promptOwner(),t));
            if(!full&&(t.startsWith("操作未完成")||t.startsWith("加载失败")||t.startsWith("请输入")||t.contains("版本已变化")||t.contains("升级社区"))){
                message=t;renderMenu();
            }
        });
        tab=selected;
        auto.addActionListener(e->{
            Binding b=bound.get(tab);
            if(b!=null){
                bound.put(tab,new Binding(b.item,b.flags,auto.isSelected()));
                if(auto.isSelected())timer.start();else if(bound.values().stream().noneMatch(Binding::auto))timer.stop();
                status.setText(auto.isSelected()?"已开启，按上次保存范围同步":"自动保存已关闭");
            }else status.setText("请先保存当前布局，保存后生效");
        });
        try{favorites.addAll(Files.readAllLines(stars()));}catch(IOException ignored){}
        getRootPane().registerKeyboardAction(e->{if(!busy)dialog(()->saveMenu(false));},KeyStroke.getKeyStroke("control S"),JComponent.WHEN_IN_FOCUSED_WINDOW);
        sync();renderMenu();poll.start();
        Toolkit.getDefaultToolkit().addAWTEventListener(outsidePress, AWTEvent.MOUSE_EVENT_MASK);
    }
}
