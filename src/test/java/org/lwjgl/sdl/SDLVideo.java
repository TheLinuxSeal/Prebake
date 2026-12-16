package org.lwjgl.sdl;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** A stand-in for LWJGL's SDL video functions in tests of the hidden start's patches: records the calls it gets. */
public final class SDLVideo {
    /** The calls to SDL and to {@code MemoryUtil}, in order. */
    public static final List<String> CALLS = new CopyOnWriteArrayList<>();
    public static final long WINDOW = 43;

    private SDLVideo() {
    }

    public static long SDL_CreateWindow(CharSequence title, int width, int height, long flags) {
        CALLS.add("create " + width + "x" + height + " " + title + " flags 0x" + Long.toHexString(flags));
        return WINDOW;
    }

    public static long SDL_CreateWindow(ByteBuffer title, int width, int height, long flags) {
        CALLS.add("create " + width + "x" + height + " (bytes) flags 0x" + Long.toHexString(flags));
        return WINDOW;
    }

    public static boolean SDL_ShowWindow(long window) {
        CALLS.add("show " + window);
        return true;
    }

    public static boolean SDL_RaiseWindow(long window) {
        CALLS.add("raise " + window);
        return true;
    }

    public static boolean SDL_FlashWindow(long window, int operation) {
        CALLS.add("flash " + window);
        return true;
    }

    public static boolean SDL_SetWindowFullscreen(long window, boolean fullscreen) {
        CALLS.add("fullscreen " + window + " " + fullscreen);
        return true;
    }

    public static boolean SDL_GL_SetSwapInterval(int interval) {
        CALLS.add("swap interval " + interval);
        return true;
    }
}
