# Prebake

Faster startup for modded Minecraft. Prebake applies every class transformation Fabric would apply at runtime
ahead of time, once per mod set: entrypoint patches, class tweakers / access wideners, `@Environment` stripping and
Mixin. The game then runs from a plain class path, with **no Knot class loader and no runtime Mixin**, and the JVM
can keep the classes it loaded in a class data archive between launches. A Create pack server here reaches "Done"
in 11.6 s instead of 17 s ([measurements](#measurements)).

The simplest way to use it is the [Java agent](#automatic-mode-java-agent): one JVM argument on a Fabric instance or
server. A client then gets ready in a small window the first time and after mods change; a server bakes in the
background (or, with `-Dprebake.auto=true`, before it starts). Both start the baked game from then on. `prebake bake` does the same
by hand and writes run scripts. `prebake native` (experimental) compiles a baked server into a GraalVM native
executable. The agent also works on [NeoForge](#neoforge-experimental) servers and clients (1.21.1, experimental).

Status: early. Dedicated servers are tested with Fabric Loader 0.20.1 on:

- Minecraft 26.4 (unobfuscated) with Fabric API, Lithium, FerriteCore, Krypton and ServerCore;
- Minecraft 1.21.1 (obfuscated; Fabric remaps it to intermediary) with Fabric API and
  [Sable](https://modrinth.com/mod/sable), a mixin-heavy physics mod with a native (Rust) physics engine.

## Automatic mode (Java agent)

Download `prebake.jar` from the [latest release](https://github.com/TheLinuxSeal/Prebake/releases/latest), or build
it (`./gradlew jar` makes `build/libs/prebake.jar`; each push to main also builds it, as the `prebake.jar` artifact of
its [Build run](https://github.com/TheLinuxSeal/Prebake/actions/workflows/build.yml)). Keep it somewhere it can stay
and add one JVM argument to a Fabric instance or server:

```
-javaagent:/path/to/prebake.jar
```

In Prism Launcher: Edit instance → Settings → Java → JVM arguments. In the Minecraft Launcher: Installations →
Edit → More options → JVM arguments. For a server: `java -javaagent:prebake.jar -jar fabric-server-launch.jar nogui`.

**A client** gets the game ready before it starts, the first time and whenever mods change. A small window shows
each step and its log. The steps begin when you press **Start** at the top of the window (with
`-Dprebake.autoStartBaking=true`, at once):

1. **Bake mods and Mixins**, in a JVM set up like the launch (9 s for the 26.4 client here, 16 s for the Connector
   pack below; log in `.prebake/bake.log` in the game directory).
2. **Start the game hidden once**: the baked game starts with its window hidden and its sound off, and closes by
   itself once it has loaded: when its loading screen is gone or the title screen shows, and no new class has loaded
   for 3 s. The JVM saves a class data archive (`-XX:+AutoCreateSharedArchive`, Java 19+) when it exits (24 s in all
   for the 26.4 client here, about a minute for the Connector pack). Log in `.prebake/client-training.log`.
3. **Start the game**, baked, with the archive. Every later launch starts this way at once, without the window.

"Show the hidden game", next to Start, shows step 2's window, which still closes once the game has loaded. "Play
now", or closing the window, starts the game at once: before Start, as usual, with nothing baked (the window opens
again at the next launch); during the bake, as usual, while the bake goes on in the background for the next launch;
during step 2, baked but without the archive, which the game then saves when it exits. The window needs a display and
a Java with AWT (some Linux distributions package Java without it); without either there is nothing to press, so the
steps start at once, and their logs go to the launcher's log.

If the hidden game fails (an error, a crash), its archive is not kept, and the game starts as usual, where any error
shows. A hidden game that has not opened its window and has loaded no class for 2 minutes is likely waiting on an
error message: it is stopped, with the message. The JVM only saves an archive on top of the JDK's own base archive,
and some JDKs have none for some options (GraalVM Community 25 has none for ZGC or `-XX:+UseCompactObjectHeaders`):
then there is no hidden start and no archive, and the log says why.

The bake and the hidden start end without the game's usual shutdown, which a crash reporting mod takes for a crash.
Prebake turns off [Crash Assistant](https://modrinth.com/mod/crash-assistant) in both (and in `prebake bake`) by the
switch it has for this, the environment variable `DisableEntirelyCrashAssistantModOnSystem`; the game itself keeps it.
Crash Assistant versions before 1.10.0 (September 2025) have no such switch, and show their crash window after the bake.

**A server**, or a client with `-Dprebake.auto=false`: the first launch starts as usual, and Prebake bakes in the
background when the game exits (13 s for the Create server). The next launch starts the baked game, and the JVM saves
the archive when it exits, which adds about 10 s to that shutdown; every launch after that uses it. With
`-Dprebake.auto=true`, a server bakes before it starts instead, with the bake's log in its console, then starts
baked; the archive is saved at its exit as before.

Before each launch the agent compares a fingerprint of the launch with the one stored with the bake: prebake.jar,
the Java runtime, the class path, the mods folder and Fabric's options, with each file's size and modification
time. On any difference Prebake bakes again, before the game starts on a client, after it exits on a server; the
log says why (`Since the last bake, mod sodium-fabric-0.9.4.jar changed`). A bake that fails is not retried until
something changes.

How it takes over: the agent patches Knot's main class (every Fabric launch goes through `KnotClient` or
`KnotServer`, whatever the launcher's own main class) so that it is called first with the real game arguments. It
then starts the baked game with the launch's Java, JVM arguments and game arguments. On Linux and macOS with Java
22+ it replaces the process (`execve`), so the launcher keeps watching the same process. Elsewhere (Windows,
Java 21) the baked game runs as a child process: the first JVM waits for it and exits with its status, Ctrl+C
reaches the game as usual, and the game stops if a launcher kills the first JVM. The game arguments reach the baked
game in an environment variable, which only the same user can read, rather than on its command line: they can
hold the player's access token, which Prism Launcher deliberately keeps off the command line too.

Options, as JVM arguments next to `-javaagent`: `-Dprebake.enabled=false` (do nothing), `-Dprebake.auto=true|false`
(bake before the game starts; default: on for a client with a display, off for a server), `-Dprebake.cache=off` (no
class data archive), `-Dprebake.relaunch=child` (always a child process), `-Dprebake.dir=DIR` (instead of
`<game dir>/.prebake`), `-Dprebake.debug=true` (stack traces with warnings), `-Dprebake.autoStartBaking=true` (the
window's steps start without waiting for Start), `-Dprebake.native=true` (compile the game to machine code: not
available at launch yet, so the agent says so and starts the game on the JVM; `prebake native`, below, builds a
Fabric server or client by hand).

To bake again although nothing in the fingerprint changed, launch once with `--force-rebake` after the agent jar:
`-javaagent:/path/to/prebake.jar=--force-rebake`. That launch starts with Fabric as usual (the old bake is not used
again) and bakes after the game exits. Remove it before the next launch, or every launch bakes again. It has no
effect while a bake is still running.

### Mixins applied at launch (for mod developers)

A mod developer who changes their mixins often would wait for a bake after every build. List those mixins in the box
under Start in Prebake's window, or with `-Dprebake.ignoreMixins=examplemod.mixins.json` (Mixin configs, or mixin
classes such as `com.example.mixin.FooMixin`, separated by commas; the property takes the box's place). The window
shows when the game needs a bake: to change the list otherwise, launch once with `--force-rebake`. By hand:
`prebake bake --ignore-mixins LIST`. Fabric only.

- The bake leaves those mixins out, and Mixin applies them as the game loads, as on plain Fabric, on top of the
  baked classes.
- The jars that hold them are not baked at all: their classes load from the jar, with Fabric's transformations and
  every mixin that targets them, so a new build of such a jar starts without a bake. Only a change to what the bake
  took from the jar bakes again: `fabric.mod.json`, Mixin configs that are not listed, the mixins and config plugins
  the bake applied, the access widener, nested jars.
- The baked game then starts with `-javaagent:prebake.jar=live-mixins` (the bake's arguments file has it), which hands
  each class to Mixin as it loads. `run-client.sh` and `run-server.sh` use no JDK AOT cache for such a bake.
- A mixin applied at launch comes after the baked ones in a class, whatever its priority. `prebake native` refuses
  such a bake.

- **Servers on Java 22+** print the JDK's warning about the native call that replaces the process; add
  `--enable-native-access=ALL-UNNAMED` to silence it (Minecraft's client arguments already include it).
- **The switch costs one extra JVM start.** That is about 0.1 s normally, but each JVM start took 1.1 s here with
  the Minecraft Launcher's default JVM options for 26.4 (`-XX:+UseZGC -XX:+AlwaysPreTouch`, and an initial heap of
  1/64 of RAM: 2 GB on this 128 GB machine), because ZGC commits and touches the initial heap at startup.
- **Something that kills the game while it exits can keep the archive from being saved.** Create: Steam 'n' Rails
  kills the client 8 s after it starts to exit when an NVIDIA driver is loaded on Linux, and saving the archive
  took 11 s for the NeoForge client below. For the launch that saves the archive, the agent sets Rails'
  `railways.shutdownWatchdogSeconds` to 120 unless the JVM arguments already set it. After three launches in a row
  that ended before the archive was saved (another mod's watchdog, a launcher that kills the game), the agent stops
  trying until the next bake. It does not try with a directory of classes on the class or module path either: the
  JVM saves no archive then.
- **Mod configuration files are not part of the fingerprint.** After changing a setting that turns a mod's mixins
  on or off (Sodium's or Lithium's mixin options, for example), launch once with `--force-rebake`. A launcher that
  adds the agent itself without its options (Prism Launcher's agent list) can delete `.prebake/fingerprint.txt`
  instead: the next launch starts as usual and bakes again.
- **Mixin config plugins are not asked `shouldApplyMixin` in a baked launch.** Mixin asks while it prepares its
  configs, and the answers are baked in, but a plugin may also keep state there: Debugify registers its fixes, so in a
  baked launch its fixes all apply while its log and settings screen list none.
- **Tested on Linux only**, with the servers and the 26.4 client below, launched the way the Minecraft Launcher
  launches them. Prism Launcher, the Minecraft Launcher itself, Windows and macOS are untried.

## NeoForge (experimental)

The same agent works on NeoForge 21.1 (Minecraft 1.21.1), servers and clients. On a client, add it to the JVM
arguments as on Fabric. On a server, add it to `user_jvm_args.txt`, which NeoForge's `run.sh` and `run.bat` pass to
Java:

```
-javaagent:prebake.jar
```

Launches go as on Fabric: a client gets ready in Prebake's window first, and a server starts NeoForge as usual and
bakes in the background after it exits (25 s for the pack below; log in `.prebake/bake.log`, and the game's own
`logs/latest.log` is left alone; a client's bake opens no game window). The class data archive needs Java 25 on
NeoForge (see below), so on Java 21 a client skips the hidden start. Later ones start the baked game. The fingerprint covers what NeoForge loads: its libraries
and module path, the Minecraft and NeoForge jars in `libraries/`, the mods folder, its `--fml.*` arguments and
`config/fml.toml`. `--force-rebake` and the options above work the same.

**Bake report.** Every bake also checks if the mods fit together, and writes `client-bake-report.txt` or
`server-bake-report.txt` into the bake directory (`.prebake`), sorted by mod:
- **Errors:** a mixin that fails and takes its class with it. The game stops when it needs that class.
- **Warnings:** classes, methods and fields that a mod uses, but that the installed version of the game or of another
  mod doesn't have, and mixins for classes that don't exist. Some of that code never runs, so not each one matters.
- **What the loader found**, such as versions that don't fit, and mods that are installed twice.
- **Client code** (servers only): classes that can't load because a server doesn't have the client's classes, such as
  Create's renderers. That is normal. What a server can never load isn't listed at all.

For example, from a pack that starts without any error:

```
Applied Create 1.1.8 (NeoForge, appliedcreate-1.21.1-1.1.8.jar)
- uses com.simibubi.create.foundation.utility.BlockHelper.prepareBlockEntityData(BlockState, BlockEntity), which Create 6.0.10 does not have (in MEBlueprintCannonBlockEntity)
```

The report can't see everything: code that a mod only reaches by name, or that runs in the wrong order.

**List of mods.** A bake also writes `client-mods.json` or `server-mods.json`: every mod with its loader, its file and
the classes that start it. NeoForge normally reads all jars that are inside mods at every launch, to choose a version of
each. A baked launch takes that choice from the list, and opens copies that the bake unpacked. For a pack with 103 jars,
Minecraft then starts after 4.3 s instead of 6.1 s (median of five), and the copies take 134 MB. The list is only used if
the mods folder hasn't changed. `-Dprebake.modList=false` turns it off.

**Modules.** NeoForge makes a Java module of every jar. To connect them, Java 21 goes through all combinations of three
modules, although mods can see each other anyway. With 270 of them, that takes about a second at every launch. A baked
launch spares Java what it would only repeat, with the same result: the same pack starts Minecraft 0.4 s earlier, or
0.9 s with four cores. `-Dprebake.moduleGraph=false` turns this off. Java 25 leaves out the repeats by itself.

How it differs from Fabric: the baked game is NeoForge's own launch. The bake runs every game, NeoForge and mod
class through ModLauncher's real transformers (Mixin, access transformers, coremods, removal of other-side code)
just before NeoForge would start Minecraft. In a baked launch the agent patches ModLauncher's class loader to take
each class from the bake instead, and repeats the setup calls of Mixin config plugins. Module layers
and the rest of FML run as usual, so the bake saves the transformation work and the search for jars inside mods, but not
the rest of the loader's startup.
Classes NeoForge refuses to load (mixin classes, other-side classes, classes whose mixins cannot apply) are refused
the same way. The agent takes over in BootstrapLauncher's main method, which every NeoForge launch goes through
whatever the launcher's own main class. Prism Launcher starts NeoForge through ForgeWrapper, which applies NeoForge's
JVM arguments (module path, `--add-opens`, system properties) inside the running JVM rather than on the command line.
The agent loads no ASM before ForgeWrapper has made it a module. The bake and the relaunch take those arguments from
NeoForge's installer, as ForgeWrapper does. Tried with Prism's ForgeWrapper build and a stand-in for Prism's own main
class, on Java 21 and 25, not with Prism itself.

The class data archive needs **Java 25**. On Java 21 the JVM crashes on archived classes from custom class loaders
when it resolves their enclosing or nest class ([JDK-8369021](https://bugs.openjdk.org/browse/JDK-8369021),
[adoptium-support#1520](https://github.com/adoptium/adoptium-support/issues/1520)), and NeoForge loads every game
class with ModLauncher's. It did here, in DataFixerUpper while the spawn chunks loaded. On Java 21 the agent runs
the baked game in the launching JVM, without the archive, which also needs no second JVM. On Java 25 it starts the
baked game again with the archive, as on Fabric (replacing the process on Linux and macOS, with the game arguments
in the environment).

A Create Aeronautics pack ([`scripts/packs/aeronautics-neoforge.txt`](scripts/packs/aeronautics-neoforge.txt), set
up by `scripts/setup-neoforge.sh server|client`), NeoForge 21.1.268. Its Cobblemon refuses to run on any Java but
21, so it is in the Java 21 server column only, and left out of the list now.

**Server**, `-Xmx8G`, process start → "Done":

| Launch | Java 21 (OpenJDK 21.0.13), 94 mods | Java 25 (OpenJDK 25.0.5), 93 mods |
|---|---|---|
| NeoForge as usual | 40.2–41.9 s (10 runs) | 31.9–32.1 s (3 runs) |
| Baked | 31.2–32.6 s (5 runs) | 24.8 s (1 run: saves the archive at exit) |
| Baked + archive | (not used: JDK bug above) | 21.6 s (2 runs) |

The Java 21 bake covers 75,015 classes (7,168 changed, 4,501 refused). Errors and warnings in the server log match a
normal start apart from Mixin's own, and generating and saving 338 new chunks gave the same log as stock.

**Client**, Java 25 (OpenJDK 25.0.5), 94 mods, `-Xmx6G`, process start → title screen (ModernFix's "Game took …
seconds to start"). This machine has no working GPU: the client ran on a headless X server with Mesa's software
renderer, so rendering makes every start slower than on a real machine, and only the differences mean much.

| Launch | Client |
|---|---|
| NeoForge as usual | 41.7–42.7 s (6 runs) |
| Baked | 31.7–32.8 s (10 runs) |
| Baked + archive | 28.3–28.5 s (6 runs) |

The client bake covers 60,986 classes (9,023 changed, 39 generated, 3,347 refused); its archive is 293 MB, and
saving it made that one exit 11 s longer. Errors and warnings in the client log match a normal start.

**With Sinytra Connector and Fabric mods**: the same client with 8 Fabric-only mods that Connector loads (Mod Menu,
Placeholder API, Trinkets, Bobby, Debugify, Better Nether, BCLib, WorldWeaver), started as Prism Launcher starts it
(through ForgeWrapper), Java 25: 45.5 s as usual, 29.9–30.1 s baked with the archive (2 runs). The bake covers 64,263
classes. Connector runs the Fabric mods' `preLaunch` entrypoints before Minecraft's main class, and they may use Mixin
(Debugify's starts MixinExtras), so a baked launch sets up what Mixin would at the first game class rather than at
Minecraft's main class. Errors in the log match a normal start; Debugify's list of fixes does not (see below).

**Another pack, on a desktop with a GPU**: a second Create Aeronautics client of about 110 NeoForge mods (among
them Create Big Cannons, Sable, KubeJS, Sodium, Iris, Lithium, voxy, ModernFix and Crash Assistant), started side by
side with and without Prebake, the one without it first. Baked with the archive it reached the title screen in about
25–30 s, as usual in about 45–50 s. One run, timed by hand.

## Quick start (by hand)

Needs JDK 25 for Minecraft 26.x (JDK 21 for 1.20.5–1.21.x), `curl` and `jq`.

```sh
./gradlew jar
scripts/setup-test-server.sh run/server          # Fabric server + test mods (does not accept the EULA)
java -jar build/libs/prebake.jar bake --server-dir run/server
run/server/prebake/run-server.sh                 # the baked server

scripts/bench-server.sh run/server 5 3000        # Knot vs baked vs baked + AOT cache (needs eula=true)
```

The run scripts use the JDK's AOT cache (JDK 25+) on their own. The first launch after a bake records it: the JDK
writes it when the game exits, which adds a few seconds to that shutdown (about 13 s for the Create server's
145 MB cache), and the script then stores it with a stamp of the JDK and `JAVA_OPTS` it was recorded with. Later
launches use it as long as both are unchanged; otherwise the next launch records a new one, and a new bake deletes
it. Ctrl+C during a recording launch still stops the game cleanly and keeps the cache. `PREBAKE_AOT=off`,
`record` or `use` forces a mode.

The server stops at the EULA check until you set `eula=true` in `run/server/eula.txt` yourself. By then Fabric
has loaded every mod, run their initializers and bootstrapped the game, so it already makes a useful smoke test.

`bench-server.sh` builds a fixed benchmark world once (256 force-loaded chunks with 128 villagers and 128 cows),
then for each mode measures the time to the server's "Done" line and `/tick sprint` throughput after a warm-up
sprint, starting every run from a fresh copy of that world. Mod-specific workloads are files of console commands;
for Sable on 1.21.1:

```sh
PREBAKE_TEST_MODS="fabric-api sable" scripts/setup-test-server.sh run/server-1.21.1 1.21.1
java -jar build/libs/prebake.jar bake --server-dir run/server-1.21.1
BENCH_TEMPLATE_COMMANDS=scripts/bench-workloads/sable-template.commands \
BENCH_RUN_COMMANDS=scripts/bench-workloads/sable-run.commands \
  scripts/bench-server.sh run/server-1.21.1 5 600
```

For the Create Fly pack on 26.3 (18 mods from `scripts/packs/create-fly.txt`), the workload is 64 rotating bearing
contraptions, 64 fans with items hovering over them and about 1,900 kinetic block entities
(`scripts/bench-workloads/make-create-template.sh` describes and generates it):

```sh
PREBAKE_TEST_MODS="$(grep -v '^#' scripts/packs/create-fly.txt)" scripts/setup-test-server.sh run/server-create 26.3
java -jar build/libs/prebake.jar bake --server-dir run/server-create
BENCH_TEMPLATE_COMMANDS=scripts/bench-workloads/create-template.commands \
BENCH_RUN_COMMANDS=scripts/bench-workloads/create-run.commands \
  scripts/bench-server.sh run/server-create 5 3000
```

### Client (experimental)

`bake --client-dir` bakes a Fabric client in the Minecraft launcher's directory layout (`versions/`, `libraries/`,
`assets/`), such as `.minecraft` after the Fabric installer's client install. It resolves the version file the way
the launcher does on your OS (inherited versions, library rules, JVM and game arguments) and writes
`run-client.sh` for the baked client plus `run-client-knot.sh`, the same client on Knot, for comparison.

```sh
./gradlew jar
scripts/setup-test-client.sh run/client 26.4 0.20.1   # vanilla client, libraries, assets (~600 MB), Fabric, 8 mods
java -jar build/libs/prebake.jar bake --client-dir run/client
run/client/prebake/run-client-knot.sh                 # normal Fabric, for comparison
run/client/prebake/run-client.sh                      # the baked client
run/client/prebake/run-client.sh --quickPlaySingleplayer "New World"   # extra game arguments are appended
```

Test mods: Fabric API, Sodium, Lithium, FerriteCore, Iris, ImmediatelyFast, EntityCulling and Mod Menu
(`PREBAKE_TEST_MODS` overrides them). Both scripts launch **offline**, as a player named `Player` (`bake
--username` changes it) with a dummy access token, as mod development environments do: singleplayer works, online
servers do not. Without `JAVA_OPTS` they use the launcher's default JVM options for the version (ZGC, 25% of RAM
up to 4 GB on 26.4). `scripts/with-headless-display.sh <command>` runs either one on a private Xvnc display with
software OpenGL, for machines without a screen.

On NixOS, start either script through `nix-shell --run run/client/prebake/run-client.sh` (`shell.nix` puts OpenGL,
Vulkan, X11/Wayland, audio and udev libraries on `LD_LIBRARY_PATH`; without it LWJGL finds no OpenGL and the game
crashes with "There is no OpenGL context management API available").

Status: a baked 26.4 client with the eight test mods plays normally on an NVIDIA GTX 1080 (Vulkan backend), at the
same FPS as on Knot. Here it reaches the world on software OpenGL with `SDL_VIDEO_FORCE_EGL=1` (Xvnc has no
matching GLX visual for the game, and Minecraft skips CPU Vulkan devices).

#### Client benchmark

`bench-mod/` is a small client mod for measuring. It does nothing unless `PREBAKE_BENCH_WORLD` is set. Then it:

1. Records when Fabric starts running mods, the first frame, and the first title screen (resources loaded), all from
   process start.
2. Copies that world (a folder name in `saves/`) to `saves/prebake-bench-copy` and opens the copy. Every run starts
   from the same saved state, with the player where the world was saved, so put the player where you want to measure
   and save & quit. It times the join until the loading screen closes.
3. Records every frame time for `PREBAKE_BENCH_SETTLE` seconds (default 20; chunks are still being built) and then
   `PREBAKE_BENCH_MEASURE` seconds (default 40), standing still.
4. Appends one JSON line per run to `prebake-bench/results.jsonl` (startup marks, join time, average FPS,
   frame-time percentiles and GC counts for both windows, settings) and writes the frame times to
   `prebake-bench/frames/*.csv`, then quits.

For the run it turns off the frame limit, VSync, pause on lost focus and the 30 FPS cap the game applies after a
minute without input, and puts the options back before quitting (`PREBAKE_BENCH_UNCAP=0` keeps the frame limit and
VSync). It uses one mixin, a call at the start of each frame, so it is baked like any other mod.

`scripts/bench-client.sh` runs it on Knot, baked, and baked with a JDK AOT cache (recorded in one training run
first), rotating the order each round, and prints medians:

```sh
./gradlew benchMod -PclientDir=run/client             # builds prebake-bench.jar into run/client/mods
java -jar build/libs/prebake.jar bake --client-dir run/client   # bake again: the mod set changed
scripts/bench-client.sh run/client "New World" 5      # 5 runs per mode; extra args go to the game,
                                                      # e.g. --width 1920 --height 1080 (default 854x480)
scripts/bench-client.sh --summary run/client/prebake-bench/<time>   # the table again
```

The same with the Create Fly pack: `PREBAKE_TEST_MODS="$(grep -v '^#' scripts/packs/create-fly.txt)"
scripts/setup-test-client.sh run/client-create 26.3`, then the steps above with `run/client-create`.

`PREBAKE_BENCH_MODES` picks the modes, e.g. `PREBAKE_BENCH_MODES="baked+aot native"` to compare with a
[native client](#clients-more-experimental) (`NATIVE_OPTS` instead of `JAVA_OPTS` for that one).

The mod compiles against the game jar in the client install (26.x is not obfuscated, so it needs no Loom or
remapping), with a Java 25 compiler that Gradle finds as a toolchain. Leave the computer alone while it runs:
every run opens a window.

## Measurements

One machine (18-core Xeon W-2195), OpenJDK 25.0.5, `-Xms4G -Xmx4G`, medians of 5 runs per mode from
`scripts/bench-server.sh`. "Done" is wall time from JVM start to the server's "Done" line; tick time is a
`/tick sprint` after an equal warm-up sprint.

Minecraft 26.4, Fabric API + Lithium + FerriteCore + Krypton + ServerCore, 256 force-loaded chunks with 293 entities,
3000-tick sprints:

| Mode | JVM start → "Done" | ms/tick |
|---|---|---|
| Fabric (Knot) | 11.09 s | 2.25 |
| Baked | 8.48 s (−24%) | 2.30 |
| Baked + JDK AOT cache | 6.86 s (−38%) | 2.30 |
| Native executable (GraalVM CE 25.6.5.1, Serial GC) | 3.37 s (−70%) | 4.17 |

The native executable starts three times faster but ticks 1.85× slower (4.05–4.30 ms in every run, against
2.13–2.38 ms for the JVM modes). Only a small part of that is the Serial GC: in a 3000-tick sprint it paused 5
times for 826 ms in all (about 7% of the time, ~150 ms per pause, which a player would notice as a hitch). The rest
is code quality: HotSpot's JIT optimizes with profiles of the running game, which ahead-of-time compilation in
GraalVM Community Edition does not have. That makes the native build a fit for fast restarts and small servers,
not yet for throughput.

Minecraft 1.21.1, Fabric API + [Sable](https://modrinth.com/mod/sable) (52 mods with its embedded libraries), four
saved 48-block jenga towers plus a 216-body grid dropped right before each sprint (408 physics bodies),
600-tick sprints (`scripts/bench-workloads/sable-*.commands`):

| Mode | JVM start → "Done" | ms/tick |
|---|---|---|
| Fabric (Knot) | 10.01 s | 47.97 |
| Baked | 8.15 s (−19%) | 48.26 |
| Baked + JDK AOT cache | 6.73 s (−33%) | 47.81 |
| Native executable (GraalVM CE 25.6.5.1, Serial GC) | 3.50 s (−65%) | 64.02 |

The native executable ticks 1.33× slower here (59.6–65.1 ms), less than on 26.4 because much of the tick is Sable's
physics engine, which is native code either way.

Minecraft 26.3, the Create Fly pack (18 mods from `scripts/packs/create-fly.txt`, 67 counting embedded libraries),
64 rotating bearing contraptions, 64 fans with items hovering over them and about 1,900 kinetic block entities
(`scripts/bench-workloads/make-create-template.sh`), 3000-tick sprints:

| Mode | JVM start → "Done" | ms/tick |
|---|---|---|
| Fabric (Knot) | 17.91 s | 7.25 |
| Baked | 14.91 s (−17%) | 7.32 |
| Baked + JDK AOT cache | 12.37 s (−31%) | 7.43 |

The ranges do not overlap (17.6–18.1 s, 14.6–15.2 s, 12.2–12.6 s). The gain is smaller in percent than on 26.4 but
similar in seconds (3.0 s baked, 5.5 s with the cache; 2.6 s and 4.2 s on 26.4): the pack does about as much Mixin
work (450 classes changed by Mixin, against 428) and spends more of its startup on loading data (6,549 advancements,
recipes) and on REI's recipe displays, which baking does not touch.

Native executables of the same server, measured in a later session next to the baked JVM (median of 5 runs, range in
brackets; every native build with `-march=native`, see [Native executable](#native-executable-experimental)):

| Mode | JVM start → "Done" | ms/tick |
|---|---|---|
| Baked (OpenJDK 25.0.5.1, G1) | 14.79 s | 7.24 (7.10–7.45) |
| Native, GraalVM CE 25.6.5.1, Serial GC | 8.91 s | 13.00 (12.61–13.06) |
| Native, Oracle GraalVM 25.0.4, G1, `-O3` | 6.21 s | 9.85 (9.74–11.51) |
| Native, Oracle GraalVM 25.0.4, G1, `-O3`, PGO | 5.77 s | 8.15 (8.00–8.30) |

Profile-guided optimization closes most of the gap to the JIT: 13% slower per tick, against 80% for Community
Edition, while reaching "Done" 2.6 times sooner than the baked JVM. The profile came from a training run of this
same workload, so this is a best case for it. Without a profile, Oracle's G1 build ran either near 9.8 or near
11.5 ms per tick, depending on the run.

Tick times of the three JVM modes are within run-to-run noise in every setup (2.13–2.38 ms on 26.4; 47.4–49.3 ms
with Sable, where an earlier run landed either near 45 or near 48.4 ms in every mode; 7.09–7.70 ms with Create, plus
one 8.23 ms run with the AOT cache): the bytecode is the same, so the JIT produces the same code. The gain is startup. The JDK's AOT cache barely helps Knot (7.7 s → 7.1 s to the EULA check in an
earlier test), because classes from custom class loaders are not cached; baking moves them to the application
class loader, where the cache applies.

### Client

Minecraft 26.4 client with the eight test mods, on a second machine: Intel i9-9820X, NVIDIA GTX 1080 (Vulkan
backend), NixOS, OpenJDK 25.0.5, the launcher's default JVM options (ZGC, 4 GB heap). Render and simulation distance
32, a 1887×2118 window, FPS uncapped, VSync off. Medians of 5 runs per mode from `scripts/bench-client.sh`
(see [Client benchmark](#client-benchmark)); "loading" is the first 20 s after joining, "steady" the next 40 s,
standing still.

| Mode | Process start → title screen | World join | Title + join |
|---|---|---|---|
| Fabric (Knot) | 19.08 s | 5.85 s | 24.9 s |
| Baked | 14.87 s (−22%) | 4.85 s (−17%) | 19.7 s (−21%) |
| Baked + JDK AOT cache | 12.55 s (−34%) | 3.89 s (−34%) | 16.4 s (−34%) |

The ranges do not overlap: title screen in 17.4–20.9 s on Knot, 13.6–15.1 s baked, 11.5–12.9 s with the AOT cache;
world join in 5.7–6.5 s, 4.6–5.1 s and 3.7–4.0 s. Joining a world gets faster too, because it loads many classes for
the first time, and Knot runs each of them through Mixin as it loads.

| Mode | Loading: avg FPS | Loading: p99.5 | Steady: avg FPS | Steady: p50 | Steady: p98 | Steady: p99.5 |
|---|---|---|---|---|---|---|
| Fabric (Knot) | 324 | 58 | 490 | 618 | 176 | 128 |
| Baked | 331 | 59 | 491 | 606 | 185 | 131 |
| Baked + JDK AOT cache | 330 | 59 | 479 | 601 | 181 | 131 |

Percentiles are frame times shown as FPS (p98 = 1000 / 98th-percentile frame time in ms). Frame rates are the same
within noise: average FPS of single runs spread over 465–505 in every mode, and no mode had a frame over 50 ms once
loading was done. As on the server, the game runs the same code once loaded.

The Create Fly pack on Minecraft 26.3 (75 mods counting embedded libraries), same machine and settings, a 3798×2118
window:

| Mode | Process start → title screen | World join | Title + join |
|---|---|---|---|
| Fabric (Knot) | 32.22 s | 6.96 s | 39.2 s |
| Baked | 28.60 s (−11%) | 6.50 s (−7%) | 35.1 s (−10%) |
| Baked + JDK AOT cache | 23.45 s (−27%) | 5.49 s (−21%) | 28.9 s (−26%) |

| Mode | Loading: avg FPS | Loading: p99.5 | Steady: avg FPS | Steady: p50 | Steady: p98 | Steady: p99.5 |
|---|---|---|---|---|---|---|
| Fabric (Knot) | 116 | 27 | 162 | 208 | 66 | 54 |
| Baked | 120 | 27 | 164 | 213 | 66 | 55 |
| Baked + JDK AOT cache | 118 | 26 | 169 | 221 | 68 | 57 |

Again no overlap in startup (title screen in 31.1–36.7 s, 27.3–29.6 s and 23.0–24.7 s; world join in 6.7–7.4 s,
6.2–6.7 s and 5.3–5.6 s), and frame rates within noise (single runs at 140–176 average FPS in every mode). Baking
saves about as many seconds as with the eight test mods (3.6 s to the title screen, against 4.2 s), a smaller share
of a longer startup. The AOT cache saves more (8.8 s, against 6.5 s), probably because the pack has more classes to
load and link (57,699 in the bake, against 51,307).

**A bigger Fabric pack, timed by hand**: 84 quality-of-life and optimization mods on Minecraft 26.2 (among them
Sodium, Sodium Extra, Iris, Lithium, Voxy, Bobby, Litematica, Tweakeroo, MiniHUD, Carpet, ViaFabricPlus, Journeymap,
Jade, Polymer and Fabric Language Kotlin), on a desktop with a GPU. With Prebake (no native executable) it loaded in
about 20 s, as usual in about 32 s. One run each, stopwatch timing that may have started a few seconds late.

### Automatic mode

The agent on this machine (Linux, OpenJDK 25.0.5 and 21; servers with `-Xms4G -Xmx4G`; the client headless on
software rendering, so only its startup counts), one run per line, in launch order:

| Launch | Create server (26.3, Java 25) | Sable server (1.21.1, Java 21) | 26.4 client: title screen / join |
|---|---|---|---|
| 1: Fabric, bakes after exit | 16.89 s | 10.12 s | 13.32 s / 6.91 s |
| 2: baked, saves the archive at exit | 18.19 s | 9.63 s | 14.40 s / 7.17 s |
| 3: baked + archive | 11.60 s | 6.45 s | 9.39 s / 5.66 s |
| 4: baked + archive | 11.95 s | 6.56 s | 9.35 s / 5.81 s |

Server times are process start → "Done"; the background bakes took 13.0 s, 6.5 s and 19.5 s. The Create server
replaced its process (Java 25), the Sable server ran the baked game as a child process (Java 21); forced into child
mode, the Create server reached "Done" in 11.55 s. The client's launches 3 and 4 include the extra JVM start with
ZGC described above (about 1.1 s each here): the run script with the same archive reaches the title screen in
8.05 s.

The agent uses the JVM's dynamic class data archive rather than the JDK AOT cache that the run scripts use, because
it measured faster here (median of 3 runs, baked launches):

| Cache | Create server: "Done" | 26.4 client: title screen |
|---|---|---|
| None | 14.81 s | 10.38–10.64 s (2 runs) |
| JDK AOT cache (`-XX:-AOTClassLinking`) | 12.09 s | 8.55–8.76 s (2 runs) |
| Dynamic archive (`-XX:+AutoCreateSharedArchive`) | 11.29 s | 8.03–8.07 s (2 runs) |

It also works on Java 21 and checks itself: the JVM makes a new archive when the JDK changes. When a jar on the
class path has changed, though, it only stops using the archive, so the baked launcher deletes it then (a new bake
deletes it too).

A client's first launch with the window (the default), on GraalVM Community's JDK 25 with G1, from the launch to
the player's game starting:

| | 26.4 client (eight test mods) | Connector pack (NeoForge 1.21.1) |
|---|---|---|
| Bake | 9.0–9.9 s | 15.7–16.8 s |
| Hidden start, archive saved | 24–25 s (138 MB) | 1:02–1:10 (293 MB) |
| In all, to the player's game | about 45 s | about 1:30 |

The Connector pack's game then reached its title screen in 31.0–32.2 s ("Game took", ModernFix) with the hidden
start's archive. Earlier, on Debian's OpenJDK 25 with an archive saved at the end of a session, it took
29.9–30.1 s; the two JDKs differ, so this is no measure of the archive's coverage.

### Where the time goes (`prebake profile`)

`prebake profile` reads a Java Flight Recorder file of a launch and shows what the game's main thread did over time,
and the time of each phase of a launch: class loading, Prebake's launcher, the vanilla bootstrap and its block shape
cache, mods' entrypoints, shaders, textures, models, datapacks, world generation and so on. Record a launch with these
JVM options (next to `-javaagent:` in the launcher's JVM arguments, or in `JAVA_OPTS` for the run scripts), and quit the
game once it has done what you measure:

```sh
-XX:FlightRecorderOptions=stackdepth=256
-XX:StartFlightRecording=filename=startup.jfr,settings=profile,jdk.CPUTimeSample#enabled=true
```

The game writes `startup.jfr` in its game directory when it exits. `jdk.CPUTimeSample` (JDK 25 or later, Linux) samples
every thread by the CPU time it uses, so the report is in milliseconds of CPU; elsewhere leave it out, and the report
falls back to the JDK's usual samples, which only give shares. With the agent, the recording is the baked game's: the
bake leaves the option out, and the launcher JVM that started the game drops its own recording. Then:

```sh
java -jar prebake.jar profile startup.jfr               # everything
java -jar prebake.jar profile startup.jfr --until 10    # the first 10 s after the JVM started
java -jar prebake.jar profile startup.jfr --phase "block shape"   # the methods inside one phase
```

The recording holds the JVM's command line and environment; the report holds only method names, so share the report
rather than the file. The phases go by Mojang's names, which Minecraft 26.1 and later use at run time (and NeoForge on
1.21.x); a Fabric game on 1.21.x runs with intermediary names, and its game code falls under "other".

On the 26.4 client of [Client benchmark](#client-benchmark) (baked, launched through the agent), the main thread up to
the title screen:

```
     0.0-   0.5 s  class loading  (main thread busy  28%)
     0.5-   1.0 s  Prebake's launcher  (main thread busy  52%)
     1.0-   1.5 s  game main method (other)  (main thread busy  82%)
     1.5-   2.0 s  DataFixerUpper (DFU)  (main thread busy  56%)
     2.0-   2.5 s  vanilla bootstrap (registries)  (main thread busy  60%)
     2.5-   3.5 s  block shape cache (BlockState.initCache)  (main thread busy  68%)
     3.5-   4.0 s  Minecraft constructor (other)  (main thread busy  42%)
     4.0-   4.5 s  mods' client entrypoints (onInitializeClient)  (main thread busy  34%)
     4.5-   5.5 s  Minecraft constructor (other)  (main thread busy  52%)
     5.5-   6.0 s  shaders  (main thread busy  30%)
     6.0-   6.5 s  textures and atlases  (main thread busy  86%)
```

The block shape cache (every block state's collision and face shapes, computed one after another) is 530 ms of CPU
there. Resource loading runs on worker threads: in the first 7 s, 2.7 s of CPU for models, 2.2 s for textures and
0.8 s for fonts, across all of them.

## How it works

`prebake bake` (and the agent's background bake) starts a second JVM set up like a Fabric server launch (same libraries, game jar and working
directory) with `prebake.baker.BakerMain` as the main class:

1. **Initialize Knot without launching the game** (`KnotSession`): Fabric locates the game, resolves mods, loads
   class tweakers and bootstraps Mixin exactly as for a real launch. Mods' `preLaunch` entrypoints run here.
2. **Enumerate** every class in Knot's code sources, in Knot's lookup order (`ClassUniverse`).
3. **Transform** each class through Knot's own pipeline: `getClassByteArray(name, true)` (Fabric transforms),
   then the Mixin transformer (`Baker`). Classes whose bytes changed go into the overlay. Any Mixin failure fails
   the bake, because Mixin can silently stop transforming after an error.
4. **Close over references** from Mixin output: Mixin's on-demand synthetic classes are generated, and classes
   that mixin tooling defined while applying mixins (MixinExtras' `LocalRef` implementations) are taken from a
   Java agent that records class definitions in the bake JVM (`DefinedClassRecorder`). Anything still missing is
   reported.
5. **Write the output** (`BakeOutput`), in `<server>/prebake/` by default:
   - `overlay.jar`: changed and generated classes; first on the class path, so they shadow the originals
   - `unsigned/`: unsigned copies of every signed jar on Knot's class path. The JVM rejects a package whose
     classes have different signers; Knot never passes certificates, but on a flat class path the unsigned overlay
     would meet Mojang's signed server jar, and on 1.21.1 Fabric API's signed modules split packages between
     themselves. Signed packages that remain (Fabric Loader's own jars) are checked and reported.
   - `server.args`, `run-server.sh`: the flat class path and launch script
   - `bake.properties`: the mod set that was baked; `bake-report.txt`: counts, warnings, failures

At runtime, `prebake.runtime.BakedLauncher` replaces Knot as Fabric's `FabricLauncher`. It follows `Knot.init`
minus the class loader and transformers, so Fabric Loader still discovers mods, runs entrypoints and serves its API.
It refuses to start if the mod set differs from the bake, or if the bake was incomplete.

Mixin is started as on Knot (so mods can call its APIs) but given no configs and no transformer, so it never
transforms anything. Mixin config plugins are another matter: Mixin calls their setup hooks when it starts, and some
mods initialize there (ImmediatelyFast loads its config in `onLoad` and has no other entrypoint; Sodium and Lithium
load their option files). The bake records every config Mixin selected (`mixin-plugins.txt`), and the launcher
creates the plugins and repeats `onLoad`, `getRefMapperConfig`, `acceptTargets` and `getMixins` in Mixin's order
before the `preLaunch` entrypoints. The per-class hooks (`shouldApplyMixin`, `preApply`, `postApply`) belong to
applying mixins and are not repeated; the bake report lists plugins whose `preApply`/`postApply` do any work.

Fabric Loader and Mixin internals are only touched in `KnotSession` and `BakedLauncher`; that is where loader
updates will need attention.

## Native executable (experimental)

A baked server is plain classes on a flat class path, which is what GraalVM `native-image` needs: it cannot follow
a custom class loader such as Knot. Tested on the setups above (26.4, 1.21.1 with Sable, whose Rust physics
engine runs through JNI, and the 26.3 Create pack) with GraalVM Community 25.6.5.1, and on the Create pack with
Oracle GraalVM 25.0.4 (G1 and profile-guided optimization, [below](#oracle-graalvm-g1-and-profile-guided-optimization)).

```sh
# 1. Training run: the baked server under GraalVM's tracing agent, which records the reflection, resource, JNI
#    and foreign-function use native-image cannot see on its own (merged into prebake/native/agent-config).
scripts/native-trace.sh run/server /path/to/graalvm        # scripted: starts, exercises from the console, stops
#    or by hand (join it, play, then 'stop'):
PREBAKE_TRACE=1 JAVA=/path/to/graalvm/bin/java run/server/prebake/run-server.sh

# 2. Build (about 2.5 minutes and 19 GB of RAM at peak on an 18-core machine; a 120 MB executable).
java -jar build/libs/prebake.jar native --server-dir run/server --graalvm /path/to/graalvm

# 3. Run. Mod jars and the game jar stay in use: Fabric Loader reads metadata and resources from them.
run/server/prebake/run-native.sh
```

What it takes, beyond the tracing agent's metadata (`prebake.nativeimage`, `prebake native`):

- **Code sources.** Fabric Loader identifies jars by asking a class's protection domain or a resource URL where it
  came from. In an image the answer is the executable, or nothing. Substitutions of `UrlUtil.getCodeSource` and
  `ManifestUtil.readManifest(Class)` look the name up on the class path the image was built from, which the run
  script passes as `-Dprebake.classPath`. The launcher also sets `java.home` (Fabric registers the runtime as the
  `java` mod at that path).
- **Fabric API's event invokers.** Fabric API for 26.x generates a class per event (loop invokers, then unrolled
  ones with listeners as JIT constants) and loads them as hidden classes; an image cannot define classes. A
  `Proxy`-based loop invoker reproduces the generated code's combinations, pass values and exception handling
  (`NativeLoopInvoker`, unit-tested against those semantics), and events get plain `ArrayBackedEvent`s. Listener
  interfaces are found at build time from `Event<...>` generic signatures on the class path (148 on this setup).
- **`MethodHandleProxies`**, which Fabric Loader uses for method reference entrypoints (`"a.B::init"`), also
  defines hidden classes since JDK 22; it gets a `Proxy`-based implementation, with proxies registered for
  Fabric's entrypoint interfaces.
- **Game data**: every `data/` and `assets/` file of the game jar is embedded by exact name, because Minecraft
  opens its built-in data pack as a file system and walks it (`data/**` would also pull in mods' data).
- **Log4j 2.22** (Minecraft 1.21.x) creates a lambda class at run time to call `ServiceLoader`, and without it
  finds no logging backend; it loads services directly instead (newer Log4j does not do this).
- **JFR**: images are built with `--enable-monitoring=jfr`, because 1.21.x registers a Flight Recorder event
  while loading the world (and Minecraft's `/jfr` needs it anyway).
- **HTTPS and jar URLs**: images are built with `--enable-url-protocols=http,https,jar`. An image opens only file
  and resource URLs by default, and an online server needs Mojang's services: player authentication, and the keys
  that check chat signatures. Without it the 26.3 server hung on its first tick: its authlib turns the refused URL
  into an `Error` that its fetch task does not catch, and the server thread then waits forever for the key set.
  Mods also make `jar:` URLs of their own jars (Polymer does, while the game registers its content).
- **Build fixes**: Netty is initialized at run time (one Netty jar asks for all of it at build time, which captures
  Log4j loggers in the image), and JOML is built from a copy without its Java 1.2 `package-info` classes, which
  the JVM refuses to define and which abort the build.

Limits: Community Edition has only the Serial GC; anything a training run did not exercise (reflection, resources,
a mod's custom entrypoint written as a method reference) fails at run time, so train with real play; mods that
generate classes at run time are only covered when training saw the same classes (see [Clients](#clients-more-experimental)),
and hidden classes not at all; mods that edit the JVM's own internals cannot run in an image (ViaFabricPlus adds
enum constants by writing fields of `java.lang.Class`, which an image's classes do not have, and crashes while the
game starts); every mod change needs a new bake, training run and build.

### Oracle GraalVM: G1 and profile-guided optimization

Oracle GraalVM (under Oracle's GraalVM Free Terms and Conditions, not the open-source license) adds the G1 collector
and profile-guided optimization, which brought the Create server from 13.00 to 8.15 ms per tick ([Measurements](#measurements)).
Extra native-image options go through `--native-image-arg`:

```sh
G=/path/to/oracle-graalvm
arg() { for a in "$@"; do printf -- '--native-image-arg\n%s\n' "$a"; done; }

# 1. An instrumented build. The JFR recording only works around a builder crash with --pgo-instrument in
#    Oracle GraalVM 25.0.4 (JfrJvmtiAgent::retransform_classes): it sets up JFR in the builder's own JVM first.
java -jar prebake.jar native --server-dir S --graalvm $G $(arg --gc=G1 -march=native --pgo-instrument \
  -J-XX:StartFlightRecording=filename=/tmp/builder.jfr)

# 2. Run it the way the server is used (slower than usual: 21–24 ms per tick here); stopping it writes the profile.
NATIVE_OPTS="-Xms4G -Xmx4G -XX:ProfilesDumpFile=S/prebake/native/server.iprof" S/prebake/run-native.sh

# 3. The optimized build.
java -jar prebake.jar native --server-dir S --graalvm $G $(arg --gc=G1 -march=native -O3 \
  --pgo=S/prebake/native/server.iprof -J-XX:StartFlightRecording=filename=/tmp/builder.jfr)
```

`-march=native` ties the executable to this machine's CPU. The builds took 5–7 minutes and 21–25 GB of RAM at peak
on the 18-core machine; the executable is 270 MB with a profile and 625 MB without, probably because with a profile, code the training
run never reached is compiled for size rather than speed.

### Clients (more experimental)

The Fabric 26.4 test client (eight mods and the bench mod) runs as a native executable: title screen, world, quit,
headless here on Mesa's software renderer and on a desktop with a GTX 1080 ([results](#on-a-real-gpu)). Other mod
sets are untried.

```sh
# 1. Training run: play the baked client on GraalVM's JDK (join a world, move around, quit). GraalVM's agent
#    records reflection, resources and JNI; Prebake records the classes that mods generate (see below).
PREBAKE_TRACE=1 JAVA=/path/to/graalvm/bin/java run/client/prebake/run-client.sh

# 2. Build, with G1 (Oracle GraalVM; see below). Writes prebake/native/client and prebake/run-native-client.sh.
java -jar build/libs/prebake.jar native --client-dir run/client --graalvm /path/to/oracle-graalvm \
  --native-image-arg --gc=G1

# 3. Run (an offline launch, as run-client.sh is; NATIVE_OPTS for -Xmx and the like, default -Xmx4G).
run/client/prebake/run-native-client.sh
```

**Training without playing (more experimental).** With `PREBAKE_TRACE=title` instead of `1`, the training run is the
start that [automatic mode](#automatic-mode-java-agent) does before a player's first launch: the window stays hidden
(type `show` and Enter to see it), and the game closes itself once it shows the title screen, about two minutes here.
That run leaves a mark (`prebake/native/title-screen-training`), and `prebake native` then adds what the game needs
in a world, which no run has seen:

- **Every class on the class path, registered by name** (50,264 here; not ICU's locale data, which native-image could
  not build in). Mods look up the game's classes and their methods: Lithium checks which entity classes override a
  method, and with the game's classes unregistered it found none and stopped the world from loading. A class
  registered by name adds its name and its members' signatures to the executable, not their code.
- **The whole code of every mod jar** (`-H:Preserve`; the jars with a `fabric.mod.json`, 61 here with Fabric API's
  modules), for the mods' code that only runs in a world.

Singleplayer also needs two Netty classes that the integrated server creates by reflection; every client build adds
them. Here the test client built in 6:38 (40.7 GB of RAM at peak, a 722 MB executable, against 5:43, 27.6 GB and
550 MB after a training run in a world), and two runs loaded a singleplayer world, ran 35 s and quit cleanly. Only
that is tested: multiplayer, the Nether and the End, mods' screens and other mod sets are not. A later
`PREBAKE_TRACE=1` run adds to the training data as usual and removes the mark.

What a client needs beyond a server:

- **LWJGL's JNI bindings.** On Java 22 and later, LWJGL 3.4 calls native code through Foreign Function bindings
  that it generates as hidden classes at run time. The image is built from a copy of LWJGL's jar without those
  Java 22+ classes, so LWJGL uses its JNI implementation, which it supports in native images.
- **Classes that mods generate.** Sodium generates a vertex serializer class for each pair of vertex formats it
  converts between and defines it with `Lookup.defineClass`. GraalVM's tracing agent leaves out classes defined by
  the application class loader, so training runs add a recorder of Prebake's own (`-javaagent:prebake.jar=native-training`)
  that saves them to `prebake/native/defined-classes`; the build compiles them in with their SHA-256 hashes, and in
  the executable `Lookup.defineClass` returns the compiled class when the bytes match. Other bytes fail with an
  error that asks for another training run.
- **Foreign Function API** (`-H:+ForeignAPISupport`) for OSHI, which Minecraft's system report uses.

On this machine (3 runs each, the bench mod's world, 854×480):

| Launch | Title screen | World join |
|---|---|---|
| Baked on the JVM, JDK AOT cache (OpenJDK 25.0.5, ZGC) | 8.56–8.73 s | 5.69–5.74 s |
| Native, GraalVM Community 25.6.5.1 (Serial GC) | 5.58–5.71 s | 5.09–5.34 s |
| Native, Oracle GraalVM 25.0.4 (G1) | 3.98–4.07 s | 3.04–3.10 s |

**Use G1 for a client.** With Community Edition's Serial GC the game froze for about half a second in every run,
10–20 s after joining (a full collection, 478–507 ms), besides 40–55 ms young collections every 1.6 s or so; a 1 GB
young generation made those rarer but 270–400 ms long. With G1 there was no collection in the 20 s in the world.
Whether frame rates hold up is the open question: the code is compiled ahead of time without the JIT's profile, and
the Create server took 36% longer per tick natively with G1 and no profile ([above](#oracle-graalvm-g1-and-profile-guided-optimization)).
The builds took 3–6 minutes and 20–28 GB of RAM at peak here (with `--native-image-arg -J-Xmx40g`); the executable
is 178 MB from Community Edition and 550 MB from Oracle GraalVM.

#### On a real GPU

The same client on the second machine of the [client measurements](#client) (i9-9820X, GTX 1080, NixOS): render
and simulation distance 12, a 1887×2118 window, FPS uncapped, VSync off, 4 GB heap. Medians of 3 runs per mode
from `PREBAKE_BENCH_MODES="baked+aot native" scripts/bench-client.sh`; the JVM ran OpenJDK 25.0.5 with the
launcher's default options (ZGC), the native client was built with Oracle GraalVM 25.0.3 (G1) from nixpkgs.

| Mode | Title screen | World join | Loading: avg FPS | Loading: p99.5 | Steady: avg FPS | Steady: p50 | Steady: p98 | Steady: p99.5 |
|---|---|---|---|---|---|---|---|---|
| Baked + JDK AOT cache | 11.99 s | 4.37 s | 469 | 66 | 692 | 773 | 277 | 202 |
| Native (G1) | 4.12 s (−66%) | 2.84 s (−35%) | 618 | 163 | 637 | 771 | 284 | 201 |

Startup ranges do not overlap (title screen in 10.8–13.1 s and 3.9–4.2 s, world join in 4.30–4.38 s and
2.78–3.03 s). While chunks load, the native client is smoother, since the JVM is still compiling its hot code then.
Once settled, median and slow-frame percentiles are the same and neither mode had a frame over 50 ms, but average
FPS is 8% lower and varies more between runs (604–725 against 683–714): code compiled ahead of time without a
profile. Profile-guided optimization, as on the server, is untried for clients.

On NixOS, with GraalVM from nixpkgs (`graalvmPackages.graalvm-oracle`, unfree, or `graalvm-ce`), two things were
needed:

- `libstdc++.so.6` on `LD_LIBRARY_PATH` (`stdenv.cc.cc.lib`) for the training run and the executable: LWJGL's
  OpenAL library needs it, and Oracle GraalVM's JVM does not load it the way nixpkgs' OpenJDK does.
- For G1, a copy of nixpkgs' `native-image` wrapper without its `-H:CLibraryPath` entry for glibc's static
  libraries, passed as `--graalvm`. G1's C++ code uses libm, native-image then links glibc's static `libm.a`
  into the dynamically linked executable, and the link fails (`undefined reference to _dl_x86_cpu_features`).
  Builds with the Serial GC are not affected.

The executable holds Minecraft's and the mods' code: like the baked output, it is for your own use only.

## Known gaps

- **The agent has only run on Linux** (see [Automatic mode](#automatic-mode-java-agent)).
- **NeoForge: one pack, NeoForge 21.1.268, and the client only on a headless display** (see
  [NeoForge](#neoforge-experimental)). The console prints a few lines from Mixin config plugins in Minecraft's
  shorter format instead of NeoForge's; the log files are the same.
- **Fabric clients have been benchmarked with two mod sets** (the eight test mods on 26.4, the Create Fly pack on
  26.3), on one machine, and timed by hand with a third (84 quality-of-life and optimization mods on 26.2).
- **Behaviour differences from Knot**, by design of a flat class path: no class path isolation
  (`setAllowedPrefixes` / `setValidParentClassPath` are no-ops); other-side classes are not blocked at load time
  (Knot throws for them); a game class duplicated in a loader library resolves to whichever comes first.
- **Mixin transforms nothing at runtime.** It is started without configs so mods can call its APIs, and config
  plugins' setup hooks are repeated, but mods that add mixin configs or ask Mixin to transform classes after
  startup (rare) will misbehave.
- **`preLaunch` entrypoints run during the bake** (as they would on a real launch), so they can have side effects.
- **A client's archive covers the start up to the title screen.** The hidden start saves it, so classes first used
  later (joining a world) are not in it, and load as without the archive. With `-Dprebake.auto=false` the archive
  comes from the player's first baked session instead, world and all, at the cost of a 10 s longer exit then.
- **The hidden start knows when the game has loaded by Minecraft's `setScreen` and `setOverlay`** (on `Minecraft`,
  in Mojang's or Fabric's intermediary names, or on `Gui` from 26.4) and by when classes stop loading: it closes the
  game 3 s after the last new class once the loading screen is gone or the title screen shows, 10 s after it once
  another screen shows, and 30 s after it if neither happens. It hides the window through GLFW (up to 26.0) or SDL
  (from 26.1), by the calls Minecraft makes; a mod that opens the window its own way would show it.
- **The window and the hidden start have been tried on two clients**: the Fabric 26.4 test client (SDL, OpenGL) and
  the NeoForge Connector pack above (GLFW), on a headless X display without a window manager, with Java 25
  (GraalVM Community's JDK; Debian's Java 25 package has no AWT, so the steps went to the console there). A hidden
  window under Wayland, with a window manager, or with 26.x's Vulkan renderer has not been tried. If a hidden game
  stops drawing, it is closed 30 s after its last new class, and the JVM exits a minute later if it does not close.
- **Only the mods above have been tried**, with one more NeoForge pack on a desktop (see [NeoForge](#neoforge-experimental)).
- **The JDK AOT cache needs `-XX:-AOTClassLinking`** on the OpenJDK 25.0.5 build used here: with class linking
  on, the JVM crashed while writing the cache. The run script adds the flag; `PREBAKE_AOT_LINKING=1` removes it.

## Roadmap

1. Harden the baker: a larger mod corpus, a byte-for-byte comparison with Mixin's runtime output
   (`-Dmixin.debug.export=true`).
2. The agent on Windows and macOS, and in Prism Launcher, the Minecraft Launcher and the Modrinth App.
3. GraalVM `native-image`: coverage beyond scripted training runs (player connections), and profiles from real play
   rather than a benchmark; for clients, profile-guided optimization, more mods, and title-screen training tested
   in real play (multiplayer, other dimensions), which could let automatic mode build a native client by itself.
4. NeoForge: more packs, a client on real hardware, and ideally an upstream hook in FancyModLoader instead of the
   agent's patches.

## Legal

Prebake is licensed under the [Apache License 2.0](LICENSE). Two of its files include code adapted from Fabric Loader;
see [NOTICE](NOTICE).

The license covers Prebake, not what it makes. Run it on your own machine against your own copy of the game. Baked
output contains Mojang's code and modified mod code; do not redistribute it.
