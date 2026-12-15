package graalmc.nativeimage;

import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;
import graalmc.runtime.RuntimeClassPath;
import java.io.IOException;
import java.nio.file.Path;
import java.util.jar.Manifest;
import net.fabricmc.loader.impl.util.ManifestUtil;

/**
 * Reads a class's jar manifest from the jar on disk. Fabric Loader reads Log4j's manifest this way to decide
 * whether Log4j needs its JNDI lookup patched out; through the protection domain it would get the executable.
 */
@TargetClass(ManifestUtil.class)
final class Target_net_fabricmc_loader_impl_util_ManifestUtil {
    private Target_net_fabricmc_loader_impl_util_ManifestUtil() {
    }

    @Alias
    public static native Manifest readManifest(Path codeSource) throws IOException;

    @Substitute
    public static Manifest readManifest(Class<?> cls) throws IOException {
        Path codeSource = RuntimeClassPath.locateClass(cls);
        return codeSource == null ? null : readManifest(codeSource);
    }
}
