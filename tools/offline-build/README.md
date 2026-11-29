# Offline build and link check

The released jar was built where Mojang's and Fabric's servers could not be reached, so there was no Minecraft
jar and no Gradle/Loom. These tools made that possible and checked the result. Use Gradle for normal development.

1. `SurfaceScan <outDir> <jar...>` reads the Distant Horizons, Big Globe, Xaero's World Map and Minimap and Mod Menu
   jars (`$WORK/libs`) and other mods built for the same Minecraft version, read only for their references
   (`$WORK/refs`: for 1.3.0 SeedGen, Sodium, Sodium Extra, Lithium, C2ME, Noisium, ScalableLux, ImmediatelyFast and
   Cloth Config), with the jars nested in them, and records every class and member they define, and every member of
   other classes they reference. Those mods were compiled against the real Minecraft 26.1.2, so their references
   describe Minecraft's API.
2. `StubGen <outDir> hierarchy.txt <prefixes> <jar...>` turns the referenced Minecraft and library members into
   compile-only stub classes. `hierarchy.txt` adds the class hierarchy, generic arities and the few members that
   only SeedGenGlobe uses; an interface marked `functional` gets abstract methods so that lambdas compile
   (`Button.OnPress`), every other stub interface method is a default method. `make-stubs.sh` compiles the three tools and regenerates the stubs into
   `$WORK/stubgen/out` with the prefixes the release used (after a change to `hierarchy.txt`, for example).
   Stub methods have erased signatures and constants are not stubbed (javac inlines them), so SeedGenGlobe casts
   what generic Minecraft methods return and spells out a few flag values.
3. `build-offline.sh` (project root) compiles SeedGenGlobe with javac 25 against the real Distant Horizons,
   Big Globe and Xaero's World Map and Minimap jars (Xaero's library comes nested in them), the Fabric API modules
   nested in Distant Horizons, Brigadier built from its public source, the hand-written stubs in `stubs/` (including
   MixinExtras' `@WrapOperation`, which ships with Fabric Loader) and `src/vertigoStubs/`, and the generated stubs.
4. `LinkCheck <mod.jar> <surfaceDir> <jar...>` then checks every class, field and method SeedGenGlobe's bytecode
   uses outside its own code: that it exists in Distant Horizons, Big Globe or Fabric API, or is referenced the
   same way (same owner, descriptor and invoke kind) by those mods' bytecode; that every mixin `@Shadow` and
   `@Inject` target exists in the target jar; and that every MixinExtras `@WrapOperation` target method exists and
   contains the wrapped call (at the given ordinal), with a handler that takes the call's receiver, arguments and an
   `Operation` and returns what the call returns. Mixins into Minecraft classes (which are not available) are
   checked against the methods other mods call: an `@Inject` target nothing else calls is listed as unverified.
   Members nothing else references are listed as unverified for a manual look (for 1.1.0: four Vertigo API members, checked against Vertigo's source, `LevelChunk.getMaxY()`, which
   Minecraft declares on `LevelHeightAccessor`, and the standard Fabric and Mixin entrypoint interfaces).

Paths in the scripts default to the layout of that build machine (`WORK=/home/claude/work`); set `WORK`, `JAVAC`
and `JAR` to use them elsewhere.

For 1.1.0 the result was: 983 references resolved, 8 unverified (above), 0 errors. For 1.2.0, which also reads a
few of Distant Horizons' internal thread pool and config classes for its diagnostics (all of them resolved against
the real Distant Horizons jar): 1396 resolved, the same 8 unverified, 0 errors. For 1.3.0, against Distant Horizons
3.0.3-b with the atlasfix patch and the reference mods above: 1600 resolved, 14 unverified, 0 errors. The unverified
ones are `LevelChunk.getMaxY()` and the three entrypoint interfaces from above, and ten `StructureManager` methods
the structure guard injects into that no other mod calls (all `require = 0`, so a method missing in 26.1.2 only
leaves that one injection out; the one a swamp hut's cat uses, `getStructureWithPieceAt(BlockPos, TagKey)`, is
verified). `GlobeMixinPlugin`'s requirement checks also pass for every Distant Horizons and Xaero mixin against
those jars.

