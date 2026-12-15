package prebake.nativeimage;

import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;
import java.lang.invoke.MethodHandles;
import java.util.ServiceLoader;
import java.util.function.BooleanSupplier;

/**
 * Log4j API 2.22 (Minecraft 1.21.x) looks services up through a lambda it creates at run time with
 * {@code LambdaMetafactory}, so that {@link ServiceLoader} runs in the caller's module. A native image cannot define
 * that class, Log4j then finds no provider and falls back to its simple console logger. On a class path every
 * caller is in the unnamed module, so loading directly is the same lookup. Newer Log4j (2.24+, Minecraft 26.x) has
 * no such method.
 */
final class Log4jSubstitutions {
    static final String SERVICE_LOADER_UTIL = "org.apache.logging.log4j.util.ServiceLoaderUtil";

    private Log4jSubstitutions() {
    }

    /** True if the image's Log4j has the run-time lambda. */
    static final class HasCallServiceLoader implements BooleanSupplier {
        @Override
        public boolean getAsBoolean() {
            try {
                Class.forName(SERVICE_LOADER_UTIL, false, HasCallServiceLoader.class.getClassLoader())
                        .getDeclaredMethod("callServiceLoader", MethodHandles.Lookup.class, Class.class, ClassLoader.class, boolean.class);
                return true;
            } catch (ReflectiveOperationException | LinkageError e) {
                return false;
            }
        }
    }
}

@TargetClass(className = Log4jSubstitutions.SERVICE_LOADER_UTIL, onlyWith = Log4jSubstitutions.HasCallServiceLoader.class)
final class Target_org_apache_logging_log4j_util_ServiceLoaderUtil {
    private Target_org_apache_logging_log4j_util_ServiceLoaderUtil() {
    }

    @Substitute
    static <T> Iterable<T> callServiceLoader(MethodHandles.Lookup lookup, Class<T> serviceType, ClassLoader classLoader, boolean verbose) {
        return ServiceLoader.load(serviceType, classLoader);
    }
}
