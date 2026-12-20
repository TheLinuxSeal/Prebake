package prebake.neoforge;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import prebake.agent.Log;
import prebake.neoforge.MissingReferences.Missing;

/**
 * What Mixin could not do in the bake JVM. Mixin's classes call this when something fails (see
 * {@link NeoForgePatches}), because it keeps no list itself: a required mixin throws, for a class that may never load
 * in the game, and the others only leave a line in the log, or nothing at all.
 */
public final class MixinProblems {
    enum Kind {
        /** The mixin could not be applied, and its config says it has to be: the target class cannot load. */
        BREAKS_CLASS,
        /** The mixin could not be applied, and Mixin went on without it. */
        SKIPPED,
        /** An injection of the mixin found no place in the target class. The rest of the mixin is applied. */
        NO_PLACE,
        /** The class the mixin is for does not exist. Normal if it is of a mod that is not installed. */
        NO_TARGET
    }

    /**
     * @param mixin  the mixin class
     * @param target the class it is for
     * @param detail Mixin's message, or the injection
     */
    record Problem(Kind kind, String mixin, String target, String detail) {
    }

    private static final Pattern TARGET = Pattern.compile("@Mixin target (\\S+) ");
    private static final Pattern STEPS = Pattern.compile("(?s)\\s*\\[[^\\[\\]]*Applicator Phase ->.*$");
    private static final Pattern DESCRIPTOR = Pattern.compile("\\((?:\\[*(?:[BCDFIJSZ]|L[\\w/$]+;))*\\)\\[*(?:[VBCDFIJSZ]|L[\\w/$]+;)");
    private static final Set<Problem> problems = new LinkedHashSet<>();

    private MixinProblems() {
    }

    static synchronized List<Problem> all() {
        return new ArrayList<>(problems);
    }

    static synchronized void clear() {
        problems.clear();
    }

    private static synchronized void add(Kind kind, String mixin, String target, String detail) {
        problems.add(new Problem(kind, mixin.replace('/', '.'), target.replace('/', '.'), brief(detail)));
    }

    /**
     * Mixin's message without its own steps ({@code [INJECT_PREPARE Applicator Phase -> ...]}), and with
     * {@code (Type, int)} for {@code (Lsome/Type;I)V}.
     */
    static String brief(String message) {
        if (message == null) return "no reason given";
        String brief = STEPS.matcher(message).replaceFirst("").replace(" No refMap loaded.", "");
        return DESCRIPTOR.matcher(brief).replaceAll(descriptor -> Matcher.quoteReplacement(Missing.parameters(descriptor.group())));
    }

    /** {@code MixinProcessor.handleMixinError}: {@code {target class or config, InvalidMixinException}}. */
    public static void failed(Object[] call) {
        try {
            Object mixin = get(call[1], "getMixin");
            if (mixin == null) return;
            boolean required = (Boolean) get(get(mixin, "getConfig"), "isRequired");
            add(required ? Kind.BREAKS_CLASS : Kind.SKIPPED, (String) get(mixin, "getClassName"), (String) call[0], message((Throwable) call[1]));
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.warn("cannot note a failed mixin", e);
        }
    }

    /** Mixin's message, and what it leaves to the cause: "Unexpected ClassMetadataNotFoundException whilst transforming the mixin class:". */
    static String message(Throwable error) {
        String message = brief(error.getMessage());
        Throwable cause = error.getCause();
        return message.endsWith(":") && cause != null ? message + " " + brief(cause.getMessage()) : message;
    }

    /** {@code MixinInfo.handleTargetError}: {@code {mixin, message}}. */
    public static void noTarget(Object[] call) {
        try {
            Matcher target = TARGET.matcher((String) call[1]);
            if (target.find()) add(Kind.NO_TARGET, (String) get(call[0], "getClassName"), target.group(1), (String) call[1]);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.warn("cannot note a missing mixin target", e);
        }
    }

    /** {@code InjectionInfo.postInject}: {@code {injection, places found, places required}}, for every injection. */
    public static void injected(Object[] call) {
        int found = (Integer) call[1], required = (Integer) call[2];
        if (found > 0 && found >= required) return;

        try {
            Object mixin = get(get(call[0], "getMixin"), "getMixin"); // the mixin for this target, then the mixin
            String annotation = call[0].getClass().getSimpleName().replace("InjectionInfo", "");
            add(found < required ? Kind.BREAKS_CLASS : Kind.NO_PLACE, (String) get(mixin, "getClassName"),
                    (String) get(get(call[0], "getMixin"), "getTargetClassRef"), annotation + " " + get(call[0], "getMethodName"));
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.warn("cannot note an injection without a place", e);
        }
    }

    private static Object get(Object owner, String getter) throws ReflectiveOperationException {
        Method method = owner.getClass().getMethod(getter);
        Hooks.openTo(method.getDeclaringClass());
        method.setAccessible(true);
        return method.invoke(owner);
    }
}