Since 1.3.1 the link check also follows members a class inherits (javac writes `this.getY()` in a subclass of a
Minecraft widget as a reference to the subclass) up to the first class outside the jar that defines the subclass, in
SeedGenGlobe and in the scanned mods alike, so a member SeedGenGlobe's settings list or sliders inherit from Minecraft
is verified when another mod's subclass uses it the same way. For 1.3.1, with the Vertigo jar passed as well: 1709 resolved
(59 of them inherited through SeedGenGlobe's own subclasses), the same 14 unverified as 1.3.0, 0 errors. For 1.3.2,
which also reads Distant Horizons' internal server world, level and repository classes to find its LOD databases and
whether their connections are closed (all resolved against the real Distant Horizons jar): 1813 resolved (60
inherited), the same 14 unverified, 0 errors. `hierarchy.txt` gained `ConfirmScreen`, fastutil's `BooleanConsumer`
(functional) and `IntegratedServer` for it. `tools/SettingsTable.java` prints the README's settings tables from the option list.

Up to 1.4.0, `LinkCheck` counted a member it did not find in a Distant Horizons, Big Globe or Fabric API class as
found once the search reached `java.lang.Object` (any name and descriptor), so a missing member of those jars was
never reported. Since 1.5.0 a JDK class only has the members reflection finds in it, its superclasses and its
interfaces (constructors: its own, by descriptor).

## PortCheck: does a built jar link on another Minecraft version?

`java PortCheck.java [--quiet] <mod.jar> <jar...>` (JDK 25 or newer runs the single source file directly) checks a
built jar against the real jars of one environment: the Minecraft jar of that version, its libraries (the ones its
launcher profile lists), Fabric Loader and Mixin, and the mods. Nothing is taken on trust from other mods' references:
every class, field and method SeedGenGlobe's bytecode uses outside its own classes must exist there or in the running
JDK, found the way the JVM resolves it (class, superclasses, then interfaces), static or not as the instruction
expects, a class or an interface as the instruction expects, and not private. Mixins are checked against their real
targets: target classes, `@Shadow` fields and methods, `@Inject` methods (and that the handler takes the target's
parameters and the callback), `@At("INVOKE")` calls, and MixinExtras `@WrapOperation` calls and handlers. Last, the
requirement strings of `GlobeMixinPlugin` are read from its constant pool and checked against the same jars, which
shows which mixins the plugin would leave out there. Members looked up by name at runtime (`ClientScreens`'s method
handles, for example) are not seen and need a manual look with `javap`.

For 1.6.0 (14,110 references and mixin points per run; Minecraft 26.3's launcher profile has no Fabric Loader, so
its run uses Fabric Loader 0.20.1 with the same Mixin and ASM libraries Fabric's 26.3 profile lists):

| Environment | Missing or wrong | Plugin requirements |
|---|---|---|
| Minecraft 26.1.2, Fabric API 0.155.3, Mod Menu 18.0.2, Distant Horizons 3.0.3-b atlasfix, Big Globe 6.5.2-MC26.1.2, Xaero's World Map 1.47.2 / Minimap 26.6.2, Vertigo 1.2.7-MC26.1.2 | 7 (structure guard selectors, below) | 54 of 54 met |
| Minecraft 26.2, Fabric API 0.161.0+26.2, Mod Menu 20.0.3, Distant Horizons 3.0.3-b atlasfix (its API, as no 3.0.x exists for 26.2), Big Globe 6.5.2-MC26.2, Xaero's World Map 1.47.1 / Minimap 26.6.1 for 26.2, Vertigo 1.2.7-MC26.2 | 7 (the same) | 54 of 54 met |
| The same with Distant Horizons 3.3.3-26.2 | 12 | 51 of 54: `NetworkRequestQueueMixin`, `SharedApiMixin` and `ClientBlockStateColorCacheMixin` are left out, which covers the three mixin findings; the other two are `Config.Server.Experimental` (read in a `catch (LinkageError)`) and `DhSectionPos.ICancelablePrimitiveLongConsumer` (only reached through the left-out queue mixin) |
| Minecraft 26.3, Fabric API 0.166.2+26.3, Mod Menu 21.0.1, Distant Horizons 3.0.3-b atlasfix (its API, as no 3.0.x exists for 26.3), Big Globe 6.5.2-MC26.3, Xaero's World Map 1.47.2 / Minimap 26.6.2 for 26.3, Vertigo 1.2.7-MC26.3 | 5 (structure guard selectors) | 54 of 54 met |
| The same with Distant Horizons 3.3.4-26.3 | 10 | 51 of 54, the same three mixins and two classes as with 3.3.3 |

The findings in every environment are `@Inject` selectors of the structure guard (`StructureManagerCaptureMixin`, all
`require = 0`) for methods only the other Minecraft version has: 26.3 replaced `startsForStructure(ChunkPos, ...)`,
`startsForStructure(SectionPos, ...)` and `getStructureWithPieceAt(BlockPos, Structure)` with overloads that take ints,
removed `hasAnyStructureAt` and added int overloads of `structureHasPieceAt` and `getAllStructuresAt` and
`getStructureAt(BlockPos, HolderSet)`. The guard lists both versions' methods, so on 26.1.2 and 26.2 the six 26.3
ones are missing and on 26.3 the four older ones; `getStructureWithPieceAt(BlockPos, ResourceKey)` exists on none of
them (as since 1.4.0). Mixin leaves out a selector that matches nothing and applies the others.

New in 1.6.0 and looked up by name, so checked with `javap` instead: `BiomeLookup` (26.1/26.2 `BiomeSource.getNoiseBiome`
with a climate sampler, 26.3 `BiomeSource.createUncachedResolver` and `BiomeResolver.getNoiseBiome(int, int, int)`)
and `Features` (the `minecraft:worldgen/configured_feature` and `minecraft:worldgen/feature` registries,
`ConfiguredFeature.feature()` and `config()` up to 26.2, Big Globe's `FeatureAdapter.config()` on 26.3).

For 1.5.0 (13,945 references and mixin points per run, Big Globe 6.4.0) the same environments up to 26.2 had 1, 1 and
6 findings: the `ResourceKey` selector and the five Distant Horizons 3.3.3 ones.
