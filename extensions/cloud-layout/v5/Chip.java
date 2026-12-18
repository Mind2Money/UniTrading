package com.unitrading.license;
import androidx.compose.runtime.Composer;
import androidx.compose.material3.ChipKt;
import kotlin.Unit;
import kotlin.jvm.functions.Function2;
import java.lang.reflect.Method;
import java.util.Arrays;
import com.unitrading.ui.AppIcons;

public final class Chip {
    static Method find(Class<?> type,String name,int n){
        return Arrays.stream(type.getMethods()).filter(m->m.getName().equals(name)&&m.getParameterCount()==n).findFirst().orElseThrow();
    }
    static final Method text=find(com.unitrading.ui.DisplayPreferencesKt.class,"LocalizedText-fLXpl1I",20);
    static final Method icon=find(androidx.compose.material3.IconKt.class,"Icon-ww6aTOc",7);
    static final Function2<Composer,Integer,Unit> label=(c,i)->{
        try{text.invoke(null,"布局设置",null,0L,0L,null,null,null,0L,null,null,0L,0,false,0,0,null,c,6,0,65534);}
        catch(Exception e){throw new IllegalStateException(e);}
        return Unit.INSTANCE;
    };
    static final Function2<Composer,Integer,Unit> folder=(c,i)->{
        try{icon.invoke(null,AppIcons.INSTANCE.getFolder(),null,null,0L,c,48,12);}
        catch(Exception e){throw new IllegalStateException(e);}
        return Unit.INSTANCE;
    };
    public static void show(Composer c){
        ChipKt.AssistChip(Layouts.OPEN,label,null,true,folder,null,null,null,null,null,null,c,0,0,2028);
    }
}
