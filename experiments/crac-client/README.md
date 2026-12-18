# CRaC client prototype (experiment)

Not part of Prebake. A Fabric mod and a test script that start the Minecraft 26.4 client from a CRaC checkpoint
([Coordinated Restore at Checkpoint](https://openjdk.org/projects/crac/), Azul Zulu's CRaC build of JDK 25):

- **Constructor reordered.** The mod moves `Minecraft`'s GPU setup (backend, device, window, input) after the
  resource listeners are registered. The few things in between that need the device (the missing texture,
  `ShaderManager`'s matrix buffer, the fallback font set) are made right after it.
- **Checkpoint.** With `-Dprebake.crac=checkpoint-late`, the first resource reload starts before the GPU, its
  main-thread steps held back, and the process is saved once every listener has prepared. Shaders get as far as
  loading their sources; their compilation needs the GPU.
- **Restore.** A restored process opens the GPU and the window, runs the held steps, and loads the rest.

On a headless machine with software OpenGL, the 26.4 test client (eight mods) reached the title screen in 3.1 s
from launch, against 8.6 s baked with the JDK AOT cache.

## Test on NixOS

```bash
./gradlew jar
experiments/crac-client/run-test.sh run/client <world> 3 [game args...]
```

The client and world are the ones `scripts/bench-client.sh` uses: the 26.4 test client from `setup-test-client.sh`,
with the bench mod, baked. The script starts itself in `shell.nix` (the repo's, plus Azul's JDK from `zulu-crac.nix`
and libstdc++).

**Steps:**
1. Build the mod against the client and bake with it.
2. Record an AOT cache with each JDK.
3. Take the checkpoint, with no display.
4. Alternate `baked+aot` runs with your JDK (`JAVA`, default `java` on `PATH`) and restored `crac` runs.

**Cleanup:** the mod, the checkpoint and the CRaC JDK's AOT cache are removed, and the client is baked again
without the mod (`PREBAKE_CRAC_KEEP=1` keeps them).

**Results:** `<client-dir>/prebake-bench/crac-<time>/summary.txt`, with the timelines of the checkpoint run and the
first restore. The checkpoint itself is the game's memory: don't share it.

## What only works in this prototype

Everything decided before the checkpoint is frozen into it: the launch arguments (account, window size), the
options, resource packs and mod settings, and environment variables read by mods while they start. The bench mod
reads its settings then, so restored runs report as `crac` into the checkpoint run's results folder. A real
feature would have to start from a fresh checkpoint when any of these change.

**Workarounds:**
- **Network connections:** Mojang's services and mod update checks are closed at the checkpoint (`crac-policies.yaml`).
- **File channels:** Fabric's zip file systems on mod jars and Minecraft's `downloads/log.json` are closed before
  the checkpoint and replaced afterwards, and the swap needs `--add-opens`. This isn't necessary: the JDK keeps open
  files that the policy file marks `ignore`, as the NeoForge prototype (`../crac-neoforge`) does.
- **Audio:** the audio device list (which connects to PulseAudio) waits until after the restore.
- **Texture size:** atlases are set up before the GPU exists, so they assume the largest texture size from the
  last run.
- **Sodium:** it sets `__GL_THREADED_OPTIMIZATIONS=0` for NVIDIA while mods start. A restored process has the
  environment of its own launch, so the script sets it for each restore.

The dynamic linker's search path also comes from the checkpoint run. The checkpoint and the restores must
therefore run in the same shell, with the same `LD_LIBRARY_PATH`.
