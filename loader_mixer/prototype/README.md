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

Then start that client. What the prototype does is in the log, on lines with `[loader-mixer]`:

```
on demand: vanillabackport -> minecraft:entity_type, 4 entries in 0 ms, because betterend wanted vanillabackport:creaking
```

| JVM argument | What it does |
|---|---|
| `-Dloader_mixer.off=true` | Today's order, for comparison |
| `-Dloader_mixer.dump=<file>` | Writes everything registered to a file, to compare two launches |

`lookup-test/` is a small Fabric mod that asks for other mods' blocks and items while it starts, for example with
`-Dlookup_test.ids=item/create:wrench,block/create:shaft`. `-Dlookup_test.fail=true` makes it fail.

## How it works

| File | What it does |
|---|---|
| `Turns` | The order: what moves in front of Fabric's mods, and what stays in NeoForge's own start |
| `OnDemand` | Registers one mod's content for one registry when it is needed, and writes the log |
| `mixin/ConnectorLoaderMixin` | Calls `Turns` before and after Connector starts Fabric's mods |
| `mixin/CommonModLoaderMixin`, `GameDataMixin` | Let NeoForge's own start skip what is done |
| `mixin/MappedRegistryMixin`, `DeferredHolderMixin` | Notice lookups of content that isn't registered |
| `mixin/*Access` | Open up methods of NeoForge and Connector that are not public |

## Results (19 December 2026)

NeoForge 21.1.268, Connector 2.0.0-beta.17, Java 21, on a headless machine. "Off" is today's order.

| Test | Off | On |
|---|---|---|
| BetterEnd 21.0.11 with Vanilla Backport 1.1.4.3 | Crashes as in the issue | Starts, and loads a world |
| The same, baked by Prebake | not run | Starts, with the same registries |
| BetterEnd with Vanilla Backport 1.2.2, which avoids the problem | Starts | Same registries (8,523 entries), same warnings |
| The 103-jar pack | Starts, and loads a world | Same registries (28,907 entries in 155 registries), same warnings |
| A Fabric mod asks for 7 items and blocks of Create, AE2, Aether, Sophisticated Backpacks, Create Big Cannons and TFMG | Gets air for all 7 | Gets all 7 |
| A Fabric mod fails while it starts | Reported | Reported |

- **The 103-jar pack needed no on-demand registration.** For its eight Fabric mods, only the new order was tested.
- On demand, Create's 699 items took 0.27 s, including its 643 blocks and 8 fluids, which the items needed.
- The start took as long as before (about 41 s for the pack). This step is about correctness, not speed.

## Not tested

- A dedicated server, and joining one.
- More than a short look at a loaded world: no building, crafting or world generation.
- Other Fabric mods. Nearly all of the ones tried are BetterX mods or small client mods.
- A NeoForge mod that needs Fabric content while it registers on demand. The design starts that Fabric mod first; the
  prototype only logs the lookup.
