# The repo's shell.nix (the libraries the Minecraft client loads at run time), plus:
#   - Azul Zulu's CRaC build of JDK 25 (zulu-crac.nix), as ZULU_CRAC_HOME;
#   - libstdc++ on LD_LIBRARY_PATH: LWJGL's OpenAL library needs it, and Azul's JVM does not load it the way
#     nixpkgs' OpenJDK does.
# run-test.sh starts itself in this shell. The checkpoint and the restores must run with the same LD_LIBRARY_PATH:
# a restored process keeps the dynamic linker's search path from the checkpoint run.
{ pkgs ? import <nixpkgs> { } }:

let
  base = import ../../shell.nix { inherit pkgs; };
  zulu = import ./zulu-crac.nix { inherit pkgs; };
in
pkgs.mkShell {
  packages = [ pkgs.curl pkgs.jq ];
  LD_LIBRARY_PATH = base.LD_LIBRARY_PATH + ":" + pkgs.lib.makeLibraryPath [ pkgs.stdenv.cc.cc.lib ];
  ZULU_CRAC_HOME = "${zulu}";
  PREBAKE_CRAC_SHELL = "1";
}
