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
        query.addActionListener(e->{if(!visible.isEmpty())action.accept(visible.get(0),"open");});
        u.add(top,query,48);top.add(Box.createVerticalStrut(10));
        var line=new JPanel(new BorderLayout());line.setOpaque(false);
        var label=new JLabel("布局名称");label.setBorder(BorderFactory.createEmptyBorder(0,41,0,0));label.setFont(Look.font(13,false));label.setForeground(u.muted);line.add(label);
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
        var p=new JPopupMenu();p.setBackground(u.bg);p.setBorder(BorderFactory.createLineBorder(u.edge));
        for(int i=0;i<sortNames.length;i++){
            int n=i;var it=new JMenuItem((mode==i?"✓  ":"     ")+sortNames[i]);
            it.setFont(Look.font(14,false));it.setBackground(u.bg);it.setForeground(u.fg);
            it.addActionListener(e->{mode=n;sort.setText(sortNames[n]+(n==1?"  ↑":"  ↓"));refresh(true);});p.add(it);
        }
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
        if(visible.isEmpty()){var empty=u.label(rows,q.isEmpty()?"暂无云端布局":"没有匹配的布局",15,u.muted,92);empty.setHorizontalAlignment(0);}
        for(var item:visible)u.add(rows,new Row(item),60);
        rows.revalidate();rows.repaint();if(reset)scroll.getViewport().setViewPosition(new Point(0,0));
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
                g.drawLine(0,3,16,3);g.drawLine(5,0,11,0);g.drawRoundRect(2,5,12,13,3,3);
                g.drawLine(6,8,6,15);g.drawLine(10,8,10,15);
            }
            g.dispose();
        }
    }
}
