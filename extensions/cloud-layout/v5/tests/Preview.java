package com.unitrading.license;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.nio.file.Path;
import javax.swing.*;
import java.util.*;
public class Preview{
 static void layout(Container p){p.doLayout();for(Component child:p.getComponents())if(child instanceof Container sub)layout(sub);}
 static void check(boolean passed){if(!passed)throw new AssertionError();}
 static void draw(Graphics2D g,boolean dark,int x){
    var data=new DefaultListModel<Layouts.Item>();var meta=new HashMap<String,String>();
    String[] titles={"NQ!","竖屏","GC!","ES!","股票","CL!","PA","ICMARKETS_USF","多周期","伦敦盘"};
    String[] labels={"NQ!, 3","ES!, 1","GC!, 5","ES!, 60","516220, 1440","CL!, 15","MES!, 5","ES!, 10","NQ!, 15","GC!, 1"};
    for(int i=0;i<titles.length;i++){data.addElement(new Layouts.Item(titles[i],"r","2026年12月18日 "+(23-i)+":05",2304));meta.put(titles[i],labels[i]);}
    var u=new Look(dark);
    var picker=new Picker(u,data,meta,Set.of("NQ!","GC!","CL!","竖屏"),"NQ!",(i,op)->{});
    picker.query.setText("es!");check(picker.visible.size()==4);
    picker.query.setText("竖屏");check(picker.visible.size()==1);
    picker.query.setText("not-found");check(picker.visible.isEmpty());picker.query.setText("");
    picker.mode=3;picker.refresh(true);check(picker.visible.get(3).title().equals("CL!"));picker.mode=0;picker.refresh(true);
    var footer=new JPanel(new BorderLayout());footer.setBackground(u.bg);
    var label=new JLabel("云端布局   ·   10 / 20");label.setFont(Look.font(12,false));label.setForeground(u.muted);footer.add(label);
    footer.add(picker.flat("输入分享码",()->{}),BorderLayout.EAST);picker.add(footer,BorderLayout.SOUTH);
    picker.setSize(602,647);layout(picker);g.translate(x,12);picker.printAll(g);g.translate(-x,-12);
 }
 public static void main(String[] args)throws Exception{
    SwingUtilities.invokeAndWait(()->{
        BufferedImage img=new BufferedImage(1240,671,BufferedImage.TYPE_INT_RGB);
        var g=img.createGraphics();g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(new Color(0xe5e9f0));g.fillRect(0,0,1240,671);
        draw(g,false,12);draw(g,true,626);g.dispose();
        try{javax.imageio.ImageIO.write(img,"png",Path.of("UniTrading-PR49-v5-UI.png").toFile());}catch(Exception e){throw new RuntimeException(e);}
    });System.out.println("Search, sorting, render OK");
 }
}
