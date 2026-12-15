package prebake.nativeimage;

import com.oracle.svm.core.annotate.Alias;
import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.fabricmc.fabric.impl.base.event.CombinedInvokerFactory;

/**
 * Fabric API event invokers for a native image, without class generation (see {@link NativeLoopInvoker}).
 *
 * <ul>
 *     <li>Events get a plain {@code ArrayBackedEvent}, never a {@code StableInvoker}, which defines hidden classes
 *     (even in its static initializer).</li>
 *     <li>{@code CombinedInvokerFactory} makes a {@link NativeLoopInvoker} instead of a generated loop class, and
 *     never schedules an unrolled one. With a single listener whose exceptions propagate, the listener is still its
 *     own invoker.</li>
 * </ul>
 *
 * <p>Fabric API's older event implementation (for Minecraft 1.21.x and earlier) generates nothing, so these only
 * apply when {@code CombinedInvokerFactory} exists. {@link PrebakeFeature} registers the proxies they need.
 */
final class FabricEventSubstitutions {
    static final String FACTORY = "net.fabricmc.fabric.impl.base.event.CombinedInvokerFactory";

    private FabricEventSubstitutions() {
    }

    /** True if the image has Fabric API's generated invokers. */
    static final class Present implements BooleanSupplier {
        @Override
        public boolean getAsBoolean() {
            try {
                Class.forName(FACTORY, false, Present.class.getClassLoader());
                return true;
            } catch (ClassNotFoundException | LinkageError e) {
                return false;
            }
        }
    }
}

@TargetClass(className = "net.fabricmc.fabric.impl.base.event.EventFactoryImpl", onlyWith = FabricEventSubstitutions.Present.class)
final class Target_net_fabricmc_fabric_impl_base_event_EventFactoryImpl {
    @Alias
    private static Set<Object> ARRAY_BACKED_EVENTS;

    private Target_net_fabricmc_fabric_impl_base_event_EventFactoryImpl() {
    }

    @Substitute
    @SuppressWarnings("unchecked")
    public static <T> Event<T> createArrayBacked(Class<? super T> type, Function<T[], T> invokerFactory) {
        if (invokerFactory instanceof CombinedInvokerFactory<?>) {
            Class<?> factoryType = ((Target_net_fabricmc_fabric_impl_base_event_CombinedInvokerFactory) (Object) invokerFactory).type;

            if (factoryType != type) {
                throw new IllegalArgumentException("The invoker factory was created for " + factoryType.getName() + ", but the event is for " + type.getName());
            }
        }

        Object event = new Target_net_fabricmc_fabric_impl_base_event_ArrayBackedEvent(type, invokerFactory);
        ARRAY_BACKED_EVENTS.add(event);
        return (Event<T>) event;
    }
}

@TargetClass(className = "net.fabricmc.fabric.impl.base.event.ArrayBackedEvent", onlyWith = FabricEventSubstitutions.Present.class)
final class Target_net_fabricmc_fabric_impl_base_event_ArrayBackedEvent {
    @Alias
    @SuppressWarnings("unused")
    Target_net_fabricmc_fabric_impl_base_event_ArrayBackedEvent(Class<?> type, Function<?, ?> invokerFactory) {
    }
}

@TargetClass(className = FabricEventSubstitutions.FACTORY, onlyWith = FabricEventSubstitutions.Present.class)
final class Target_net_fabricmc_fabric_impl_base_event_CombinedInvokerFactory {
    @Alias
    Class<?> type;
    @Alias
    Method method;
    @Alias
    private CombinedInvokerFactory.Mode mode;
    @Alias
    private Object passValue;
    @Alias
    private int threadedParam;
    @Alias
    private EventFactory.ExceptionHandling exceptions;

    private Target_net_fabricmc_fabric_impl_base_event_CombinedInvokerFactory() {
    }

    @Substitute
    Object newLoop(Object[] listeners) {
        String eventName = type.getName();
        return NativeLoopInvoker.create(type, method, mode.name(), passValue, threadedParam, exceptions.name(),
                (exception, listener) -> CombinedInvokerFactory.listenerFailed(exception, listener, eventName), listeners);
    }

    @Substitute
    void setLoopListeners(Object loop, Object[] listeners) {
        NativeLoopInvoker.setListeners(loop, listeners);
    }

    /** No listener count gets an unrolled invoker, so {@code ArrayBackedEvent} never schedules one. */
    @Substitute
    int minUnrolled() {
        return Integer.MAX_VALUE;
    }

    @Substitute
    Object generateUnrolled(Object[] listeners) {
        return null;
    }
}
