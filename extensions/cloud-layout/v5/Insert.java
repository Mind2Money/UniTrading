import java.nio.file.*;
import jdk.internal.org.objectweb.asm.*;
public class Insert implements Opcodes {
 static int count;
 public static void main(String[] args)throws Exception{
  Path path=Path.of(args[0]);
  ClassReader reader=new ClassReader(Files.readAllBytes(path));
  ClassWriter writer=new ClassWriter(reader,ClassWriter.COMPUTE_MAXS);
  reader.accept(new ClassVisitor(ASM8,writer){
   public FieldVisitor visitField(int a,String n,String d,String sig,Object v){
    if(n.endsWith("$delegate") && d.equals("Lkotlin/Lazy;"))a&=~ACC_FINAL;
    return super.visitField(a,n,d,sig,v);
   }
   public MethodVisitor visitMethod(int a,String n,String d,String sig,String[] ex){
    return new MethodVisitor(ASM8,super.visitMethod(a,n,d,sig,ex)){
     boolean settings,templates;
     public void visitLdcInsn(Object x){ if("open-settings".equals(x)) settings=true;if("settings-templates".equals(x))templates=true;
      if("布局".equals(x)&&args[0].contains("ChartSplitWorkspace")){count++;}
      super.visitLdcInsn(x); }
     public void visitCode(){
      super.visitCode();
      if(n.equals("desktopApplication") && d.equals("([Ljava/lang/String;)V")){
       mv.visitMethodInsn(INVOKESTATIC,"com/unitrading/MainKt","defaultDataDirectory","()Ljava/nio/file/Path;",false);
       mv.visitMethodInsn(INVOKESTATIC,"com/unitrading/license/Snapshot","startup","(Ljava/nio/file/Path;)V",false);
       count++;
      }
     }
     public void visitMethodInsn(int opcode,String owner,String method,String desc,boolean itf){
      if(templates && method.equals("SettingsRow")){
       templates=false;count++;
       for(int i=0;i<6;i++)mv.visitInsn(POP2);
       return;
      }
      if(method.equals("TradingScreen$lambda$10$0$145") && n.equals("TradingScreen$lambda$10$0")){
       mv.visitInsn(DUP);
       mv.visitFieldInsn(PUTSTATIC,"com/unitrading/license/Live","selected","Landroidx/compose/runtime/MutableState;");
      }
      boolean screen=method.equals("TradingScreen") && args[0].endsWith("MainKt.class");
      if(screen){
        mv.visitVarInsn(ALOAD,0);mv.visitVarInsn(ALOAD,3);
        mv.visitMethodInsn(INVOKESTATIC,"com/unitrading/license/Live","begin","(Lcom/unitrading/app/TradingRuntime;Landroidx/compose/runtime/Composer;)V",false);
      }
      super.visitMethodInsn(opcode,owner,method,desc,itf);
      if(screen){
       mv.visitVarInsn(ALOAD,3);
       mv.visitMethodInsn(INVOKEINTERFACE,"androidx/compose/runtime/Composer","endMovableGroup","()V",true);count++;
      }
      if(method.equals("ChartLayoutMenu") && args[0].endsWith("TradingScreenKt.class")){
       count++;
       mv.visitVarInsn(ALOAD,43);
       mv.visitMethodInsn(INVOKESTATIC,"com/unitrading/license/Chip","show","(Landroidx/compose/runtime/Composer;)V",false);
      }
      if(settings && method.equals("RailToggle")){
       settings=false;count++;
       String icons="com/unitrading/ui/AppIcons";
       mv.visitFieldInsn(GETSTATIC,icons,"INSTANCE","L"+icons+";");
       mv.visitMethodInsn(INVOKEVIRTUAL,icons,"getAccountCircle","()Landroidx/compose/ui/graphics/vector/ImageVector;",false);
       mv.visitLdcInsn("社区");mv.visitLdcInsn("open-community");
       mv.visitInsn(ICONST_0);mv.visitInsn(ICONST_0);mv.visitInsn(ACONST_NULL);
       mv.visitFieldInsn(GETSTATIC,"com/unitrading/license/Community","OPEN","Lkotlin/jvm/functions/Function0;");
       mv.visitVarInsn(ALOAD,50);mv.visitIntInsn(SIPUSH,3504);mv.visitIntInsn(BIPUSH,48);
       mv.visitMethodInsn(opcode,owner,method,desc,itf);
      }
     }
    };
   }
  },0);
  if(count!=(args[0].endsWith("TradingRuntime.class")?0:args[0].endsWith("MainKt.class")?2:1))throw new Exception("Unexpected desktop rail "+count+" "+path);
  Files.write(path,writer.toByteArray());
 }
}
