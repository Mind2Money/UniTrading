package com.unitrading.license;
import java.util.*;
import javax.swing.*;
import static org.junit.Assert.*;
import org.junit.Test;

public class UnifiedPickerTest {
    @Test public void sameNameRequiresAnExplicitSource() throws Exception {
        SwingUtilities.invokeAndWait(()->{
            var model=new DefaultListModel<Layouts.Item>();
            model.addElement(new Layouts.Item("TEST","a".repeat(24),"2026年12月21日 18:45",500));
            var opened=new ArrayList<String>();
            var picker=new Picker(new Look(false),model,Map.of("TEST","@NQ, 1"),Set.of(),"TEST",
                (item,op)->opened.add("cloud/"+item.title()));
            picker.sources(List.of("TEST","本地复盘"),"","",(name,op)->opened.add("device/"+name));
            picker.query.setText("test");
            picker.query.postActionEvent();
            assertTrue(opened.isEmpty());
            picker.query.setText("@NQ");
            picker.query.postActionEvent();
            picker.query.setText("复盘");
            picker.query.postActionEvent();
            assertEquals(List.of("cloud/TEST","device/本地复盘"),opened);
        });
    }
    @Test public void guestCanOpenLocalWithoutACloudAccount() throws Exception {
        SwingUtilities.invokeAndWait(()->{
            var opened=new ArrayList<String>();
            var picker=new Picker(new Look(false),new DefaultListModel<>(),Map.of(),Set.of(),"",(item,op)->fail());
            picker.sources(List.of(),"","登录社区后查看云端布局",(name,op)->fail());
            picker.query.postActionEvent();
            picker.sources(List.of("日内"),"日内","登录社区后查看云端布局",(name,op)->opened.add(op+"/"+name));
            picker.query.postActionEvent();
            assertEquals(List.of("open/日内"),opened);
        });
    }
}
