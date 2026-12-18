# Azul Zulu 25.0.5 with CRaC (Coordinated Restore at Checkpoint), Azul's Linux build patched for NixOS the way
# nixpkgs patches its own Zulu packages. Used only by this experiment (run-test.sh); downloaded from Azul's CDN.
{ pkgs }:

let
  # nixpkgs is moving the X11 libraries from xorg.libX11 and friends to top-level names (libx11); take either.
  x11 = name: legacy: pkgs.${name} or pkgs.xorg.${legacy};
in
pkgs.stdenv.mkDerivation {
  pname = "zulu-crac";
  version = "25.0.5.1.1";

  src = pkgs.fetchurl {
    url = "https://cdn.azul.com/zulu/bin/zulu25.38.203-ca-crac-jdk25.0.5.1.1-linux_x64.tar.gz";
    hash = "sha256-C6N5hXfB3lpUhTF0v7SIRsCy8WecBqkcbtFECF5pu0Q=";
  };

  nativeBuildInputs = [ pkgs.autoPatchelfHook ];
  # What the JDK's executables and libraries link (FreeType is bundled); AWT's libraries are never loaded here.
  buildInputs = [
    pkgs.alsa-lib
    pkgs.fontconfig
    pkgs.zlib
    pkgs.stdenv.cc.cc.lib
    (x11 "libx11" "libX11")
    (x11 "libxext" "libXext")
    (x11 "libxi" "libXi")
    (x11 "libxrender" "libXrender")
    (x11 "libxtst" "libXtst")
  ];

  dontConfigure = true;
  dontBuild = true;
  # Keep the binaries as Azul built them: CRaC's restore checks that mapped files are the ones it saved.
  dontStrip = true;

  installPhase = ''
    runHook preInstall
    mkdir -p $out
    cp -r . $out/
    runHook postInstall
  '';
}
