package org.lwjgl.glfw;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** A stand-in for LWJGL's GLFW in tests of the hidden start's patches: records the calls it gets. */
public final class GLFW {
    public static final List<String> CALLS = new CopyOnWriteArrayList<>();
    public static final long WINDOW = 42;

    private GLFW() {
    }

    public static void glfwWindowHint(int hint, int value) {
        CALLS.add("hint " + Integer.toHexString(hint) + " " + value);
    }

    public static long glfwCreateWindow(int width, int height, CharSequence title, long monitor, long share) {
        CALLS.add("create " + width + "x" + height + " " + title + " monitor " + monitor);
        return WINDOW;
    }

    public static long glfwCreateWindow(int width, int height, ByteBuffer title, long monitor, long share) {
        CALLS.add("create " + width + "x" + height + " (bytes) monitor " + monitor);
        return WINDOW;
    }

    public static void glfwShowWindow(long window) {
        CALLS.add("show " + window);
    }

    public static void glfwFocusWindow(long window) {
        CALLS.add("focus " + window);
    }

    public static void glfwRequestWindowAttention(long window) {
        CALLS.add("attention " + window);
    }

    public static void glfwSetWindowMonitor(long window, long monitor, int x, int y, int width, int height, int refreshRate) {
        CALLS.add("monitor " + window + " " + monitor + " " + width + "x" + height);
    }

    public static void glfwSwapInterval(int interval) {
        CALLS.add("swap interval " + interval);
    }

    public static void glfwPollEvents() {
        CALLS.add("poll");
    }

    public static void glfwSetWindowShouldClose(long window, boolean value) {
        CALLS.add("should close " + window + " " + value);
    }
}
