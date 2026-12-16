package org.lwjgl.sdl;

/** A stand-in for LWJGL's {@code SDL_Event} struct in tests of the hidden start's patches. */
public final class SDL_Event {
    public static final long ADDRESS = 77;

    public long address() {
        return ADDRESS;
    }
}
