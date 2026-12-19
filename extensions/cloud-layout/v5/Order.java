import jdk.internal.org.objectweb.asm.*;
import java.nio.file.*;
public class Order implements Opcodes {
    static int removed, added;
    public static void main(String[] args)throws Exception {
        Path path=Path.of(args[0]);
        ClassReader r=new ClassReader(Files.readAllBytes(path));
        ClassWriter w=new ClassWriter(r,ClassWriter.COMPUTE_MAXS);
        r.accept(new ClassVisitor(ASM8,w){
            public MethodVisitor visitMethod(int a,String n,String d,String sig,String[] ex){
                var visitor=super.visitMethod(a,n,d,sig,ex);
                if(!n.equals("ChartToolbar$lambda$0"))return visitor;
                return new MethodVisitor(ASM8,visitor){
                    boolean after;
                    public void visitMethodInsn(int op,String owner,String name,String desc,boolean itf){
                        if(name.equals("AlertButton")){
                            mv.visitInsn(POP);mv.visitInsn(POP2);removed++;return;
                        }
                        if(name.equals("IndicatorChip"))after=true;
                        super.visitMethodInsn(op,owner,name,desc,itf);
                    }
                    public void visitVarInsn(int op,int slot){
                        if(after && op==ALOAD && slot==10){
                            mv.visitVarInsn(ALOAD,3);mv.visitVarInsn(ALOAD,14);
                            mv.visitMethodInsn(INVOKESTATIC,"com/unitrading/license/Chip","alert","(Lkotlin/jvm/functions/Function0;Landroidx/compose/runtime/Composer;)V",false);
                            after=false;added++;
                        }
                        super.visitVarInsn(op,slot);
                    }
                };
            }
        },0);
        if(removed!=1||added!=1)throw new IllegalStateException();
        Files.write(path,w.toByteArray());
    }
}
