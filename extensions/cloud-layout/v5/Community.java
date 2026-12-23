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
                case 404 -> "设备已退出或服务端需要升级";
                case 429 -> "操作过于频繁，请一分钟后再试";
                default -> "授权服务异常（HTTP "+code+"）";
            });
            try(var in=con.getInputStream()){
                int limit=op.equals("devices")?8388608:256;
                byte[] bytes=in.readNBytes(limit+1);
                if(bytes.length>limit)throw new IOException("社区响应过大");
                return new String(bytes,UTF_8);
            }
        } finally {con.disconnect();}
    }
    static JDialog window;
    static volatile String token,account;
    static JLabel notice;
    static JButton primary,secondary;
    static boolean changing;
    static void open(){
        if(window!=null && window.isDisplayable()){window.toFront();return;}
        window=new JDialog(KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow(),"UniTrading  ·  社区",Dialog.ModalityType.MODELESS);
        window.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        changing=false;
        draw();
        window.setLocationRelativeTo(window.getOwner());
        window.setVisible(true);
        if(token!=null) refresh();
    }
    static JLabel expiry;
    static void field(Look palette, JPanel panel, JTextField input, String title) {
        palette.label(panel,title,13,palette.fg,25).setLabelFor(input);
        input.setForeground(palette.fg);
        input.setFont(Look.font(15,false));
        input.setCaretColor(palette.accent);
        input.setBackground(palette.bg);
        input.setOpaque(false);
        input.setBorder(BorderFactory.createEmptyBorder(0,12,0,12));
        var frame=new JPanel(new BorderLayout()){
            protected void paintComponent(Graphics gr){
                var g=Look.canvas(gr);
                g.setColor(input.isEditable()?palette.bg:palette.hover);
                g.fillRoundRect(1,1,getWidth()-2,getHeight()-2,16,16);
                g.setColor(input.isFocusOwner()?palette.accent:palette.edge);
                g.setStroke(new BasicStroke(input.isFocusOwner()?2f:1f));
                g.drawRoundRect(1,1,getWidth()-3,getHeight()-3,16,16);
                g.dispose();
            }
        };
        input.addFocusListener(new java.awt.event.FocusAdapter(){
            public void focusGained(java.awt.event.FocusEvent e){frame.repaint();}
            public void focusLost(java.awt.event.FocusEvent e){frame.repaint();}
        });
        frame.setOpaque(false);frame.add(input);palette.add(panel,frame,42);
        panel.add(Box.createVerticalStrut(7));
    }
    static String localExpiry(long seconds){
        return Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd  HH:mm:ss"));
    }
    static JPanel form(){
        boolean logged=token!=null;
        Look ui=new Look();
        JPanel panel=ui.box();
        panel.setBorder(BorderFactory.createEmptyBorder(20,24,20,24));
        var header=new JPanel(new BorderLayout(13,0));header.setOpaque(false);
        var mark=new JLabel(new Icon(){
            public int getIconWidth(){return 44;}
            public int getIconHeight(){return 44;}
            public void paintIcon(Component c,Graphics gr,int x,int y){
                var g=Look.canvas(gr);g.translate(x,y);
                g.setColor(ui.accent);g.fillRoundRect(0,0,44,44,22,22);g.setColor(Color.WHITE);
                for(int i=0;i<3;i++){
                    int a=10+9*i,b=23-5*i;
                    g.drawLine(a+3,b-4,a+3,b+14);g.fillRoundRect(a,b,6,10,3,3);
                }
                g.dispose();
            }
        });
        header.add(mark,BorderLayout.WEST);
        var titles=ui.box();
        ui.label(titles,"UniTrading   /   社区",12,ui.accent,20);
        ui.label(titles,logged?account:changing?"首次登录 · 修改密码":"登录社区",21,ui.fg,32);
        header.add(titles,BorderLayout.CENTER);ui.add(panel,header,54);
        panel.add(Box.createVerticalStrut(12));
        expiry=null;
        if(logged){
            var card=ui.box();card.setBackground(ui.hover);
            card.setBorder(BorderFactory.createEmptyBorder(9,14,9,14));
            ui.label(card,"软件授权  ·  到期时间（本地）",12,ui.muted,21);
            expiry=ui.label(card,"正在核对授权…",15,ui.fg,26);
            expiry.setFont(Look.font(15,true));ui.add(panel,ui.menuFrame(card),80);
        }else{
            ui.label(panel,changing?"请重新输入临时密码，再设置社区专用的新密码。":"请使用社区账号登录，请勿输入交易密码。",13,ui.muted,24);
        }
        panel.add(Box.createVerticalStrut(12));
        JTextField name=new JTextField(account==null?"":account);
        JPasswordField password=new JPasswordField(),next=new JPasswordField(),confirm=new JPasswordField();
        JCheckBox remember=ui.option("自动登录",true);
        if(!logged){
            field(ui,panel,name,"社区账号");
            name.setEditable(!changing);
            field(ui,panel,password,changing?"临时密码":"密码");
            if(changing){
                field(ui,panel,next,"新密码（12–128 个字符）");
                field(ui,panel,confirm,"再次输入新密码");
            }
            var options=new JPanel(new BorderLayout());options.setOpaque(false);
            JCheckBox visible=ui.option("显示密码",false);
            char echo=password.getEchoChar();
            visible.addActionListener(e->{
                char ch=visible.isSelected()?0:echo;
                for(var field:new JPasswordField[]{password,next,confirm})field.setEchoChar(ch);
            });
            options.add(remember,BorderLayout.WEST);
            options.add(visible,BorderLayout.EAST);ui.add(panel,options,34);
        }else{
            var devices=ui.button("管理登录设备",false);
            devices.addActionListener(e->showDevices());
            ui.add(panel,devices,40);
            panel.add(Box.createVerticalStrut(6));
        }
        notice=ui.label(panel," ",13,ui.muted,38);
        primary=ui.button(logged?"刷新授权":changing?"改密并登录":"登录",true);
        secondary=ui.button(logged?"退出登录":changing?"返回登录":"取消",false);
        JPanel actions=new JPanel(new GridLayout(1,2,10,0));actions.setOpaque(false);
        actions.add(secondary);actions.add(primary);ui.add(panel,actions,40);
        secondary.addActionListener(e->{
            if(token==null){
                if(changing){changing=false;draw();}else window.dispose();
                return;
            }
            String old=token;token=null;Session.clear();Layouts.reset();if(Layouts.current!=null)Layouts.current.dispose();draw();
            CompletableFuture.runAsync(()->{try{post("logout","",old);}catch(IOException ignored){}});
        });
        primary.addActionListener(e->{
            if(token!=null){refresh();return;}
            String user=name.getText().strip();
            char[] secret=password.getPassword(), fresh=next.getPassword(), again=confirm.getPassword();
            boolean keep=remember.isSelected();
            try{
                String first=new String(secret), chosen=new String(fresh);
                if(first.isEmpty()||user.isEmpty()){notice.setText("请填写账号和密码");return;}
                if(changing && (!java.util.Arrays.equals(fresh,again)||chosen.isBlank()||chosen.codePointCount(0,chosen.length())<12
                    ||chosen.codePointCount(0,chosen.length())>128||chosen.equalsIgnoreCase(first)||chosen.equalsIgnoreCase(user))){
                    notice.setText("请确认新密码一致，至少 12 位且不同于账号和临时密码");return;
                }
                String data="name="+URLEncoder.encode(user,UTF_8)+"&password="+URLEncoder.encode(first,UTF_8)
                    +"&platform="+(Session.vault==null?"windows":"macos")+(changing?"&new_password="+URLEncoder.encode(chosen,UTF_8):"");
                request((changing?"activate":"login")+(keep?"?remember=1":""),data,null,value->{
                    if(value.equals("CHANGE_REQUIRED")){
                        account=user;changing=true;draw();
                        notice.setText("请再次填写临时密码，并设置新密码");return;
                    }
                    if(value.matches("[a-zA-Z0-9_-]{43}")){
                        account=user;token=value;changing=false;Session.clear();
                        if(keep&&!Session.remember(user,value))JOptionPane.showMessageDialog(window,"系统加密存储不可用，本次仅临时登录");
                        Live.restoreLinks();draw();refresh();return;
                    }
                    notice.setText("请检查社区服务配置");
                });
            }finally{
                for(char[] chars:new char[][]{secret,fresh,again})java.util.Arrays.fill(chars,(char)0);
                password.setText("");next.setText("");confirm.setText("");
            }
        });
        return panel;
    }
    record Device(String id,String label,boolean current){
        public String toString(){return label;}
    }
    static java.util.List<Device> devices(String response) {
        if(!response.startsWith("UTD1\n"))throw new IllegalArgumentException();
        var rows=new java.util.ArrayList<Device>();
        for(var line:response.substring(5).split("\n")){
            var f=line.split("\t");
            if(f.length!=5||!f[0].matches("[a-f0-9]{24}")||!f[4].matches("[01]"))throw new IllegalArgumentException();
            String platform=switch(f[1]){case "windows" -> "Windows";case "android" -> "Android";case "macos" -> "macOS";default -> "旧版设备";};
            var seen=Instant.ofEpochSecond(Long.parseLong(f[3])).atZone(ZoneId.systemDefault());
            boolean local=f[4].equals("1");
            rows.add(new Device(f[0],platform+" · "+f[0].substring(18)+"     "+
                (f[3].equals("0")?"旧版登录":seen.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")))
                +(local?"    当前设备":""),local));
        }
        if(rows.stream().filter(Device::current).count()!=1)throw new IllegalArgumentException();
        return rows;
    }
    static void showDevices(){
        String key=token;
        if(key==null||!primary.isEnabled())return;
        request("devices","",key,reply->{
            notice.setText(" ");
            var list=new JList<>(devices(reply).toArray(Device[]::new));
            list.setFixedCellHeight(34);list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
            var pane=new JScrollPane(list);pane.setPreferredSize(new Dimension(386,190));
            int answer=JOptionPane.showOptionDialog(window,new Object[]{"最近活动    ·    仅管理社区登录，不影响交易连接",pane},
                "登录设备",JOptionPane.DEFAULT_OPTION,JOptionPane.PLAIN_MESSAGE,null,new String[]{"关闭","退出所选设备"},"关闭");
            Device device=list.getSelectedValue();
            if(answer!=1||!key.equals(token))return;
            if(device==null||device.current()){notice.setText("请选择其他设备。当前设备请用退出登录");return;}
            if(JOptionPane.showConfirmDialog(window,"退出此社区登录？\n"+device.label(),"设备管理",
                JOptionPane.OK_CANCEL_OPTION)!=JOptionPane.OK_OPTION)return;
            request("device-revoke","id="+device.id(),key,v->notice.setText("已退出所选设备"));
        });
    }
    static void draw(){
        JPanel panel=form();
        window.setContentPane(panel);window.getRootPane().setDefaultButton(primary);
        window.pack();window.setSize(448,window.getHeight());window.setLocationRelativeTo(window.getOwner());
        window.validate();window.repaint();
    }
    static void refresh(){
        if(expiry!=null)expiry.setText("等待授权确认");
        request("check","",token,value->{
            long end=Long.parseLong(value);
            if(expiry!=null)expiry.setText("已授权    "+localExpiry(end));
            notice.setText(" ");
        });
    }
    static void request(String op,String form,String key,java.util.function.Consumer<String> success){
        var parent=window;
        primary.setEnabled(false);secondary.setEnabled(false);notice.setText("正在连接社区…");
        new SwingWorker<String,Void>(){
            protected String doInBackground() throws Exception{return post(op,form,key);}
            protected void done(){
                if(parent!=window || !parent.isDisplayable() || (key!=null && !key.equals(token)))return;
                primary.setEnabled(true);secondary.setEnabled(true);
                try{success.accept(get());}
                catch(Exception ex){
                    Throwable c=ex.getCause();
                    String message=c!=null && c.getClass()==IOException.class?c.getMessage():"连接失败，请检查网络和社区服务";
                    if(key!=null && message.contains("登录已失效")){token=null;Session.clear();Layouts.reset();draw();}
                    if(op.equals("check") && expiry!=null)expiry.setText("授权未确认");
                    notice.setText(message);
                }
            }
        }.execute();
    }
}
