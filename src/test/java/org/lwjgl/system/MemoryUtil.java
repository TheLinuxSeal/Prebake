package org.lwjgl.system;

import org.lwjgl.sdl.SDLVideo;

/** A stand-in for LWJGL's {@code MemoryUtil} in tests of the hidden start's patches: records writes. */
public final class MemoryUtil {
    private MemoryUtil() {
    }

    public static void memPutInt(long address, int value) {
        SDLVideo.CALLS.add("put " + address + " 0x" + Integer.toHexString(value));
    }
}
