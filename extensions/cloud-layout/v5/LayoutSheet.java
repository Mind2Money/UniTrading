package com.unitrading.license;

import java.awt.*;
import java.awt.geom.RoundRectangle2D;
import javax.swing.*;

/** All secondary layout actions use the layout menu's fonts, colours and controls. */
final class LayoutSheet {
    private LayoutSheet() {}
    static JPanel body(Look ui,String title,String message,JComponent control,Runnable cancel,Runnable commit,String action) {
        var panel=ui.box();
        panel.setBorder(BorderFactory.createEmptyBorder(12,14,10,14));
        ui.label(panel,title,17,ui.fg,32);
        panel.add(Box.createVerticalStrut(6));ui.line(panel);panel.add(Box.createVerticalStrut(10));
        var text=new JTextArea(message,0,27);
        text.setWrapStyleWord(true);text.setLineWrap(true);text.setEditable(false);text.setOpaque(false);
        text.setFont(Look.font(14,false));text.setForeground(ui.fg);text.setSize(326,1024);
        ui.add(panel,text,text.getPreferredSize().height+8);
        if(control!=null){
            if(control instanceof JTextField field)ui.field(panel,field,field.isEditable()?"名称或分享码":"分享码");
            else ui.add(panel,control,control.getPreferredSize().height);
        }
        panel.add(Box.createVerticalStrut(12));
        var row=new JPanel(new FlowLayout(FlowLayout.TRAILING,6,0));row.setOpaque(false);
        if(cancel!=null){
            JButton back=ui.button("取消",false);back.addActionListener(e->cancel.run());row.add(back);
        }
        JButton ok=ui.button(action,true);ok.addActionListener(e->commit.run());row.add(ok);
        for(var c:row.getComponents())c.setPreferredSize(new Dimension(92,34));
        ui.add(panel,row,36);
        return panel;
    }
    static boolean ask(Window owner,String title,String message,JComponent control,boolean allowCancel,String action){
        var ui=new Look();
        var box=new JDialog(owner,title,Dialog.ModalityType.APPLICATION_MODAL);
        box.setUndecorated(true);
        box.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        boolean[] saved={false};
        var panel=body(ui,title,message,control,allowCancel?box::dispose:null,()->{saved[0]=true;box.dispose();},action);
        box.setContentPane(ui.menuFrame(panel));
        var root=box.getRootPane();
        root.registerKeyboardAction(e->box.dispose(),KeyStroke.getKeyStroke("ESCAPE"),JComponent.WHEN_IN_FOCUSED_WINDOW);
        box.pack();box.setSize(392,box.getHeight());
        box.setLocationRelativeTo(owner);
        try{box.setShape(new RoundRectangle2D.Double(0,0,box.getWidth(),box.getHeight(),Look.MENU_ARC,Look.MENU_ARC));}
        catch(UnsupportedOperationException ignored){}
        if(control!=null)SwingUtilities.invokeLater(control::requestFocusInWindow);
        try{box.setVisible(true);}finally{box.dispose();}
        return saved[0];
    }
    static String input(Window owner,String title,String label,String initial){
        var field=new JTextField(initial);field.selectAll();
        return ask(owner,title,label,field,true,"确认")?field.getText():null;
    }
    static void notice(Window owner,String message){ask(owner,"布局设置",message,null,false,"知道了");}
    static String version(Window owner,java.util.Collection<String> labels){
        var ui=new Look();
        var options=ui.box();var group=new ButtonGroup();
        for(String label:labels){
            var option=new JRadioButton(label,group.getButtonCount()==0);
            option.setActionCommand(label);option.setOpaque(false);
            option.setFont(Look.font(13,false));option.setForeground(ui.fg);
            group.add(option);ui.add(options,option,36);
        }
        return ask(owner,"版本历史","选择要恢复的旧版本",options,true,"下一步")?group.getSelection().getActionCommand():null;
    }
}
