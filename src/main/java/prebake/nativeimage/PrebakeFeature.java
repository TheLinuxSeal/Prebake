package prebake.nativeimage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Set;
import org.graalvm.nativeimage.hosted.Feature;
import org.graalvm.nativeimage.hosted.RuntimeProxyCreation;
import org.graalvm.nativeimage.hosted.RuntimeReflection;

/**
 * Build-time registrations for a baked Fabric server ({@code --features=prebake.nativeimage.PrebakeFeature}, added
 * by {@code prebake native}).
 *
 * <p>With Fabric API's generated event invokers replaced by proxies ({@link FabricEventSubstitutions}), every event
 * listener interface needs a proxy class, its listener method callable by reflection, and its array class
 * ({@code ArrayBackedEvent} creates listener arrays reflectively). The tracing agent cannot record these: on the JVM,
 * Fabric API generates classes instead. So they come from the class path ({@link EventTypeScanner}).
 */
public final class PrebakeFeature implements Feature {
    @Override
    public String getDescription() {
        return "Prebake: Fabric API event invokers without runtime class generation";
    }

    /** Fabric's entrypoint interfaces, which method reference entrypoints implement through a proxy. */
    private static final List<String> ENTRYPOINT_TYPES = List.of(
            "net.fabricmc.api.ModInitializer",
            "net.fabricmc.api.DedicatedServerModInitializer",
            "net.fabricmc.api.ClientModInitializer",
            "net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint");

    @Override
    public void beforeAnalysis(BeforeAnalysisAccess access) {
        registerEntrypointProxies(access);
        registerEventTypes(access);
    }

    /** See {@link MethodHandleProxySupport}. */
    private static void registerEntrypointProxies(BeforeAnalysisAccess access) {
        for (String name : ENTRYPOINT_TYPES) {
            Class<?> type = access.findClassByName(name);
            if (type == null) continue;

            try {
                RuntimeProxyCreation.register(type);
                RuntimeReflection.registerAllMethods(type);
            } catch (LinkageError e) {
                // a client-only entrypoint type on a server class path
            }
        }
    }

    /**
     * Every version of Fabric API creates listener arrays reflectively ({@code Array.newInstance}); with the
     * generated invokers of 2.x replaced, listener interfaces also need proxies and their methods.
     */
    private static void registerEventTypes(BeforeAnalysisAccess access) {
        if (access.findClassByName("net.fabricmc.fabric.api.event.Event") == null) return;
        boolean proxies = access.findClassByName(FabricEventSubstitutions.FACTORY) != null;

        Set<String> names;

        try {
            names = EventTypeScanner.scan(access.getApplicationClassPath());
        } catch (IOException e) {
            throw new UncheckedIOException("cannot scan the class path for Fabric event types", e);
        }

        int registered = 0;
        int unusable = 0;

        for (String name : names) {
            Class<?> type = access.findClassByName(name);
            if (type == null || !type.isInterface()) continue;

            try {
                RuntimeReflection.register(type, type.arrayType());

                if (proxies) {
                    RuntimeProxyCreation.register(type);
                    RuntimeReflection.registerAllMethods(type); // CombinedInvokerFactory.create looks for its abstract method

                    for (Method method : type.getMethods()) {
                        if (Modifier.isAbstract(method.getModifiers())) RuntimeReflection.register(method);
                    }
                }

                registered++;
            } catch (LinkageError e) {
                // Refers to a class that is not there, such as a client event on a server: cannot be used anyway.
                unusable++;
            }
        }

        System.out.printf("[prebake] %d Fabric event listener interfaces registered" + (proxies ? " for native invokers" : "")
                + " (%d skipped: they refer to classes that are not on the class path, such as client-only ones)%n", registered, unusable);
    }
}
