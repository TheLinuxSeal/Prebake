package org.lwjgl.sdl;

/** A stand-in for LWJGL's SDL event functions in tests of the hidden start's patches. */
public final class SDLEvents {
    /** How many of the next polls find an event. */
    public static int pending;

    private SDLEvents() {
    }

    public static boolean SDL_PollEvent(SDL_Event event) {
        SDLVideo.CALLS.add("poll");
        if (pending == 0) return false;

        pending--;
        return true;
    }
}
