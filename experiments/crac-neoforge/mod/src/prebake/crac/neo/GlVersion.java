package prebake.crac.neo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWErrorCallback;

/**
 * The OpenGL version a restored game asks for. In a normal launch, FML's early window tries OpenGL 4.6 down to 3.2 and
 * hands its window to Minecraft. The checkpoint run turns that window off, so Minecraft creates its own and asks for
 * 3.2 core (or what a mod changes that to): NVIDIA's driver then gives exactly that, Mesa its newest version. So in a
 * restored process, once the window code has set its hints ({@link WindowHints} routes them here), the same versions
 * as FML's are tried on a hidden window, and the newest that works is asked for.
 */
public final class GlVersion {
    /** FML's early window's list, newest first. */
    private static final int[][] VERSIONS = {{4, 6}, {4, 5}, {4, 4}, {4, 3}, {4, 2}, {4, 1}, {4, 0}, {3, 3}, {3, 2}};
    /** The hints set since the last {@link #hintsSet()}; the window code sets them on the render thread. */
    private static final Map<Integer, Integer> hints = new HashMap<>();

    private GlVersion() {}

    /** Replaces GLFW.glfwWindowHint in the window code. */
    public static void windowHint(int hint, int value) {
        GLFW.glfwWindowHint(hint, value);
        hints.put(hint, value);
    }

    /** Called after the window code's last hint, before it creates the window. */
    public static void hintsSet() {
        Map<Integer, Integer> set = new HashMap<>(hints);
        hints.clear();
        if (Times.restoredAt < 0) return; // not restored: FML's early window chose the version
        Integer major = set.get(GLFW.GLFW_CONTEXT_VERSION_MAJOR);
        Integer minor = set.get(GLFW.GLFW_CONTEXT_VERSION_MINOR);
        if (major == null || minor == null
                || set.getOrDefault(GLFW.GLFW_CLIENT_API, GLFW.GLFW_OPENGL_API) != GLFW.GLFW_OPENGL_API
                || set.getOrDefault(GLFW.GLFW_OPENGL_PROFILE, GLFW.GLFW_OPENGL_ANY_PROFILE) != GLFW.GLFW_OPENGL_CORE_PROFILE) {
            Times.mark("OpenGL version left as the game asks (no core profile version hints)");
            return;
        }

        long start = System.nanoTime();
        List<String> errors = new ArrayList<>();
        GLFWErrorCallback collect = GLFWErrorCallback.create((code, description) ->
                errors.add(String.format("0x%X %s", code, GLFWErrorCallback.getDescription(description))));
        GLFWErrorCallback previous = GLFW.glfwSetErrorCallback(collect);
        int[] found = null;
        int tried = 0;
        try {
            GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
            for (int[] v : VERSIONS) {
                if (v[0] < major || v[0] == major && v[1] <= minor) break; // not newer than what the game asks for
                tried++;
                GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, v[0]);
                GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, v[1]);
                long window = GLFW.glfwCreateWindow(16, 16, "", 0L, 0L);
                if (window != 0L) {
                    GLFW.glfwDestroyWindow(window);
                    found = v;
                    break;
                }
            }
        } finally {
            GLFW.glfwSetErrorCallback(previous);
            collect.free();
            GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, set.getOrDefault(GLFW.GLFW_VISIBLE, GLFW.GLFW_TRUE));
            int[] use = found != null ? found : new int[] {major, minor};
            GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, use[0]);
            GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, use[1]);
        }
        String asked = major + "." + minor;
        Times.mark((found != null ? "asking for OpenGL " + found[0] + "." + found[1] + " instead of " + asked
                : "OpenGL " + asked + " as the game asks: no newer version works")
                + " (" + tried + " tried in " + (System.nanoTime() - start) / 1_000_000 + " ms"
                + (errors.isEmpty() ? "" : "; " + errors.get(errors.size() - 1)) + ")");
    }
}
