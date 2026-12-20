# Startup order prototype

A NeoForge 21.1 mod that tries steps 1 to 4 of the [design's startup order](../README.md#startup-order) on top of
Sinytra Connector: NeoForge's mods are constructed before Fabric's start, and their content is registered on demand.
**It is an experiment, not something to play with.**

## Try it

```bash
# The pair of mods from Connector issue 1957, which crashes without the prototype
scripts/setup-neoforge.sh client run/client-1957 loader_mixer/prototype/crash-1957.txt 21.1.268
loader_mixer/prototype/build.sh run/client-1957 run/client-1957/mods/loader-mixer-proto.jar
```

Then start that client. `crash-delight.txt` and `crash-rocks.txt` are two more sets of mods that fail without it. The
same jar works on a dedicated server. What the prototype does is in the log, on lines with `[loader-mixer]`:

```
on demand: vanillabackport, 160 entries, for betterend wanted minecraft:entity_type / vanillabackport:creaking
```

| JVM argument | What it does |
|---|---|
| `-Dloader_mixer.off=true` | Today's order, for comparison |
| `-Dloader_mixer.dump=<file>` | Writes what is registered to a file, to compare two launches. Leave out the `number` lines: they change at every launch |

### Mods installed for both loaders

At the first start, the prototype writes `config/loader_mixer.toml`, which says which build to use:

```toml
[prefer]
default = "neoforge"
# exceptions, by mod ID:
cloth_config = "fabric"
```

`-Dloader_mixer.prefer=...` and `-Dloader_mixer.prefer.<mod ID>=...` override the file. The log says what is used:

```
cloth_config: uses the Fabric build (cloth-config-fabric.jar), leaves out the NeoForge build (cloth-config-neoforge.jar)
```

- It also works when the NeoForge build is inside another mod's jar.
- With the default, NeoForge no longer stops at a screen saying that the Fabric jar "cannot be loaded".
- Fabric API is never replaced: Connector needs its own build of it.
- A jar for both loaders always runs as a NeoForge mod. A NeoForge jar with several mods is only left out if all of them
  have a Fabric build.
- A wrong value stops the game with a message, because the wrong build can remove content from worlds.
- **Many Fabric builds can't load under Connector** ([list](../README.md#duplicate-mods)).

`lookup-test/` is a small Fabric mod that asks for other mods' blocks and items while it starts, for example with
`-Dlookup_test.ids=item/create:wrench,block/create:shaft`. `-Dlookup_test.fail=true` makes it fail.

## How it works

| File | What it does |
|---|---|
| `Turns` | The order: what moves in front of Fabric's mods, and what stays in NeoForge's own start |
| `OnDemand` | Registers a mod and the mods it requires when its content is needed, and writes the log |
| `Guests` | Asks Prebake to start Fabric's mods, if it runs the [original Fabric Loader](../README.md#the-original-fabric-loader-as-a-guest) |
| `ProtoMod`, `Loaders` | Write the dump: what is registered, and what both loaders say about the mods |
| `choice/Setting`, `choice/Jar`, `choice/Choice` | The setting, the mods in the `mods` folder, and what to leave out |
| `choice/ChoiceLocator` | Runs before NeoForge looks for mods, and takes the jars that are left out |
| `choice/PlaceholderReader` | Leaves out NeoForge mods inside other jars, with Connector's own mark for such mods |
| `mixin/ConnectorLoaderMixin` | Calls `Turns` before and after Fabric's mods start, and `Guests` in place of Connector's start |
| `mixin/CommonModLoaderMixin`, `GameDataMixin` | Let NeoForge's own start skip what is done |
| `mixin/MappedRegistryMixin`, `DeferredHolderMixin` | Notice lookups of content that isn't registered |
| `ClientSide`, `mixin/MinecraftMixin` (client only) | Create Minecraft's resource manager before NeoForge's mods need it |
| `mixin/*Access` | Open up methods of NeoForge and Connector that are not public |

## Results (19 December 2026)

NeoForge 21.1.268, Connector 2.0.0-beta.17, Java 21, on a headless machine. "Off" is today's order.

**Mods that only work in the new order:**

| Mods | Off | On |
|---|---|---|
| BetterEnd 21.0.11 (Fabric) with Vanilla Backport 1.1.4.3 | Crashes | Loads a world |
| Christmas Delight, Corn Delight, Ocean's Delight (Fabric) with Farmer's Delight | Fail: its effects aren't registered yet | Load a world |
| This Rocks! (Fabric) with MidnightLib | Fails: NeoForge's mod list doesn't exist yet | Loads a world |
| Spanish Delight (Fabric) with Farmer's Delight | Fails, as above | Starts, but can't load a world: it uses a tag that only the Fabric edition of Farmer's Delight has |

They load, but not everything in them works: Corn Delight stops the game when corn grows, because NeoForge changed the
method for it. The [bake report](../README.md#the-bake-report) found that.

Corn Delight and Ocean's Delight also need their version check turned off, because the two editions of Farmer's Delight
count versions differently.

**Mods that work either way** are unchanged: same registries, block items, event listeners, network messages, reload
listeners, keys and warnings.

| Pack | Jars | Registered | Mods registered on demand |
|---|---|---|---|
| The Create pack | 103 | 28,907 | 0 |
| The same with Fabric-only content mods | 172 | 36,874 | 0 |
| Fabric-only add-ons of Cobblemon, Farmer's Delight and others | 74 | 20,153 | 0 |
| A dedicated server, mostly Create | 93 | 27,514 | 0 |

The jars don't include the prototype. Both Fabric packs also load a world in both orders, with the same warnings.

**Server and client.** Both of these joined, and got items of the mods:

| Server | New order on | Result |
|---|---|---|
| 79 jars, with all rescued mods except Spanish Delight | Both sides | The items are right, although 2,413 of them had different numbers on the two sides |
| The 93 jars without NeoVelocity, which only lets players in through a proxy | Both sides, only the server, only the client | Works in all three cases, with the same warnings |

In today's order, the first server stops with three different errors. Two mods had to be left out of it. Daycare+ 1.5.1
makes Cobblemon fail on a dedicated server, in both orders. LumyMon adds a data pack when Vanilla Backport is there, and
that pack needs a newer Minecraft.

124 Fabric-only mods were tried. In these packs, 95 of them load a world in the new order, against 91 in today's. The
others were left out, mostly for versions that don't fit or mixins that don't work under Connector. Five of those were
tried again on their own, and failed in both orders.

- **The first version broke GeckoLib without any error.** GeckoLib's constructor asks for Minecraft's resource manager,
  and does nothing if there is none. Mobs would have had no models. The prototype now creates it before the
  constructors. The dump lists listeners and keys since then, because comparing registries didn't show this.
- **The first on-demand rule was too simple.** It registered only the registry that was asked for. Oritech's items then
  failed, because they need its blocks, and Vanilla Backport's blocks kept "air" as their item, which crashed the
  server. Now a mod registers completely, with the mods it requires ([why](../README.md#on-demand-registration)).
- Create, Railways, ComputerCraft and Create Deco registered 5,267 entries on demand in 1 s, and the result is the same
  as without. They register these entries at every launch, so this only moves the work.
- **The choice between builds** was tried with the Create pack (Cloth Config, KumaAPI and CodecUI from Fabric, the last
  two in place of copies inside Balm and Moonlight), with a world, and with CodecUI on the dedicated server. The same is
  registered as before. Looking through 103 jars takes about 0.2 to 0.3 s.
- The start takes as long as before (about 41 s for the Create pack). This is about correctness, not speed.
- BetterEnd with Vanilla Backport also starts when baked by Prebake (tested with the first version).

## Not tested

- More than one player on a server, or a server behind a proxy.
- More than a short look at a loaded world: no building, crafting or world generation.
- A NeoForge mod that needs Fabric content while it registers on demand. The design starts that Fabric mod first; the
  prototype only logs the lookup.
- What happens after an error in a NeoForge constructor. The prototype still starts Fabric's mods, which adds misleading
  errors. A loader should stop there.
