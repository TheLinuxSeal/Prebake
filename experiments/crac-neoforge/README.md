# CRaC NeoForge client prototype (experiment)

Not part of Prebake. A NeoForge mod and a test script that start a NeoForge 1.21.1 client from a CRaC checkpoint
([Coordinated Restore at Checkpoint](https://openjdk.org/projects/crac/), Azul Zulu's CRaC build of JDK 25), taken
once the mods are loaded and before the game window exists.

- **Constructor move, found at bake time.** In 1.21.1, NeoForge loads the mods in `Minecraft`'s constructor, after
  the window. The mod's mixin plugin (`MovePlugin`, `ConstructorMove`) rewrites the constructor while Prebake bakes. It
  moves the call to `ClientModLoader.begin` in front of the first statement whose calls lead to LWJGL's `glfwInit` (or
  SDL's `SDL_Init`), and inserts the checkpoint call there. It knows no Minecraft names. It leaves the constructor
  alone when the moved code reads anything the window code writes, or when jumps or try blocks cross the move.
- **Newer NeoForge needs no move.** NeoForge 21.11 and 26.4 load the mods in `Main`, before `Minecraft` exists; the
  plugin only inserts the checkpoint call in front of the window.
- **Checkpoint.** With `-Dprebake.crac=checkpoint` and FML's early window off (`earlyWindowControl` in
  `config/fml.toml`), the process is saved there, with no display. log4j's files are closed around it.
- **Restore.** A restored process creates the window, then runs the first resource reload, with NeoForge's setup
  events, as usual.
- **OpenGL version.** FML's early window normally tries OpenGL 4.6 down to 3.2 and hands its window to Minecraft. With
  it off, Minecraft's own window asks for 3.2 core (3.3 in the test pack, where Veil raises it), and NVIDIA's driver
  gives exactly that; Mesa gives its newest version either way. So the plugin also routes the window class's GLFW hints through the prototype (`WindowHints`,
  `GlVersion`): after a restore, once the hints are set, the versions FML tries are tried on a hidden window, and the
  newest that works is asked for. This hook names Minecraft's `Window` class for the mixin, and changes only the method
  that sets the version hint. Minecraft 26.4 asks SDL instead, which the hook doesn't cover yet.

On a headless machine with software OpenGL, before the OpenGL version hook, a 94-mod Create Aeronautics client reached the title screen in 14.8 to
15.2 s from launch, against 26.1 to 26.3 s baked with Prebake's class data archive. Joining a world took 34.7 to 36.0 s
against 46.1 s. Errors and warnings in the logs were the same as at a normal start.

On a GTX 1080 (NixOS), also before that hook: 17.4 to 18.1 s restored against 35.6 to 37.4 s baked, but the restored
game had OpenGL 3.3 instead of 4.6.

`check/` runs the bake-time changes outside the game. Unchanged, the constructor move handled NeoForge 20.4.253,
21.1.268, 21.11.48 and 26.4.1.0-beta, and the window hint rewrite 20.4 to 21.11; the results passed ASM's verifier.
Only 21.1 was run.

## Test on NixOS

```bash
./gradlew jar
nix-shell --run 'scripts/setup-neoforge.sh client run/client-neoforge scripts/packs/aeronautics-neoforge.txt 21.1.268'
experiments/crac-neoforge/run-test.sh run/client-neoforge 3 [game args...]
```

The client must be in the Minecraft launcher's layout, as `setup-neoforge.sh` makes it, not a Prism instance: the
script reads its launch from `versions/`. It starts itself in `../crac-client/shell.nix` (the repo's, plus Azul's JDK
and libstdc++).

**Steps:**
1. Build the mod against the client and bake with it.
2. Record Prebake's class data archive in a first launch.
3. Take the checkpoint, with FML's early window off and no display.
4. Alternate `baked+archive` runs with your JDK (`JAVA`, default `java` on `PATH`) and restored `crac` runs. Each
   run is stopped as soon as the title screen opens, at the end of the loading bar. To see the title screen,
   `PREBAKE_CRAC_LINGER=5` keeps each run open 5 s longer; the times stay the same.

**Cleanup:** the mod and the checkpoint are removed, `config/fml.toml` is put back, and the client is baked again
without the mod (`PREBAKE_CRAC_KEEP=1` keeps the mod and the checkpoint).

**Results:** `<client-dir>/prebake-bench/crac-neoforge-<time>/summary.txt`: times to the title screen, the OpenGL
version and renderer each mode got, and the timelines of the checkpoint run and the first restore. The checkpoint
itself is the game's memory: don't share it.

## What only works in this prototype

Everything decided before the checkpoint is frozen into it: the launch arguments (account, window size), the
options, and the mods' settings. A real feature would have to take a fresh checkpoint when any of these change.

**The checkpoint depends on files on disk.** The mod jars, NeoForge's jars and Prebake's bake stay open across the
checkpoint (`crac-policies.yaml` tells the JDK to keep them), and a restored game keeps reading them. A new bake or a
changed mod makes the checkpoint unusable.

**Workarounds:**
- **Network connections:** Mojang's services and mods that fetch files at startup are closed at the checkpoint.
- **Log files:** stopping log4j leaves its files open. They are closed before the checkpoint and rolled over after
  the restore, as at a normal start; a few lines written at that moment are lost.
- **owo-lib** leaves two handles on `moddata/` open; the JDK is told to let them go
  (`-XX:CRaCAllowedOpenFilePrefixes`).
- **Temporary libraries:** C2ME extracts a native library to the temporary folder. The checkpoint saves a copy,
  and the script puts it back before each restore.
- **Steam 'n' Rails** kills the game 8 s into its shutdown on machines with NVIDIA's driver. That would stop the class
  data archive from being saved, so the baked runs set `railways.shutdownWatchdogSeconds=120`, as Prebake does.

**Not solved:**
- **Config files:** FML's config watcher loses its handle at the checkpoint. After a restore, editing a mod's config
  file doesn't reload it.
- **Resource reload:** the first resource reload still runs after the restore. That is most of what is left: 13 of
  15 s on the test machine. Moving it before the checkpoint would take version-specific code.
- **One crash:** in 1 of about 10 baked runs, Create crashed during registration (`andesite_alloy` unbound when
  `AllAdvancements` loaded). It didn't happen again, and its cause is unknown.
- **Linux only:** CRaC restores only on Linux.

As in the Fabric prototype, the dynamic linker's search path comes from the checkpoint run. The checkpoint and the
restores must therefore run in the same shell, with the same `LD_LIBRARY_PATH`.
