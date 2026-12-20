# Loader mixer (design)

A design for running NeoForge and Fabric mods together in one Minecraft, with Prebake's baking and, on Linux, a CRaC
checkpoint. "Loader mixer" is a working name.

**Built so far,** on 1.21.1: a [prototype](prototype/README.md) of the new startup order, the [list of mods](#the-list-of-mods),
the [bake report](#the-bake-report), and an experiment that runs the
[original Fabric Loader](#the-original-fabric-loader-as-a-guest) in NeoForge's game. Everything else is a design.

How sure each claim is:
- **Measured:** counted or timed on the test packs. [Measurements](#measurements) says how.
- **Prototype:** tried in a game with the prototype.
- **Read:** read from the code of the version named, not tried in a game.
- **Untested:** an idea.

## The idea

One small loader, with the real NeoForge underneath:

| Layer | What is used |
|---|---|
| Minecraft and modding API | The real NeoForge, unmodified where possible |
| Fabric mods | [Sinytra Connector](https://github.com/Sinytra/Connector) and [Forgified Fabric API](https://github.com/Sinytra/ForgifiedFabricAPI) |
| **New:** startup | Both kinds of mods take turns; NeoForge content is registered on demand |
| **New:** launch | NeoForge's own loader is replaced by a small runtime that starts a baked game |
| Speed | Prebake's bake, class data archive, and optionally a CRaC checkpoint |

Players drop mods of both kinds into one folder.

**Goals**
1. Both kinds of mods see each other's blocks and items at startup.
2. Launches do no work that could have been done once, at bake time.
3. Problems are reported at bake time, with the names of the mods involved.

**Not goals**
- Running a mod on a Minecraft version it wasn't made for. Each version needs its own mods and its own bake.
- Rewriting NeoForge's or Fabric's API.
- Any combination of loaders. See [Other loaders](#other-loaders).

## Why NeoForge is the base

A modding platform is a loader (finds mods, loads classes, orders startup) and an API with changes to Minecraft. For
NeoForge 21.1 the loader is about 440 classes, and the API and changed Minecraft classes are about 3,100 (measured).
Only the loader is worth replacing.

**NeoForge's API can't be put on top of another base by forwarding calls.** In the 94-mod test pack (measured):
- Mods use 606 of NeoForge's classes, with 2,464 methods and fields. Forwarding could cover these.
- 66 of 92 jars use 492 methods and fields that NeoForge adds to *Minecraft's* classes, such as
  `ItemStack.getCapability`. There is no NeoForge class to replace.
- 46 jars override methods that NeoForge's changed Minecraft calls, such as `getLightEmission` with a position.
- 17 jars have mixins into NeoForge's own classes, including Create, Sable and ModernFix.

The pack's mods use only 58 classes of NeoForge's *loader*, mostly `@Mod`, `ModList`, the configs and the setup events.
That part is small enough to provide.

**Alternatives considered:**

| Alternative | Why not |
|---|---|
| Fabric as the base, like [Kilt](https://github.com/KiltMC/Kilt) | It has to rewrite NeoForge's changes as mixins, about 1,000 source files, for every Minecraft version. Better for packs that are mostly Fabric mods |
| An own API, with wrappers for both | The work of Kilt and Connector together. Quilt gave up its own library in December 2025 because keeping up with Minecraft and Fabric API wasn't feasible ([FAQ](https://quiltmc.org/en/about/faq/)) |
| Two copies of Minecraft in one process | The same class loaded twice is two types, so blocks can't be shared |
| Running both kinds of mods in parallel | Fabric Loader starts mods one at a time, and registries aren't thread-safe. It would save 1 s at most (measured) |

## Startup order

**Today, with Connector on 1.21.1** (read): all Fabric entrypoints run at the top of `Minecraft`'s constructor. Then
come the options and the window, and only then are NeoForge's mods constructed and their content registered. So a
Fabric mod can't see any NeoForge content while it starts.

This also breaks mods that never look at each other. In
[Connector issue 1957](https://github.com/Sinytra/Connector/issues/1957), BetterEnd (Fabric) registers its mobs'
attributes, which loads Minecraft's `Parrot` class. Vanilla Backport (NeoForge) has a mixin there that asks for its own
creaking, which isn't registered yet: `Trying to access unbound value`. The issue was closed as not planned. Vanilla
Backport avoids it since 1.1.5 by adding its sounds later, but the newest Connector (beta.17) still crashes with
1.1.4.3.

The crash report blames something else: after the real error the game runs on for about a second, then fails in BCLib's
model loading. A loader should stop at the first error and name both mods.

Two more problems have the same cause (prototype):
- Fabric add-ons of Farmer's Delight use its effects in their food, so they fail the same way.
- Some NeoForge libraries ask which mods are loaded. NeoForge's mod list doesn't exist yet, so a Fabric mod that uses
  such a library fails. This Rocks! with MidnightLib does.

**New order:**

| Step | Who | What |
|---|---|---|
| 1 | NeoForge | Mod constructors, in parallel as today. Most mods only list their content here |
| 2 | NeoForge | New registries are added (`NewRegistryEvent`). The list of registries stays open |
| 3 | Fabric | `main`, then `client` entrypoints, one at a time. NeoForge content is registered on demand |
| 4 | NeoForge | Datapack registries, then `RegisterEvent` for everything not registered yet |
| 5 | NeoForge | Registries lock, configs load |
| 6 | Loader | CRaC checkpoint, if used |
| 7 | Both | Window, first resource reload, setup events |

The prototype does steps 1 to 5 in this order, but 4 and 5 still come after the window, where NeoForge does them today.
The CRaC prototype moves them in front of it. The two haven't been combined.

**Where it goes.** Fabric mods expect to start before Minecraft's options exist. Fabric API, for example, refuses new
key bindings after that (Forgified Fabric API allows them a little longer). So it is safer to move NeoForge's
constructors up to the Fabric entrypoints than the other way round. NeoForge 21.11 and 26.4 already load mods before
`Minecraft` exists, so running without options is normal there. On 1.21.1 most mods accept it, but not all: see below.

**What moving the constructors breaks,** and has to be handled (all found while building the prototype):
- **Parts of Minecraft are missing.** Constructors can use the options, window, mouse, keyboard and resource manager
  today. In the new order those don't exist yet. GeckoLib asks for the resource manager, and silently does nothing
  without it, so mobs lose their models. It needs nothing else to exist, so it can be created before the constructors.
  Among 429 mod classes of the most used mods, GeckoLib was the only one that broke (measured). Dynamic FPS uses the
  window, but waits for it.
- **`NewRegistryEvent` has to be split.** NeoForge's code for it adds the registries, then collects datapack
  registries, then refuses any new ones. Fabric mods still create registries and declare datapack registries after
  step 2, so only the first part can move.
- **Fabric's errors get lost.** NeoForge collects the errors so far when it starts the constructors. Errors of Fabric
  mods now come later and have to be added.
- **Some constructors look for Fabric content.** Connector's own does: it gives every Fabric fluid a NeoForge fluid
  type. That has to run again after step 3.

**A dedicated server** works in the new order too, and has no options or window to miss. Server and client don't need
the same order (tested both ways).

### On-demand registration

When something needs a NeoForge object that isn't registered yet, the loader registers that mod, then continues:

```java
/** Makes sure the mod that owns {@code id}, and the mods it requires, have registered their content. (Simplified.) */
static void ensure(ResourceLocation id) {
    List<ModContainer> mods = withRequiredMods(id.getNamespace()); // in NeoForge's order
    for (Registry<?> registry : neoForgesOrder()) {                // blocks come before items, and so on
        for (ModContainer mod : mods) {
            if (!done.add(new Registration(mod, registry))) continue;
            withActiveContainer(mod, () -> mod.acceptEvent(new RegisterEvent(registry.key(), registry)));
        }
    }
}
```

This sends NeoForge's normal `RegisterEvent`s, but only to these mods. Step 4 skips what is in `done`. If one of these
mods asks for another mod while it registers, that mod catches up to the point where NeoForge would be.

**Why the whole mod, and not only what was asked for.** The prototype first registered only the one registry that was
needed. That broke in two ways (both seen in tests):
- **Content that uses other content without a lookup.** Oritech makes its items from its block objects. If the blocks
  aren't registered, that fails, and there is no lookup that could have registered them in time.
- **Half a mod is visible.** If the blocks are there and the items aren't, a block that is asked for its item remembers
  "air" forever. BCLib asks every block when it starts. Vanilla Backport's creative tab then crashed the server.

**Why the event, and not a hook in `DeferredRegister`.** Mods register in three ways, and a jar can use several
(measured, of 92 jars):

| How | Jars |
|---|---|
| `DeferredRegister` | 59 |
| Registrate, a library that Create and its addons use | 33 |
| Using `RegisterEvent` themselves | 23 |

All three react to `RegisterEvent`, so one mechanism covers them, including Create. The event and
`ModContainer.acceptEvent` exist in 1.20.4, 1.21.1, 1.21.11 and 26.4 (read; the event's constructor takes different
arguments in 26.4).

**Where it is called from:**
- `DeferredHolder.value()`, before it fails. Registrate's `RegistryEntry` extends `DeferredHolder`, so it is covered.
  *Creating* a `DeferredHolder` also looks the object up, but must not register anything.
- Minecraft's registry lookups, when nothing is found during step 3. In NeoForge 21.1 they all go through
  `containsKey`, to resolve aliases, so that is the only place to change.

`get` on blocks and items returns air instead of failing, so today these bugs are silent. A test mod that asked for
Create's wrench got air with Connector, and the wrench with the prototype.

These are small additions to existing methods, made at bake time. The classes are changed, not replaced, because mods
have mixins in them: Sable has one in `DeferredRegister`.

### When NeoForge needs Fabric content

| NeoForge code that runs | Is Fabric content there? |
|---|---|
| Constructors (step 1) | No. On normal NeoForge nothing modded is registered then either, so mods don't expect it |
| Registration in step 4 | Yes, all of it |
| Registration on demand, in step 3 | Only from Fabric mods that have already started |

A *reference* can wait: a `DeferredHolder` stores an ID and looks the object up when it is first used. A *value* can't,
because the code needs the object now. So:

| Needed | What the loader does |
|---|---|
| A reference | Nothing; it resolves later |
| A value from a NeoForge mod | Registers that mod's content now |
| A value from a Fabric mod that hasn't started | Starts that mod now |
| A value from a Fabric mod that is half started | Stops, and names both mods |

### Known gaps

- **Listing content.** A Fabric mod that loops over a registry in its entrypoint sees only what is registered so far.
  Fabric API's `RegistryEntryAddedCallback` does report NeoForge's later entries (read: Forgified Fabric API connects
  it to NeoForge's callback).
- **Other namespaces.** `ensure` finds the mod by the ID's namespace. Content that a mod registers under another name
  isn't found.
- **`ModifyRegistriesEvent`** now comes before Fabric mods add their own registries, so NeoForge mods don't see those
  in it.
- **Priorities.** NeoForge sends `RegisterEvent` to all mods for one priority, then the next. On demand, one mod gets
  all priorities at once, so a mod that registers late on purpose, to see others' content, sees less.
- **Numbers.** Mods that register on demand get other numbers for their blocks and items than in NeoForge's order, and
  a server can differ from its clients. That is fine: NeoForge sends the server's numbers when a player joins
  (tested).
- **Thread.** Registration normally runs on NeoForge's `modloading-sync-worker`; on demand it runs on the render thread.

## Baking

At bake time:
1. Find all mods, choose between [duplicates](#duplicate-mods), and turn each into one common form: classes, mixins,
   resources, startup steps.
2. Let Connector adapt the Fabric mods.
3. Apply all mixins and transformations, as Prebake does now.
4. Check the result and write a report: mixins that failed, missing classes, duplicates. Prebake does this now, see
   [below](#the-bake-report).

At launch, a small runtime loads the baked classes, answers `ModList` for NeoForge mods and `FabricLoader` for Fabric
mods, and runs the startup steps.

**Where Prebake is now:** on Fabric, its launcher already replaces Knot. On NeoForge, it takes over the class
transformations and, with the [list of mods](#the-list-of-mods), the search for jars inside mods. The rest of NeoForge's
loader still runs at every launch.

### The list of mods

The common form that every loader's mods are put in. **Built:** a NeoForge bake writes it (`client-mods.json`), one line
for each jar:

```
{"loader": "fabric", "jar": "mods/better-nether-21.0.11.jar", "file": ".cache/connector/better-nether-21.0.11_mapped_moj_1.21.1.jar",
 "mods": [{"id": "betternether", "version": "21.0.11"}], "start": {"main": ["org.betterx.betternether.BetterNether"], ...}}
```

| Entry | Meaning |
|---|---|
| `loader` | Whose mod it is |
| `jar` | Where it comes from, also inside another jar (`mods/a.jar!/META-INF/jarjar/b.jar`) |
| `file` | What the game loads, if that is an unpacked or converted copy |
| `mods` | IDs and versions. None for a library |
| `start` | The classes that start it: `@Mod` classes or entrypoints |
| `loaded` | `false` if the loader left it out, for example the NeoForge build of a mod that is used from Fabric |

The list itself knows no loader. Each has a small plugin that fills it in while baking, and gives its part back to the
loader at launch:

| Plugin | At launch |
|---|---|
| NeoForge | Opens the unpacked copies, instead of reading all jars inside mods to choose between them |
| Fabric | Tells Connector which jars have Fabric mods, so it doesn't open the others. Only this plugin knows Connector |

Time before Minecraft starts, in baked launches without and with the list (measured, medians):

| | Without | With | In total |
|---|---|---|---|
| Create pack, 103 jars (5 launches each) | 6.1 s | 4.3 s | Title screen 1.5 s earlier |
| The same on four cores (3 each) | 6.0 s | 4.9 s | 1.2 s earlier |
| Dedicated server, 93 jars (4 each) | 4.8 s | 3.2 s | World starts loading 1.1 s earlier |

The game is the same: equal registries, block items, listeners and network messages, also with a world, and with
Fabric builds in place of NeoForge mods that are inside other jars. The copies take 134 MB on disk.

`start` isn't used yet: NeoForge and Connector still start the mods themselves.

### Connecting the modules

NeoForge makes a Java module of every jar, and Java works out which can see each other. Mods are automatic modules, which
see all others, so there is nothing to work out. But Java 21 checks it for every combination of three modules: 1.03 s for
the 270 of the Create pack (measured, one launch). **Built:** in a baked launch, Prebake patches the two loops in
`java.lang.module.Resolver`, so that Java leaves out automatic modules that already see everything, and compares the
packages of all modules once instead of once per module. That makes it 0.09 s. Java 25 has
the first part built in, and the rest made no difference there, so Prebake only patches older versions.

| Minecraft starts after | Before | After | Title screen |
|---|---|---|---|
| Create pack, 103 jars (7 launches each) | 4.2 s | 3.8 s | 0.9 s earlier |
| The same on four cores (3 each) | 4.6 s | 3.7 s | 0.6 s earlier |
| Dedicated server, 93 jars (3 each) | 3.2 s | 2.9 s | |

That is less than the 0.9 s of the step itself, probably because Java's collections get fast in that loop, and what comes
after it now starts with them cold. The result is the same: all 110,162 connections between modules are equal, and so is a
loaded world.

**What is left of the 3.8 s:** Connector takes about 0.7 s, which the
[original Fabric Loader](#the-original-fabric-loader-as-a-guest) saves, and opening the jars in the mods folder 0.25 s
(measured, one profile).

### The bake report

Prebake's NeoForge bake writes it ([what it has](../README.md#neoforge-experimental)). To check it, 31 mods that had to
be left out of the two Fabric test packs were each baked with their pack. For 29, the report names the cause:

| Cause | Mods |
|---|---|
| Mixins that fail | 10 |
| Needs another version of a mod, or one that isn't there | 8 |
| Uses classes or methods that the NeoForge edition of a mod doesn't have | 8 |
| Connector can't convert the jar | 3 |
| Not in the report | 2: one fails because of the startup order, one because of an annotation in its test code |

It also found problems in mods that load without any error. The worst: **Corn Delight stops the game when corn grows**,
because NeoForge changed `CropBlock.getGrowthSpeed`. Applied Create and Aether's Delight, both for NeoForge, call
methods that Create and Farmer's Delight no longer have (read in the code, not tried in the game).

No mixin that takes its class with it fails in the 95 Fabric-only mods that load.

### Fabric mixins on NeoForge's Minecraft

The startup order doesn't help here: a mixin fails when NeoForge changed the code it points at. Connector compares the
original and the changed method and moves the mixin to the matching place (read). Baking can add:
- **An exact list** of mixins that failed, because all of them are applied.
- **Leaving out one mixin** instead of the whole mod, if the player chooses to.
- **Merging the other way** (untested, hard): apply Fabric mixins to the original Minecraft code, where they always fit,
  then merge NeoForge's changes in, like a Git merge. Only worth trying if the list shows many failures.

## Startup API for mods

A small library that Fabric and NeoForge mods can both use, not a third mod format. A mod says **what its code needs**,
and the loader runs it as early as that allows:

```java
@Needs(NOTHING)                                  // read files, build tables
@Needs(REGISTRIES)                               // all mods' blocks and items exist
@Needs(WINDOW)                                   // OpenGL is ready
@Needs(value = REGISTRIES, after = "create")     // after another mod's same step
@Needs(point = "create:trains_ready")            // after a point that another mod announces

@BeforeCheckpoint                                // close files and connections
@AfterRestore                                    // open them again
@Requires("create")                              // remove this method when the mod isn't there
```

- **Needs, not times.** A name like `BEFORE_LWJGL` goes out of date (26.4 creates its window with SDL instead of GLFW)
  and can't be kept on plain NeoForge 1.21.1, which starts mods after the window. Without this loader, the library runs
  the code later: slower, but correct.
- **Few needs**, five or six. Every one has to be supported forever.
- **Last resort:** `@AfterMethod("com.simibubi.create.Create::init")` runs once after another mod's method, on the same
  thread, and the bake checks that the method exists. It depends on private code: the Fabric port of Create has the
  same mod ID but different class and method names.
- The bake reads the annotations, so they cost nothing at launch. It can also warn when a `NOTHING` method leads to
  window code, as the CRaC prototype's search does.

An own mod format could follow later. It would be the same annotations without the Fabric or NeoForge parts.

## Checkpoint (CRaC)

Optional, and only on Linux with a JDK that supports it. The prototypes are on the `crac-client-experiment` branch. On
the 94-mod pack, the title screen came after about 15 s instead of 26 s on a headless machine, and 18.5 s instead of
35.3 s on a GTX 1080.

In this design the checkpoint is step 6, after both kinds of mods have loaded and before the window. The branch's README
lists what is unsolved. Two parts belong to this loader:
- **Is the checkpoint still valid?** The loader knows the mods, configs and launch arguments, so it can compare them.
- **Mods close their own files,** with `@BeforeCheckpoint`, instead of workarounds for each mod.

Whether Fabric mods survive a checkpoint under Connector is untested. The pack has Connector but no Fabric-only mods.

## Duplicate mods

Many libraries have a build for each loader with the same class names, and only one can be loaded. The default is the
build for the base loader:

```toml
# config/loader_mixer.toml
[prefer]
default      = "neoforge"
cloth_config = "fabric"
```

`-Dloader_mixer.prefer=fabric` and `-Dloader_mixer.prefer.cloth_config=fabric` override the file. A change needs a new
bake, which Prebake notices by itself. **The [prototype](prototype/README.md#mods-installed-for-both-loaders) has this
setting.** Connector alone always takes the NeoForge build.

**The Fabric build often can't load yet.** It was written for the original Minecraft, so it has the same problem as any
Fabric mod with mixins (measured with Connector 2.0.0-beta.17):

| Library | Fabric build under Connector |
|---|---|
| Cloth Config, CodecUI, KumaAPI | Work |
| GeckoLib, Balm, Architectury, Farmer's Delight | A mixin doesn't fit |
| Moonlight | Connector can't convert it |

So `neoforge` is the right default, and the choice mostly helps with mods that have few mixins.

Classes in five libraries for 1.21.1 (measured):

| Library | In both builds | Only in the Fabric build |
|---|---|---|
| Cloth Config 15.0.166 | 623 | 3 |
| GeckoLib 4.9.6 | 260 | 23 |
| Moonlight 3.9.6 | 848 | 85 |
| Architectury 13.0.12 | 286 | 128 |
| Balm 21.0.68 | 453 | 142 |

Most of the Fabric-only classes are internal, but not all: `GeckoLibEventsFabric` is for mods to use. So:
1. The loader finds duplicates by mod ID, treating `-` and `_` as the same (`cloth_config` and `cloth-config`), also in
   jars inside other jars.
2. It takes the player's choice, or the base loader's build.
3. NeoForge and Connector check that its version suits every mod that needs it.
4. The bake report lists the duplicates, and warns when a mod uses a class that only the other build has.

For mods with blocks or items, changing the choice can remove content from existing worlds. The loader has to warn
first. The prototype only says so in the config file.

## Bridges between the APIs

Where both loaders have the same idea, such as item storage, each side should see the other's. Most of this exists:

| Shared idea | Bridge |
|---|---|
| Items and fluids | Forgified Fabric API, both ways |
| Energy | [Connector Extras](https://modrinth.com/mod/connector-extras), both ways |
| Recipe viewers, config screens | Connector Extras |

On 1.21.1 the item bridge can't be exact (read). Fabric moves items in transactions that can be undone, and NeoForge
has only a "simulate" option. The bridge simulates, then moves when the transaction ends, so two moves in one
transaction can both be promised the last slot. NeoForge 21.11 and 26.4 have transactions too.

## Other loaders

Each loader is a plugin that finds its mods, converts them to the [common form](#the-list-of-mods), provides its API and
lists its startup steps. Plugins connect to the core, not to each other.

There are two kinds of loaders, each with an interface in Prebake (`prebake.modlist`):

| | `BaseLoader` | `GuestLoader` |
|---|---|---|
| How many | Exactly one | Any number |
| Which | NeoForge, later maybe Forge | Fabric, later maybe Quilt |
| While baking | Says which files make a jar one of its mods | Makes its mods fit the base's game, and checks them |
| At launch | Loads the guests' jars, and says which mods it has | Reads its mods, answers their questions, starts them |

**Why only one base.** Forge and NeoForge both rewrite hundreds of Minecraft's classes, in different ways. Fabric and
Quilt leave Minecraft almost alone, so they can sit on top.

### The original Fabric Loader as a guest

**Built, as an experiment:** the unmodified Fabric Loader 0.20.1 runs in NeoForge's game, instead of Connector's copy of
version 0.19.3. Its own class loader, Knot, is left out: two class loaders would mean two copies of Minecraft, which
can't share blocks. What's left is used as it is: reading mods, checking what they need, `FabricLoader`, entrypoints.

| | While baking | In a baked launch |
|---|---|---|
| Connector's loader part | Finds and converts the Fabric mods | Not there |
| Connector's part in the game | Its changes to Minecraft are baked | Still there. It also still says *when* Fabric's mods start |
| Converted mods | Written as NeoForge mods, with a `neoforge.mods.toml` | Loaded by NeoForge like any other mod |
| The original Fabric Loader | Tries to load the mods. If it can't, the bake leaves it out | Knows NeoForge's mods as well, and starts Fabric's |

So Connector is only a tool for the bake, plus its changes to the game. This is what makes other guests possible: a Quilt
plugin would bring its own loader in the same way.

**Results** (20 December 2026, against the same bake with Connector's loader):

| Test | Result |
|---|---|
| Create pack, 103 jars | Same content, loads a world. Minecraft starts after 3.1 s instead of 3.9 s, and the title screen comes 0.8 s earlier (4 launches each) |
| Fabric-only content mods, 172 jars | Same content, loads a world |
| Fabric-only add-ons, 77 jars | Same content, loads a world |
| BetterEnd with Vanilla Backport ([issue 1957](#startup-order)) | Works, with registration on demand |
| Dedicated server, 93 jars | Same content, and a client can join |

What is different:
- **Mods keep their real IDs.** Connector changes `numismatic-overhaul` to `numismatic_overhaul`. Mythic Metals has three
  recipes with the wrong ID in their condition: Fabric skips them, and so does the original loader, but with Connector
  they are tried and fail.
- **Mods can get the game object** (`getGameInstance`), which Connector's copy refuses.
- **The first error stops the game** and names the mod. With Connector it runs on, and ends with another error.
- **It is stricter.** The original loader checks what every mod needs, which is how the check during the bake found that
  mods have other IDs on each loader (`cloth_config` and `cloth-config2`). It uses Connector's list of those,
  `globalModAliases` in `config/connector.json`.
- The numbers of blocks and items differ, because the mods start in another order. That is fine, see
  [known gaps](#known-gaps).

**Still Connector's:** converting the mods, its changes to Minecraft, and the moment at which Fabric's mods start. So far
it only works in baked launches, on NeoForge 21.1.

To try it, with the [prototype](prototype/README.md) in the pack:

```bash
java -javaagent:prebake.jar=bake -Dprebake.fabricLoader=fabric-loader-0.20.1.jar ...
```

`-Dprebake.guests=false` starts the same bake with Connector's loader instead.

### Quilt

Quilt replaces Fabric instead of adding to it: 60 classes of Quilt Loader 0.30.2 have the same names as classes in
Fabric Loader 0.19.3 (measured). So only one of the two can be there, and Quilt's would have to start Fabric's mods too.

What a Quilt plugin would need (untested):

| Job | Fabric | Quilt |
|---|---|---|
| Find mods | `fabric.mod.json` | `quilt.mod.json` |
| Convert them | Connector | Probably the same |
| Provide the API | `FabricLoader`, Forgified Fabric API | `QuiltLoader`, and a port of Quilt's own library |
| Start them | `main`, `client` | `init`, `client_init` |

### Which are worth it

Mods that each loader would add (measured, Modrinth, 19 December 2026):

| Minecraft | NeoForge + Fabric | Forge adds | Quilt adds |
|---|---|---|---|
| 1.20.1 | 20,647 | 15,354 | 141 |
| 1.21.1 | 34,394 | 359 | 14 |
| 26.2 | 16,211 | 42 | 1 |

So only NeoForge and Fabric are planned. Forge would matter for 1.20.1, as the base instead of NeoForge.

## Minecraft versions

| Part | Work for each version |
|---|---|
| Startup order, on-demand registration, `@Needs`, duplicates | Little |
| Finding the window and the mod loading | Little: the CRaC prototype searches the code instead of using names. That worked on 1.20.4, 1.21.1, 1.21.11 and 26.4.1, though only 1.21.1 was run |
| Replacing NeoForge's loader | One adapter up to 1.21.1 (ModLauncher), one for 1.21.11 and later (read: ModLauncher is gone) |
| Splitting the resource reload for CRaC | Redone |
| NeoForge's API | None. Of what the pack uses, 78% is unchanged in 1.21.11 and 56% in 26.4.1 (measured), which an own copy would have to follow |
| Adapting Fabric mods | Connector's: 1.20.1, 1.21.1, 26.1.2 and 26.2 so far |

Order: 1.21.1 first, then the newest 26.x that Connector supports. From 26.1 on, both kinds of mods use the same names
for Minecraft's code, so renaming goes away.

Version-specific code stays in the adapters. When a search fails, the loader says so and starts the game the normal way.

## Plan

Each step leaves a working game, and the early ones decide whether the later ones are worth it.

| | Step | Done when |
|---|---|---|
| 1 | **Done.** Reproduce the BetterEnd and Vanilla Backport crash on 1.21.1 | It fails as in the issue |
| 2 | **Done.** New startup order and on-demand registration, as bake-time changes | That crash is gone, and the 103-jar test client starts with the same registry contents and no new errors |
| 3 | **Done.** Log every on-demand registration | We know how often real packs need it. Result: rarely, see [below](#how-often-it-matters) |
| 4 | **Done.** [Bake report](#the-bake-report): failed mixins, duplicates, missing classes | We know how many Fabric mixins fail in popular mods |
| 5 | **Started:** the [list of mods](#the-list-of-mods), and the [original Fabric Loader](#the-original-fabric-loader-as-a-guest) instead of Connector's. Replace NeoForge's loader at launch | Most of the 6.1 s before Minecraft starts is gone. 3.1 s are left |
| 6 | Checkpoint with Fabric mods, then `@Needs` and the checkpoint hooks | It works with one or two real mods |
| 7 | 26.x | The core is unchanged |

Steps 1 to 3 don't need a new loader: they could also be offered to Connector, where every player with both kinds of
mods would get them.

### How often it matters

Of the 1,500 most downloaded NeoForge 1.21.1 modpacks on Modrinth (measured, 19 December 2026):
- 657 include Connector.
- 335 of those have a Fabric-only mod, mostly small client mods, libraries and add-ons of Cobblemon.
- 106 have a Fabric-only mod that adds content.

In two test packs with 124 Fabric-only mods, five failed in today's order and not in the new one. Four of those then
worked. No mod that works today was lost. So on-demand registration is rarely needed, but the mods that need it can't be
used at all today. Published packs can't show this, because their authors have already left those mods out.

## Open questions

- Which other NeoForge mods don't tolerate being constructed early? The scan only follows direct calls, and the next
  version of any mod can change it. The bake should run the same scan and name the mods.
- Which other mods change the same code of NeoForge? ModernFix replaces the call that sends `RegisterEvent`, to show
  its progress. The prototype's first version failed on that; wrapping the call instead of replacing it works.
- **Licenses:** Prebake is Apache 2.0, like Fabric Loader and Forgified Fabric API. Connector, its adapter and
  Connector Extras are MIT. Code from these can be reused if their notices are kept. NeoForge and its loader are LGPL
  2.1: code copied from them stays under that license, so write the new runtime without copying it.
- Baked output contains Minecraft's code and can't be shared, so every player bakes for themselves, as with Prebake now.
- Who answers bug reports for mods of both kinds? A public list of incompatible mods, like
  [Quilt's](https://quiltmc.org/en/usage/incompatible-mods), would help from the start.

## Measurements

Made on 18 and 19 December 2026.

- **Test pack:** `scripts/packs/aeronautics-neoforge.txt`, 94 jars for NeoForge 21.1.268, including Connector and
  Forgified Fabric API. Counts "of 92 jars" leave those two out. Libraries bundled in a jar count as part of it, so a
  jar can be counted for a library it only carries. The *103-jar test client* is the same pack with BetterNether, BCLib,
  WorldWeaver, Trinkets, Bobby, Debugify, Mod Menu, Placeholder API and YetAnotherConfigLib.
- **API use:** references in the mods' class files, looked up in the original Minecraft classes and in NeoForge's. Use
  through reflection isn't seen.
- **API changes between versions:** of the NeoForge methods and fields the pack uses, those with the same class, name
  and types in 1.21.11 (1,641 of 2,115) and 26.4.1 (1,181 of 2,115).
- **Startup times:** from the log of one baked launch of the 103-jar client on a headless machine. About 7 s from
  ModLauncher's start to Minecraft's; at most 1 s for Fabric entrypoints; about 1.5 s for NeoForge constructors; about
  3 s for registration and configs.
- **Early use of Minecraft:** direct calls followed from the constructors of `@Mod` classes, in the 250 NeoForge mods
  that packs with Connector use most (2 larger than 60 MB left out) and the mods of the add-on pack. Code in lambdas and
  behind interfaces isn't followed.
- **Modpacks:** the mods each pack's latest 1.21.1 version lists on Modrinth, so mods from elsewhere are missing. Only
  Fabric-only mods that two or more packs use are counted. Which ones add content was judged by hand.
- **Mods on Modrinth:** search totals for each loader and version, counting each mod once. CurseForge isn't included.
