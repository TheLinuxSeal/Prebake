package prebake.baker;

import java.util.Set;
import java.util.TreeSet;

import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.RecordComponentVisitor;
import org.objectweb.asm.TypePath;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.tree.ClassNode;

/**
 * Lists the classes a class file needs at runtime: supertypes, field and method descriptors, generic signatures,
 * instructions, constants and method handles.
 *
 * <p>Annotations are left out. The JVM ignores annotations whose class is missing, so a reference that only appears
 * in an annotation (such as {@code org.jetbrains.annotations.Nullable}, which mixins often carry into their
 * targets) can never break a baked class.
 */
public final class ReferenceScanner {
    private ReferenceScanner() {
    }

    /** Binary (dotted) names of all classes referenced outside annotations, excluding arrays and the class itself. */
    public static Set<String> referencedClasses(byte[] classFile) {
        Set<String> found = new TreeSet<>();

        // ClassRemapper funnels every type reference through Remapper.map; record instead of renaming.
        // Remapper(int) would avoid the deprecation, but ASM 9.8 and older lack it, and the bake runs on
        // whatever ASM the server's Fabric Loader ships.
        @SuppressWarnings("deprecation")
        Remapper recorder = new Remapper() {
            @Override
            public String map(String internalName) {
                if (internalName != null && !internalName.startsWith("[")) {
                    found.add(internalName.replace('/', '.'));
                }

                return internalName;
            }
        };

        ClassReader reader = new ClassReader(classFile);
        // ClassNode, not a bare ClassVisitor: ClassRemapper skips members whose delegate visitor is null.
        reader.accept(new AnnotationStripper(new ClassRemapper(new ClassNode(), recorder)), ClassReader.SKIP_FRAMES);
        found.remove(reader.getClassName().replace('/', '.'));

        return found;
    }

    /** Drops every annotation of a class and its members before they reach the next visitor. */
    private static final class AnnotationStripper extends ClassVisitor {
        AnnotationStripper(ClassVisitor next) {
            super(Opcodes.ASM9, next);
        }

        @Override
        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            return null;
        }

        @Override
        public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath, String descriptor, boolean visible) {
            return null;
        }

        @Override
        public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
            FieldVisitor next = super.visitField(access, name, descriptor, signature, value);

            return next == null ? null : new FieldVisitor(api, next) {
                @Override
                public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                    return null;
                }

                @Override
                public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath, String desc, boolean visible) {
                    return null;
                }
            };
        }

        @Override
        public RecordComponentVisitor visitRecordComponent(String name, String descriptor, String signature) {
            RecordComponentVisitor next = super.visitRecordComponent(name, descriptor, signature);

            return next == null ? null : new RecordComponentVisitor(api, next) {
                @Override
                public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                    return null;
                }

                @Override
                public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath, String desc, boolean visible) {
                    return null;
                }
            };
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
            MethodVisitor next = super.visitMethod(access, name, descriptor, signature, exceptions);

            return next == null ? null : new MethodVisitor(api, next) {
                @Override
                public AnnotationVisitor visitAnnotationDefault() {
                    return null;
                }

                @Override
                public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                    return null;
                }

                @Override
                public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath, String desc, boolean visible) {
                    return null;
                }

                @Override
                public AnnotationVisitor visitParameterAnnotation(int parameter, String desc, boolean visible) {
                    return null;
                }

                @Override
                public AnnotationVisitor visitInsnAnnotation(int typeRef, TypePath typePath, String desc, boolean visible) {
                    return null;
                }

                @Override
                public AnnotationVisitor visitTryCatchAnnotation(int typeRef, TypePath typePath, String desc, boolean visible) {
                    return null;
                }

                @Override
                public AnnotationVisitor visitLocalVariableAnnotation(int typeRef, TypePath typePath, Label[] start, Label[] end,
                        int[] index, String desc, boolean visible) {
                    return null;
                }
            };
        }
    }
}
