package graalmc.baker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;
import static org.objectweb.asm.Opcodes.ACC_STATIC;
import static org.objectweb.asm.Opcodes.ALOAD;
import static org.objectweb.asm.Opcodes.ARETURN;
import static org.objectweb.asm.Opcodes.CHECKCAST;
import static org.objectweb.asm.Opcodes.DUP;
import static org.objectweb.asm.Opcodes.INVOKESPECIAL;
import static org.objectweb.asm.Opcodes.INVOKESTATIC;
import static org.objectweb.asm.Opcodes.NEW;
import static org.objectweb.asm.Opcodes.POP;
import static org.objectweb.asm.Opcodes.RETURN;
import static org.objectweb.asm.Opcodes.V21;

import java.util.Set;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;

class ReferenceScannerTest {
    @Test
    void findsReferencesInEveryPartOfAClass() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(V21, ACC_PUBLIC, "test/Subject", null, "test/Super", new String[] {"test/Iface"});

        AnnotationVisitor annotation = cw.visitAnnotation("Ltest/Marker;", true);
        annotation.visit("value", Type.getType("Ltest/InAnnotation;"));
        annotation.visitEnd();

        cw.visitField(ACC_PUBLIC, "field", "[Ltest/FieldElement;", "Ljava/util/List<Ltest/FromSignature;>;", null).visitEnd();

        MethodVisitor mv = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, "run", "(Ltest/Param;)Ltest/Result;", null, new String[] {"test/Thrown"});
        mv.visitParameterAnnotation(0, "Ltest/Marker;", false).visitEnd();
        mv.visitAnnotation("Ltest/Marker;", true).visitEnd();
        mv.visitCode();
        mv.visitTypeInsn(NEW, "test/Created");
        mv.visitInsn(DUP);
        mv.visitMethodInsn(INVOKESPECIAL, "test/Created", "<init>", "()V", false);
        mv.visitInsn(POP);
        mv.visitMethodInsn(INVOKESTATIC, "test/Owner", "call", "()V", false);
        mv.visitLdcInsn(Type.getType("Ltest/Constant;"));
        mv.visitInsn(POP);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitTypeInsn(CHECKCAST, "test/Result");
        mv.visitInsn(ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();

        MethodVisitor ctor = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitMethodInsn(INVOKESPECIAL, "test/Super", "<init>", "()V", false);
        ctor.visitInsn(RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();

        cw.visitEnd();

        Set<String> refs = ReferenceScanner.referencedClasses(cw.toByteArray());

        // test.Marker and test.InAnnotation only appear in an annotation, which the JVM tolerates being missing.
        assertEquals(Set.of(
                "test.Super", "test.Iface", "test.FieldElement", "test.FromSignature",
                "java.util.List", "test.Param", "test.Result", "test.Thrown", "test.Created", "test.Owner", "test.Constant"),
                refs);
    }
}
