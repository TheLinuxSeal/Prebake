package prebake.nativeimage;

import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;
import prebake.runtime.DefinedClasses;
import java.lang.invoke.MethodHandles;

/**
 * {@link MethodHandles.Lookup#defineClass} in the native executable: hands out the classes that training runs saw
 * mods generate, which the executable has compiled in ({@link DefinedClasses}). An image cannot define new classes.
 */
@TargetClass(value = MethodHandles.class, innerClass = "Lookup")
final class Target_java_lang_invoke_MethodHandles_Lookup {
    private Target_java_lang_invoke_MethodHandles_Lookup() {
    }

    @Substitute
    public Class<?> defineClass(byte[] bytes) throws IllegalAccessException {
        return DefinedClasses.define((MethodHandles.Lookup) (Object) this, bytes);
    }
}
