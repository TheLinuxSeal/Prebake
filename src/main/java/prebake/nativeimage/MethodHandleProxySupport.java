package prebake.nativeimage;

import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandleProxies;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

/**
 * {@link MethodHandleProxies} for a native image. Since JDK 22 it defines a hidden class per interface, which an
 * image cannot do; this uses a {@link Proxy} instead, whose classes are made at build time. Fabric Loader needs it
 * for method reference entrypoints ({@code "entrypoints": {"main": ["a.B::init"]}}). {@link PrebakeFeature}
 * registers the proxies of Fabric's entrypoint interfaces; other interfaces need a proxy registration of their own.
 *
 * <p>Behaves like the JDK's: the interface's abstract methods (all of one name) call the target, adapted to each
 * method's type; {@code equals}, {@code hashCode} and {@code toString} are by identity; default methods run as
 * written; checked exceptions the interface does not declare arrive wrapped ({@link Proxy} does this).
 */
final class MethodHandleProxySupport implements InvocationHandler {
    private final Class<?> type;
    private final MethodHandle target;
    private final List<Method> methods;
    private final List<MethodHandle> adapted;

    private MethodHandleProxySupport(Class<?> type, MethodHandle target, List<Method> methods) {
        this.type = type;
        this.target = target;
        this.methods = methods;
        this.adapted = new ArrayList<>();

        for (Method method : methods) {
            MethodType methodType = MethodType.methodType(method.getReturnType(), method.getParameterTypes());
            MethodHandle handle = target.asType(methodType);
            adapted.add(method.isVarArgs() ? handle.asFixedArity() : handle);
        }
    }

    static <T> T asInterfaceInstance(Class<T> type, MethodHandle target) {
        if (!type.isInterface() || !Modifier.isPublic(type.getModifiers())) {
            throw new IllegalArgumentException("not a public interface: " + type.getName());
        }

        List<Method> methods = new ArrayList<>();
        String name = null;

        for (Method method : type.getMethods()) {
            if (!Modifier.isAbstract(method.getModifiers()) || isObjectMethod(method)) continue;

            if (name != null && !name.equals(method.getName())) {
                throw new IllegalArgumentException("not a single-method interface: " + type.getName());
            }

            name = method.getName();
            methods.add(method);
        }

        if (methods.isEmpty()) throw new IllegalArgumentException("no abstract method: " + type.getName());

        Object proxy = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, new MethodHandleProxySupport(type, target, methods));
        return type.cast(proxy);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        for (int i = 0; i < methods.size(); i++) {
            Method candidate = methods.get(i);

            if (candidate.getName().equals(method.getName()) && java.util.Arrays.equals(candidate.getParameterTypes(), method.getParameterTypes())) {
                return adapted.get(i).invokeWithArguments(args == null ? new Object[0] : args);
            }
        }

        if (isObjectMethod(method)) {
            return switch (method.getName()) {
                case "equals" -> proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                default -> "MethodHandleProxy[" + type.getName() + " -> " + target + "]";
            };
        }

        if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, args);
        throw new UnsupportedOperationException(method.toString());
    }

    static boolean isWrapper(Object object) {
        return object != null && Proxy.isProxyClass(object.getClass()) && Proxy.getInvocationHandler(object) instanceof MethodHandleProxySupport;
    }

    static MethodHandle target(Object proxy) {
        if (!isWrapper(proxy)) throw new IllegalArgumentException("not a wrapper instance: " + proxy);
        return ((MethodHandleProxySupport) Proxy.getInvocationHandler(proxy)).target;
    }

    static Class<?> type(Object proxy) {
        if (!isWrapper(proxy)) throw new IllegalArgumentException("not a wrapper instance: " + proxy);
        return ((MethodHandleProxySupport) Proxy.getInvocationHandler(proxy)).type;
    }

    private static boolean isObjectMethod(Method method) {
        return switch (method.getName()) {
            case "equals" -> method.getParameterCount() == 1 && method.getParameterTypes()[0] == Object.class;
            case "hashCode", "toString" -> method.getParameterCount() == 0;
            default -> false;
        };
    }
}

@TargetClass(MethodHandleProxies.class)
final class Target_java_lang_invoke_MethodHandleProxies {
    private Target_java_lang_invoke_MethodHandleProxies() {
    }

    @Substitute
    public static <T> T asInterfaceInstance(Class<T> intfc, MethodHandle target) {
        return MethodHandleProxySupport.asInterfaceInstance(intfc, target);
    }

    @Substitute
    public static boolean isWrapperInstance(Object x) {
        return MethodHandleProxySupport.isWrapper(x);
    }

    @Substitute
    public static MethodHandle wrapperInstanceTarget(Object x) {
        return MethodHandleProxySupport.target(x);
    }

    @Substitute
    public static Class<?> wrapperInstanceType(Object x) {
        return MethodHandleProxySupport.type(x);
    }
}
