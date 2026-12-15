# For NixOS: the native libraries the Minecraft client loads at run time are not in standard library paths there, so
# a plain `java` launch fails with "There is no OpenGL context management API available" (LWJGL finds no libGL/EGL).
# This shell sets LD_LIBRARY_PATH the way nixpkgs' launcher packages (Prism) do:
#
#   nix-shell --run run/client/prebake/run-client-knot.sh
#   nix-shell --run run/client/prebake/run-client.sh
#
# OpenGL/EGL and Vulkan (LWJGL), X11 and Wayland (SDL3), audio backends (OpenAL Soft), udev (OSHI, controllers),
# flite (narrator), plus /run/opengl-driver/lib for the system's GPU driver.
{ pkgs ? import <nixpkgs> { } }:

let
  # nixpkgs is moving the X11 libraries from xorg.libX11 and friends to top-level names (libx11); take either.
  x11 = name: legacy: pkgs.${name} or pkgs.xorg.${legacy};

  libraries = [
    pkgs.libGL
    pkgs.vulkan-loader
    pkgs.udev
    pkgs.libpulseaudio
    pkgs.alsa-lib
    pkgs.pipewire
    pkgs.libxkbcommon
    pkgs.wayland
    pkgs.libdecor
    pkgs.flite
    (x11 "libx11" "libX11")
    (x11 "libxext" "libXext")
    (x11 "libxcursor" "libXcursor")
    (x11 "libxrandr" "libXrandr")
    (x11 "libxi" "libXi")
    (x11 "libxfixes" "libXfixes")
    (x11 "libxrender" "libXrender")
    (x11 "libxscrnsaver" "libXScrnSaver")
    (x11 "libxxf86vm" "libXxf86vm")
  ];
in
pkgs.mkShell {
  packages = [ pkgs.curl pkgs.jq ];
  LD_LIBRARY_PATH = pkgs.lib.makeLibraryPath libraries + ":/run/opengl-driver/lib";
}
