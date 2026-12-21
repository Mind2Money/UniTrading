package com.unitrading.license;

import javax.swing.*;
import java.awt.image.BufferedImage;
import org.junit.Test;
import static org.junit.Assert.*;

public class LayoutMenuTest {
    @Test public void roundedFrameIncludesFixedInsetsInBothThemes() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            for(boolean dark: new boolean[]{false,true}) {
                var ui = new Look(dark);
                var menu = ui.box();
                ui.menuTitle(menu);
                ui.add(menu,ui.row("保存布局","save","Ctrl + S",null,false,false,()->{}),36);
                for(boolean scroll: new boolean[]{false,true}) {
                    var panel=ui.menuFrame(scroll ? new JScrollPane(menu) : menu);
                    panel.setSize(274,86);
                    panel.doLayout();
                    var image=new BufferedImage(274,86,BufferedImage.TYPE_INT_ARGB);
                    var g=image.createGraphics();
                    panel.printAll(g);g.dispose();
                    for (int x:new int[]{0,273}) for (int y:new int[]{0,85})
                        assertEquals(0,image.getRGB(x,y) >>> 24);
                    assertEquals(ui.bg.getRGB(),image.getRGB(130,3));
                    assertEquals(6,panel.getComponent(0).getY());
                }
            }
        });
    }
}
