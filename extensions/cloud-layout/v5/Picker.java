package com.unitrading.license;
import javax.swing.*;
import javax.swing.event.*;
import java.awt.*;
import java.awt.event.*;
import java.util.*;
import java.util.List;
import java.util.function.*;
import java.text.Collator;
import java.awt.geom.*;

final class Picker extends JPanel{
    final Look u;
    final JTextField query;
    private final JLabel label=new JLabel("布局名称");
    final JPanel rows;
    final JScrollPane scroll;
    final Set<String> stars;
    final Map<String,String> captions;
    final DefaultListModel<Layouts.Item> items;
    final BiConsumer<Layouts.Item,String> action;
    final String[] sortNames={"最近更新","最早更新","名称排序","收藏优先"};
    final JButton sort;
    int mode;
    String current;
    private List<String> local=List.of();
    private String localCurrent="",cloudStatus="";
    private BiConsumer<String,String> localAction;
    private final List<String> matched=new ArrayList<>();
    void sources(List<String> titles,String selected,String status,BiConsumer<String,String> localHandler){
        local=List.copyOf(titles);localCurrent=selected;cloudStatus=status;localAction=localHandler;
        label.setText((status.isEmpty()?"云端 "+items.size()+" / 20":"云端") + "   ·   本地 "+local.size());
        refresh(false);
    }
    final List<Layouts.Item> visible=new ArrayList<>();
    static String subtitle(String cap,String date){
        if(cap==null||cap.isBlank())return date;
        int comma=cap.lastIndexOf(',');
        if(comma>=0){
            String t=cap.substring(comma+1).strip();
            if(t.matches("[0-9]{1,7}")){
                int n=Integer.parseInt(t);
                cap=cap.substring(0,comma)+"，"+(n>0&&n%1440==0?n/1440+"天":n>0&&n%60==0?n/60+"小时":n+"分");
            }else if(t.matches("[0-9]+s"))cap=cap.substring(0,comma)+"，"+t.replace("s","秒");
        }
        return cap+"  ("+date+")";
    }
    JButton flat(String s,Runnable callback){
        JButton b=new JButton(s);
        b.setContentAreaFilled(false);b.setBorder(BorderFactory.createEmptyBorder(2,5,2,5));
        b.setForeground(u.muted);b.setFont(Look.font(13,false));b.setFocusPainted(false);
        b.setCursor(Cursor.getPredefinedCursor(12));b.addActionListener(e->callback.run());return b;
    }
    Picker(Look look,DefaultListModel<Layouts.Item> data,Map<String,String> meta,Set<String> fav,String active,BiConsumer<Layouts.Item,String> handler){
        super(new BorderLayout());u=look;items=data;captions=meta;stars=fav;current=active;action=handler;
        setOpaque(false);setBorder(BorderFactory.createEmptyBorder(18,24,18,24));
        JPanel top=u.box();
        JPanel header=new JPanel(new BorderLayout());header.setOpaque(false);
        var title=new JLabel("布局");title.setFont(Look.font(23,true));title.setForeground(u.fg);header.add(title);
        JButton close=flat("×",()->action.accept(null,"close"));close.setFont(Look.font(28,false));close.setForeground(u.fg);close.setToolTipText("关闭  Esc");
        header.add(close,BorderLayout.EAST);u.add(top,header,40);top.add(Box.createVerticalStrut(16));
        query=new JTextField(){
            protected void paintComponent(Graphics gr){
                super.paintComponent(gr);
                var g=Look.canvas(gr);g.setColor(hasFocus()?u.accent:u.edge);g.drawRoundRect(0,0,getWidth()-1,getHeight()-1,14,14);
                g.setColor(u.muted);g.drawOval(16,14,16,16);g.drawLine(30,28,37,35);
                if(getText().isEmpty()){g.setFont(Look.font(16,false));g.drawString("搜索布局或品种",48,30);}g.dispose();
            }
        };
        query.setOpaque(false);query.setForeground(u.fg);query.setCaretColor(u.fg);query.setFont(Look.font(16,false));query.setBorder(BorderFactory.createEmptyBorder(0,48,0,12));
        query.getDocument().addDocumentListener(new DocumentListener(){
            public void insertUpdate(DocumentEvent e){refresh(true);}
            public void removeUpdate(DocumentEvent e){refresh(true);}
            public void changedUpdate(DocumentEvent e){refresh(true);}
        });
        query.addActionListener(e->{
            if(!matched.isEmpty() && !visible.isEmpty())return;
            if(!matched.isEmpty())localAction.accept(matched.get(0),"open");
            else if(!visible.isEmpty())action.accept(visible.get(0),"open");
        });
        u.add(top,query,48);top.add(Box.createVerticalStrut(10));
        var line=new JPanel(new BorderLayout());line.setOpaque(false);
        label.setBorder(BorderFactory.createEmptyBorder(0,41,0,0));label.setFont(Look.font(13,false));label.setForeground(u.muted);line.add(label);
        sort=flat(sortNames[0]+"  ↓",this::sortMenu);line.add(sort,BorderLayout.EAST);u.add(top,line,42);
        add(top,BorderLayout.NORTH);
        rows=u.box();scroll=new JScrollPane(rows,ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setBorder(null);scroll.getViewport().setBackground(u.bg);scroll.getVerticalScrollBar().setUnitIncrement(30);
        scroll.getVerticalScrollBar().setPreferredSize(new Dimension(6,0));
        scroll.getVerticalScrollBar().setUI(new javax.swing.plaf.basic.BasicScrollBarUI(){
            protected JButton createDecreaseButton(int o){var b=new JButton();b.setPreferredSize(new Dimension());return b;}
            protected JButton createIncreaseButton(int o){return createDecreaseButton(o);}
            protected void paintTrack(Graphics g,JComponent c,Rectangle r){g.setColor(u.bg);g.fillRect(r.x,r.y,r.width,r.height);}
            protected void paintThumb(Graphics g,JComponent c,Rectangle r){g.setColor(u.edge);g.fillRoundRect(r.x+1,r.y,4,r.height,4,4);}
        });
        add(scroll);refresh(false);
    }
    protected void paintComponent(Graphics gr){
        var g=Look.canvas(gr);g.setColor(u.bg);g.fillRoundRect(0,0,getWidth(),getHeight(),32,32);
        g.setColor(u.edge);g.drawRoundRect(0,0,getWidth()-1,getHeight()-1,32,32);g.dispose();
    }
    void sortMenu(){
        var p=new JPopupMenu();p.setOpaque(false);p.setBorder(null);
        var menu=u.box();
        for(int i=0;i<sortNames.length;i++){
            int n=i;
            var row=u.row(sortNames[i],"history","",null,i==mode,false,()->{
                p.setVisible(false);mode=n;sort.setText(sortNames[n]+(n==1?"  ↑":"  ↓"));refresh(true);
            });
            row.setPreferredSize(new Dimension(192,36));u.add(menu,row,36);
        }
        p.add(u.menuFrame(menu));
        p.show(sort,0,sort.getHeight());
    }
    void refresh(boolean reset){
        rows.removeAll();visible.clear();String q=query.getText().strip().toLowerCase(Locale.ROOT);
        for(int i=0;i<items.size();i++){
            var it=items.get(i);if((it.title()+" "+captions.getOrDefault(it.title(),"")).toLowerCase(Locale.ROOT).contains(q))visible.add(it);
        }
        if(mode==1)Collections.reverse(visible);
        if(mode==2)visible.sort(Comparator.comparing(Layouts.Item::title,Collator.getInstance(Locale.CHINA)));
        if(mode==3)visible.sort(Comparator.comparing(i->!stars.contains(i.title())));
        matched.clear();
        if(localAction!=null){
            heading("云端布局",false);
        }
        if(visible.isEmpty())empty(!cloudStatus.isEmpty()?cloudStatus:q.isEmpty()?"暂无云端布局":"没有匹配的云端布局");
        for(var item:visible)u.add(rows,new Row(item),60);
        if(localAction!=null){
            for(String title:local)if(title.toLowerCase(Locale.ROOT).contains(q))matched.add(title);
            if(mode==2)matched.sort(Collator.getInstance(Locale.CHINA));
            if(mode==1)Collections.reverse(matched);
            heading("本地布局",true);
            if(matched.isEmpty())empty(q.isEmpty()?"暂无本地布局":"没有匹配的本地布局");
            for(String title:matched)u.add(rows,localRow(title),46);
        }
        rows.revalidate();rows.repaint();if(reset)scroll.getViewport().setViewPosition(new Point(0,0));
    }
    private void empty(String message){
        var label=u.label(rows,message,13,u.muted,46);
        label.setHorizontalAlignment(SwingConstants.CENTER);
    }
    private void heading(String text,boolean save){
        var line=new JPanel(new BorderLayout());line.setOpaque(false);
        var label=new JLabel("  "+text);
        label.setFont(Look.font(13,true));label.setForeground(u.muted);line.add(label);
        if(save){
            line.setBorder(BorderFactory.createMatteBorder(1,0,0,0,u.edge));
            var add=flat("＋ 保存到本地",()->localAction.accept("","save"));
            add.setForeground(u.accent);line.add(add,BorderLayout.EAST);
        }
        u.add(rows,line,38);
    }
    private JPanel localRow(String title){
        boolean active=current.isEmpty() && title.equals(localCurrent);
        var row=new JPanel(new BorderLayout(6,0)){
            protected void paintComponent(Graphics gr){
                if(active){var g=Look.canvas(gr);g.setColor(u.color(0x232323,0x344567));g.fillRoundRect(0,1,getWidth(),getHeight()-2,12,12);g.dispose();}
            }
        };
        row.setOpaque(false);
        var open=flat(title,()->localAction.accept(title,"open"));
        open.setHorizontalAlignment(SwingConstants.LEFT);
        open.setBorder(BorderFactory.createEmptyBorder(0,41,0,6));
        open.setForeground(active?Color.WHITE:u.fg);open.setFont(Look.font(16,active));
        open.setToolTipText("打开本地布局「"+title+"」");
        var remove=flat("",()->localAction.accept(title,"delete"));
        remove.getAccessibleContext().setAccessibleName("删除本地布局「"+title+"」");
        remove.setIcon(new Icon(){
            public int getIconWidth(){return 34;}
            public int getIconHeight(){return 18;}
            public void paintIcon(Component c,Graphics gr,int x,int y){
                var g=Look.canvas(gr);
                g.translate(x+9,y);g.setColor(c.getForeground());trash(g);g.dispose();
            }
        });
        remove.setToolTipText("仅删除本地布局「"+title+"」");
        if(active)remove.setForeground(Color.WHITE);
        row.add(open);row.add(remove,BorderLayout.EAST);
        return row;
    }
    private static void trash(Graphics2D g){
        g.drawLine(0,3,16,3);g.drawLine(5,0,11,0);g.drawRoundRect(2,5,12,13,3,3);
        g.drawLine(6,8,6,15);g.drawLine(10,8,10,15);
    }
    final class Row extends JButton{
        final Layouts.Item item;
        int hover=-1;
        String part(int x){return x<40?"star":x>=getWidth()-42?"delete":"open";}
        Row(Layouts.Item i){
            item=i;setOpaque(false);setContentAreaFilled(false);setBorderPainted(false);setCursor(Cursor.getPredefinedCursor(12));
            getAccessibleContext().setAccessibleName(i.title());
            addMouseMotionListener(new MouseMotionAdapter(){public void mouseMoved(MouseEvent e){hover=e.getX();repaint();}});
            addMouseListener(new MouseAdapter(){public void mouseExited(MouseEvent e){hover=-1;repaint();}});
            setToolTipText(i.title());
            addActionListener(e->{var p=getMousePosition();action.accept(item,p==null?"open":part(p.x));});
        }
        public String getToolTipText(MouseEvent e){
            return switch(part(e.getX())){case "delete"->"移除";case "star"->stars.contains(item.title())?"取消收藏":"收藏";default->"打开 "+item.title();};
        }
        protected void paintComponent(Graphics gr){
            var g=Look.canvas(gr);int w=getWidth();
            boolean active=item.title().equals(current),over=getModel().isRollover()||hasFocus();
            if(active||over){g.setColor(active?u.color(0x232323,0x344567):u.hover);g.fillRoundRect(0,1,w,58,12,12);}
            Color ink=active?Color.WHITE:u.fg;
            g.setColor(stars.contains(item.title())?ink:over?u.muted:u.edge);
            Look.glyph(g,"star",13,21);
            Shape clip=g.getClip();g.clipRect(41,0,w-87,60);
            g.setColor(ink);g.setFont(Look.font(16,active));g.drawString(item.title(),41,24);
            g.setColor(active?new Color(0xe1e4e9):u.muted);g.setFont(Look.font(13,false));
            g.drawString(subtitle(captions.get(item.title()),item.date()),41,46);g.setClip(clip);
            if(over||active){
                if(hover>=w-42){g.setColor(active?new Color(255,255,255,45):u.edge);g.fillRoundRect(w-36,15,29,30,8,8);}
                g.translate(w-30,21);g.setColor(active?ink:u.muted);
                trash(g);
            }
            g.dispose();
        }
    }
}
