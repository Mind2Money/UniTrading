package com.unitrading.license;

import javax.swing.*;
import java.awt.*;
import java.io.*;
import java.net.*;
import java.time.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;

public final class Community {
    static final String BASE="https://unitrading.online/ut/v1/";
    static String post(String op,String data,String token) throws IOException {
        var con=(HttpURLConnection)URI.create(BASE+op).toURL().openConnection();
        try {
            con.setInstanceFollowRedirects(false);
            con.setConnectTimeout(8000);
            con.setReadTimeout(12000);
            con.setRequestMethod("POST");
            con.setRequestProperty("Content-Type","application/x-www-form-urlencoded; charset=UTF-8");
            if(token!=null) con.setRequestProperty("Authorization","Bearer "+token);
            con.setDoOutput(true);
            try(var out=con.getOutputStream()){out.write(data.getBytes(UTF_8));}
            int code=con.getResponseCode();
            if(code!=200 && code!=201) throw new IOException(switch(code){
                case 400 -> "请检查账号格式和密码长度";
                case 401 -> "账号或密码不正确，或登录已失效";
                case 403 -> "授权未开通或已到期，请联系管理员";
                case 409 -> "账号已被注册，请更换账号或登录";
                case 429 -> "操作过于频繁，请一分钟后再试";
                default -> "授权服务异常（HTTP "+code+"）";
            });
            try(var in=con.getInputStream()){return new String(in.readNBytes(256),UTF_8);}
        } finally {con.disconnect();}
    }
    public static final kotlin.jvm.functions.Function0<kotlin.Unit> OPEN=()->{
        SwingUtilities.invokeLater(Community::open);
        return kotlin.Unit.INSTANCE;
    };
    static JDialog window;
    static volatile String token,account;
    static JLabel notice;
    static JButton primary,secondary;
    static boolean registering;
    static void open(){
        if(window!=null && window.isDisplayable()){window.toFront();return;}
        window=new JDialog(KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow(),"UniTrading  ·  社区",Dialog.ModalityType.MODELESS);
        window.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        registering=false;
        draw();
        window.setLocationRelativeTo(window.getOwner());
        window.setVisible(true);
        if(token!=null) refresh();
    }
    static JPanel form(){
        boolean logged=token!=null;
        Look ui=new Look();
        JPanel panel=ui.box();
        panel.setBorder(BorderFactory.createEmptyBorder(18,25,22,25));
        ui.label(panel,"UniTrading    /    社区",13,ui.accent,24);
        ui.label(panel,logged?account:registering?"创建社区账号":"登录社区",23,ui.fg,43);
        ui.label(panel,logged?"软件授权与有效期":"同步云端布局和收藏，社区账号与交易账号独立",13,ui.muted,27);
        panel.add(Box.createVerticalStrut(10));ui.line(panel);panel.add(Box.createVerticalStrut(10));
        JTextField name=new JTextField(account==null?"":account);
        JPasswordField password=new JPasswordField(),confirm=new JPasswordField();
        JCheckBox remember=new JCheckBox("自动登录",true);
        if(!logged){
            ui.field(panel,name,registering?"账号    4–32 位字母、数字或下划线":"社区账号");
            ui.field(panel,password,registering?"密码    12–128 个字符，请勿使用交易密码":"密码");
            if(registering)ui.field(panel,confirm,"再次输入密码");
            var options=new JPanel(new BorderLayout());options.setOpaque(false);
            JCheckBox visible=new JCheckBox("显示密码");
            for(var opt:new JCheckBox[]{remember,visible}){opt.setOpaque(false);opt.setForeground(ui.muted);opt.setFont(Look.font(13,false));}
            char echo=password.getEchoChar();visible.addActionListener(e->{char ch=visible.isSelected()?0:echo;password.setEchoChar(ch);confirm.setEchoChar(ch);});
            if(!registering)options.add(remember,BorderLayout.WEST);
            options.add(visible,BorderLayout.EAST);ui.add(panel,options,28);
        }
        notice=ui.label(panel," ",13,ui.muted,34);
        primary=ui.button(logged?"刷新授权":registering?"注册账号":"登录",true);
        secondary=ui.button(logged?"退出登录":registering?"返回登录":"注册账号",false);
        JPanel actions=new JPanel(new GridLayout(1,2,10,0));actions.setOpaque(false);
        actions.add(secondary);actions.add(primary);ui.add(panel,actions,40);
        secondary.addActionListener(e->{
            if(token==null){registering=!registering;draw();return;}
            String old=token;token=null;Session.clear();Layouts.reset();if(Layouts.current!=null)Layouts.current.dispose();draw();
            CompletableFuture.runAsync(()->{try{post("logout","",old);}catch(IOException ignored){}});
        });
        primary.addActionListener(e->{
            if(token!=null){refresh();return;}
            String user=name.getText().strip();
            char[] secret=password.getPassword();
            if(registering && !java.util.Arrays.equals(secret,confirm.getPassword())){
                notice.setText("两次密码输入不一致");java.util.Arrays.fill(secret,'\0');return;
            }
            String data="name="+URLEncoder.encode(user,UTF_8)+"&password="+URLEncoder.encode(new String(secret),UTF_8);
            java.util.Arrays.fill(secret,'\0');
            password.setText("");confirm.setText("");
            boolean create=registering;
            request(create?"register":remember.isSelected()?"login?remember=1":"login",data,null,value->{
                if(create && value.equals("CREATED")){
                    account=user;registering=false;draw();notice.setText("注册成功，请输入密码登录");return;
                }
                if(!create && value.matches("[a-zA-Z0-9_-]{43}")){
                    account=user;token=value;Session.clear();
                    if(remember.isSelected()&&!Session.remember(user,value))JOptionPane.showMessageDialog(window,"Windows 加密存储不可用，本次仅临时登录");
                    draw();refresh();return;
                }
                notice.setText("请检查社区服务配置");
            });
        });
        return panel;
    }
    static void draw(){
        JPanel panel=form();
        window.setContentPane(panel);window.getRootPane().setDefaultButton(primary);
        window.pack();window.setSize(420,window.getHeight());window.setLocationRelativeTo(window.getOwner());
        window.validate();window.repaint();
    }
    static void refresh(){
        request("check","",token,value->{
            long end=Long.parseLong(value);
            notice.setText("已授权   ·   有效至 "+Instant.ofEpochSecond(end).atZone(ZoneId.systemDefault()).toLocalDateTime());
        });
    }
    static void request(String op,String form,String key,java.util.function.Consumer<String> success){
        var parent=window;
        primary.setEnabled(false);secondary.setEnabled(false);notice.setText("正在连接社区…");
        new SwingWorker<String,Void>(){
            protected String doInBackground() throws Exception{return post(op,form,key);}
            protected void done(){
                if(parent!=window || !parent.isDisplayable())return;
                primary.setEnabled(true);secondary.setEnabled(true);
                try{success.accept(get());}
                catch(Exception ex){
                    Throwable c=ex.getCause();
                    String message=c!=null && c.getClass()==IOException.class?c.getMessage():"连接失败，请检查网络和社区服务";
                    if(key!=null && message.contains("登录已失效")){token=null;Session.clear();Layouts.reset();draw();}
                    notice.setText(message);
                }
            }
        }.execute();
    }
}
