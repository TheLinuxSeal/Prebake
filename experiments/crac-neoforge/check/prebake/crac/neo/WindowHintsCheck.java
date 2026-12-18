package prebake.crac.neo;

import org.objectweb.asm.tree.ClassNode;

/** Lets TestMove call the package-private {@link WindowHints}. */
public final class WindowHintsCheck {
    private WindowHintsCheck() {}

    public static String apply(ClassNode c) {
        return WindowHints.apply(c);
    }
}
