package com.unitrading.license;
import javax.swing.*;
import java.awt.*;
import java.awt.geom.*;
class Look{
    final boolean dark;
    final Color bg,fg,muted,edge,hover,accent;
    Look(){this(Live.runtime!=null&&Live.runtime.getTheme().getSettings().getValue().getPreset().isDark(UIManager.getColor("Panel.background").getRed()<128));}
    Look(boolean isDark){
        dark=isDark;
        bg=color(0xffffff,0x191e28);fg=color(0x22252b,0xf3f5fa);
        muted=color(0x6d7583,0xa7b1c0);edge=color(0xe0e4ec,0x363d4a);
        hover=color(0xf1f3f7,0x29313f);accent=color(0x245cda,0x5488ff);
    }
    Color color(int a,int b){return new Color(dark?b:a);}
    static Font font(int size,boolean bold){return new Font(System.getProperty("os.name").startsWith("Windows")?"Microsoft YaHei UI":"Noto Sans CJK SC",bold?1:0,size);}
    JPanel box(){var p=new JPanel();p.setLayout(new BoxLayout(p,BoxLayout.Y_AXIS));p.setBackground(bg);return p;}
    <T extends JComponent>T add(JPanel p,T c,int height){
        c.setAlignmentX(0);c.setPreferredSize(new Dimension(240,height));c.setMaximumSize(new Dimension(2000,height));c.setMinimumSize(new Dimension(100,height));p.add(c);return c;
    }
    JLabel label(JPanel p,String s,int size,Color color,int h){
        JLabel l=new JLabel(s);l.setForeground(color);l.setFont(font(size,size>=18));return add(p,l,h);
    }
    void line(JPanel p){JPanel l=new JPanel();l.setBackground(edge);add(p,l,1);}
    void field(JPanel p,JTextField f,String title){
        label(p,title,13,fg,27);f.setForeground(fg);f.setCaretColor(fg);f.setFont(font(15,false));f.setBackground(bg);
        f.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(edge),BorderFactory.createEmptyBorder(0,10,0,10)));
        f.addFocusListener(new java.awt.event.FocusAdapter(){
            public void focusGained(java.awt.event.FocusEvent e){set(accent);}
            public void focusLost(java.awt.event.FocusEvent e){set(edge);}
            void set(Color col){f.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(col),BorderFactory.createEmptyBorder(0,10,0,10)));}
        });add(p,f,39);p.add(Box.createVerticalStrut(8));
    }
    JButton button(String s,boolean main){
        JButton b=new JButton(s){
            protected void paintComponent(Graphics gr){
                Graphics2D g=canvas(gr);g.setColor(main?(getModel().isRollover()?accent.darker():accent):hover);
                g.fillRoundRect(0,0,getWidth(),getHeight(),12,12);g.dispose();super.paintComponent(gr);
            }
        };b.setOpaque(false);b.setContentAreaFilled(false);b.setBorderPainted(false);b.setFocusPainted(false);
        b.setForeground(main?Color.WHITE:fg);b.setFont(font(14,true));b.setCursor(Cursor.getPredefinedCursor(12));return b;
    }
    static Graphics2D canvas(Graphics g){
        var q=(Graphics2D)g.create();q.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
        q.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        q.setStroke(new BasicStroke(1.45f,BasicStroke.CAP_ROUND,BasicStroke.JOIN_ROUND));return q;
    }
    static void glyph(Graphics2D g,String kind,int x,int y){
        g.translate(x,y);
        switch(kind){
        case "copy" -> {g.drawRoundRect(5,0,13,14,3,3);g.drawPolyline(new int[]{2,1,1,13,13},new int[]{5,5,18,18,17},5);}
        case "pen" -> {g.drawPolygon(new int[]{1,2,14,18,6},new int[]{17,13,1,5,17},5);g.drawLine(11,4,15,8);}
        case "new" -> {g.drawLine(1,9,17,9);g.drawLine(9,1,9,17);}
        case "open" -> g.drawPolygon(new int[]{0,0,7,10,18,18,0},new int[]{16,2,2,5,5,16,16},7);
        case "link" -> {g.drawOval(0,6,10,7);g.drawOval(8,6,10,7);}
        case "star" -> {Path2D p=new Path2D.Double();for(int i=0;i<10;i++){double a=i*Math.PI/5,r=i%2==0?10:4.7;double xx=9+r*Math.sin(a),yy=9-r*Math.cos(a);if(i==0)p.moveTo(xx,yy);else p.lineTo(xx,yy);}p.closePath();g.fill(p);}
        }
        g.translate(-x,-y);
    }
    JButton row(String caption,String icon,String note,Boolean toggle,boolean selected,boolean starred,Runnable action){
        JButton b=new JButton(){
            protected void paintComponent(Graphics gr){
                var g=canvas(gr);int w=getWidth(),h=getHeight(),y=h/2;
                Color ink=selected?Color.WHITE:fg;
                if(selected||getModel().isRollover()||hasFocus()){g.setColor(selected?new Color(0x242629):hover);g.fillRoundRect(0,1,w,h-2,10,10);}
                g.setColor(ink);
                if(!icon.isEmpty())glyph(g,icon,10,y-9);
                boolean recent=icon.equals("recent");
                g.setFont(font(recent?15:14,recent));int start=icon.isEmpty()||recent?10:39;
                var clip=g.getClip();g.clipRect(start,0,w-start-(toggle!=null?60:recent?42:note.isEmpty()?6:74),h);
                g.drawString(caption,start,recent?21:y+5);g.setClip(clip);
                if(recent){
                    g.setColor(selected?Color.LIGHT_GRAY:muted);g.setFont(font(12,false));g.drawString(note,10,40);
                    g.setColor(starred?new Color(0xefad28):selected?Color.WHITE:edge);glyph(g,"star",w-31,y-9);
                }else if(toggle!=null){
                    g.setColor(toggle?color(0x212327,0x5488ff):color(0xa1a5ae,0x4e5868));g.fillRoundRect(w-52,y-11,42,22,22,22);
                    g.setColor(Color.WHITE);g.fillOval(toggle?w-30:w-50,y-9,18,18);
                }else if(!note.isEmpty()){
                    g.setColor(muted);g.setFont(font(12,false));g.drawString(note,w-g.getFontMetrics().stringWidth(note)-10,y+4);
                }
                g.dispose();
            }
        };
        b.setCursor(Cursor.getPredefinedCursor(12));b.setContentAreaFilled(false);b.setOpaque(false);b.setBorderPainted(false);
        b.getAccessibleContext().setAccessibleName(caption);b.setToolTipText(caption);
        b.addActionListener(e->{if(!Layouts.busy)action.run();});return b;
    }
}
