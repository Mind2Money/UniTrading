package com.unitrading.license;
import androidx.compose.runtime.Composer;
import androidx.compose.ui.Modifier;
import androidx.compose.ui.graphics.vector.ImageVector;
import com.unitrading.ui.AppIcons;
import com.unitrading.ui.AlertCenterKt;
import kotlin.Unit;
import kotlin.jvm.functions.Function0;
import java.lang.reflect.Method;

public final class Chip {
    private static final Method toolbar = resolveToolbar();
    private static Method resolveToolbar(){
        try {
            Method method = com.unitrading.chart.ChartOverlayKt.class.getDeclaredMethod("ToolbarChip",
                String.class, Function0.class, String.class, Modifier.class, boolean.class,
                ImageVector.class, ImageVector.class, Composer.class, int.class, int.class);
            method.setAccessible(true);
            return method;
        } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
    }
    public static void show(Composer c){
        try {
            toolbar.invoke(null, "布局设置", Layouts.OPEN, "chart-layout-settings", null, false,
                AppIcons.INSTANCE.getFolder(), null, c, 390, 72);
        } catch (ReflectiveOperationException e) { throw new IllegalStateException(e.getCause()==null?e:e.getCause()); }
    }
    public static void alert(Function0<Unit> open, Composer c){
        c.startReplaceGroup(123981435);
        if(open != null) AlertCenterKt.AlertButton(open,c,0);
        c.endReplaceGroup();
    }
}
