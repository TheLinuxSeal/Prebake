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

Then start that client. `crash-delight.txt` and `crash-rocks.txt` are two more sets of mods that fail without it. What the prototype does is in the log, on lines with `[loader-mixer]`:

```
on demand: vanillabackport -> minecraft:entity_type, 4 entries in 0 ms, because betterend wanted vanillabackport:creaking
```

| JVM argument | What it does |
|---|---|
| `-Dloader_mixer.off=true` | Today's order, for comparison |
| `-Dloader_mixer.dump=<file>` | Writes registries, event and reload listeners and keys to a file, to compare two launches |

`lookup-test/` is a small Fabric mod that asks for other mods' blocks and items while it starts, for example with
`-Dlookup_test.ids=item/create:wrench,block/create:shaft`. `-Dlookup_test.fail=true` makes it fail.

## How it works

| File | What it does |
|---|---|
| `Turns` | The order: what moves in front of Fabric's mods, and what stays in NeoForge's own start |
| `OnDemand` | Registers one mod's content for one registry when it is needed, and writes the log |
| `ProtoMod` | Writes the dump |
| `mixin/ConnectorLoaderMixin` | Calls `Turns` before and after Connector starts Fabric's mods |
| `mixin/CommonModLoaderMixin`, `GameDataMixin` | Let NeoForge's own start skip what is done |
| `mixin/MappedRegistryMixin`, `DeferredHolderMixin` | Notice lookups of content that isn't registered |
| `ClientSide`, `mixin/MinecraftMixin` | Create Minecraft's resource manager before NeoForge's mods need it |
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

Corn Delight and Ocean's Delight also need their version check turned off, because the two editions of Farmer's Delight
count versions differently.

**Mods that work either way** are unchanged: same registries, event listeners, reload listeners, keys and warnings.

| Pack | Jars | Registered | On-demand registrations |
|---|---|---|---|
| The Create pack | 103 | 28,907 | 0 |
| The same with Fabric-only content mods | 172 | 36,874 | 0 |
| Fabric-only add-ons of Cobblemon, Farmer's Delight and others | 74 | 20,153 | 0 |

The jars don't include the prototype. Both Fabric packs also load a world in both orders, with the same warnings.

124 Fabric-only mods were tried. In these packs, 95 of them load a world in the new order, against 91 in today's. The
others were left out, mostly for versions that don't fit or mixins that don't work under Connector. Five of those were
tried again on their own, and failed in both orders.

- **The first version broke GeckoLib without any error.** GeckoLib's constructor asks for Minecraft's resource manager,
  and does nothing if there is none. Mobs would have had no models. The prototype now creates it before the
  constructors. The dump lists listeners and keys since then, because comparing registries didn't show this.
- On demand, Create's 699 items took 0.27 s, including its 643 blocks and 8 fluids, which the items needed.
- The start takes as long as before (about 41 s for the Create pack). This is about correctness, not speed.
- BetterEnd with Vanilla Backport also starts when baked by Prebake (tested with the first version).

## Not tested

- A dedicated server, and joining one.
- More than a short look at a loaded world: no building, crafting or world generation.
- A NeoForge mod that needs Fabric content while it registers on demand. The design starts that Fabric mod first; the
  prototype only logs the lookup.
