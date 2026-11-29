package dev.seedgenglobe.structures;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.jetbrains.annotations.Nullable;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.world.DifficultyInstance;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureSet.StructureSelectionEntry;

import builderb0y.bigglobe.chunkgen.BigGlobeScriptedChunkGenerator;
import builderb0y.bigglobe.chunkgen.QuadHolder.QuadColumn;
import builderb0y.bigglobe.columns.ScriptedColumn;
import builderb0y.bigglobe.columns.ScriptedColumn.ColumnUsage;
import builderb0y.bigglobe.columns.ScriptedColumn.ColumnValueInfo;
import builderb0y.bigglobe.columns.traits.WorldTraits.WorldTraitInfo;
import builderb0y.bigglobe.overriders.ColumnValueOverrider;
import builderb0y.bigglobe.overriders.Overrider.SortedOverriders;
import builderb0y.bigglobe.overriders.Overrider.SortedOverriders.FilteredSortingDependencyAnalyzer;
import builderb0y.bigglobe.structures.DelegatingStructure;
import builderb0y.bigglobe.structures.SizedStructure;
import builderb0y.bigglobe.structures.management.SmartStructurePlacement;
import builderb0y.bigglobe.structures.management.StructureLocator;
import builderb0y.bigglobe.structures.placement.ScriptedStructurePlacement;

import dev.seedgenglobe.GlobeConfig;
import dev.seedgenglobe.SeedGenGlobe;
import dev.seedgenglobe.structures.StructureIndex.Candidate;
import dev.seedgenglobe.structures.StructureIndex.Placement;
import dev.seedgenglobe.terrain.SectionSampler;

/**
 * Big Globe's structures for one server level's LODs: where they are ({@link StructureIndex}) and how they change
 * the terrain and what they place ({@link StructureFrame}, one per sampler).
 * <p>
 * Everything happens the way Big Globe's chunk generator does it, on the generator threads, with its LOD hints:
 * structure starts come from the structure sets' own placements and Big Globe's structure and collision overriders,
 * the terrain around them is shaped by its column value overriders, raw-generation scripts (obelisks, nether
 * pillars, ...) and then every structure piece are placed, all into the section being generated instead of into
 * chunks. With LOD hints, Big Globe itself leaves underground structures out (its {@code #bigglobe:underground}
 * tags), so their structure sets are not even looked at.
 * <p>
 * Structures need the world seed, so they exist on the server and in singleplayer only, not for LODs a multiplayer
 * client generates from what Big Globe syncs.
 */
public final class LodStructures {

	/**
	 * Structure sets are generated at the detail levels their size calls for: every set up to the configured detail,
	 * sets that may reach 192 blocks from their position (lakes, mega trees) two levels further, and sets that may
	 * reach 256 blocks (Big Globe's obelisks) at every level.
	 */
	static final int TIERS = 3;
	static final int LARGE_RADIUS = 192, GIANT_RADIUS = 256, LARGE_EXTRA_DETAIL = 2;
	private static final int DETAILED_FAILURES = 8;

	final ServerLevel level;
	final WorldGenLevel levelAccess;
	final BigGlobeScriptedChunkGenerator generator;
	final StructureLocator.Context locatorContext;
	final LodStructureLocator locator;
	/** For the sets of ocean monuments ({@link Placement#centred}): rules out chunks by their centre column's biomes. */
	final LodStructureLocator centredLocator;
	final SortedOverriders overriders;
	/**
	 * Per raw overrider (Big Globe's order): only keeps caves away from structures, so it is left out of quads whose
	 * hints do not carve (see {@link CaveOverriders}). All false with {@code fullStructurePrecompute} or
	 * {@code skipCaveOverriders} off.
	 */
	final boolean[] caveOnly;
	private final CaveOverriders.Result caveDecision;
	final Registry<Structure> structureRegistry;
	final StructureIndex index;
	final String name;
	final int levelMinY, levelMaxY;
	final long columnSeed;
	final int fullDetail;
	/**
	 * Before the overriders near a quad of columns run, compute every value any raw overrider reads, as Big Globe's
	 * chunk generator does for every quad (and SeedGenGlobe 1.3.0 for quads near structures). Off, only what the
	 * overriders of the structures near that quad read is computed (see {@link #precompute}).
	 */
	final boolean fullPrecompute;
	/** The values to compute before overriding, per combination of raw overriders (bit = overrider index). */
	private final ConcurrentHashMap<Long, Precompute> precomputes = new ConcurrentHashMap<>();
	final @Nullable DifficultyInstance difficulty;
	/** Biomes for structure pieces and the early biome check. */
	private final BiomeLookup biomes;
	private volatile @Nullable PalettedContainerFactory containers;

	final AtomicLong sections = new AtomicLong(), sectionsWithBlocks = new AtomicLong(), pieces = new AtomicLong(), placeNanos = new AtomicLong();
	final AtomicLong placementFailures = new AtomicLong();
	final AtomicLong overriddenQuads = new AtomicLong(), overrideNanos = new AtomicLong();
	/** Quads near structures that left out cave-only overriders (only those, for quads counted nowhere else). */
	final AtomicLong caveSkippedQuads = new AtomicLong(), caveOnlyQuads = new AtomicLong();
	private final AtomicInteger reported = new AtomicInteger();
	/** The generator is closing: scripts start failing as the server takes its registries away, which is not news. */
	private volatile boolean closing;

	private LodStructures(ServerLevel level, BigGlobeScriptedChunkGenerator generator, String name, List<Placement> placements) {
		this.level = level;
		this.levelAccess = level;
		this.generator = generator;
		this.name = name;
		this.levelMinY = level.getMinY();
		this.levelMaxY = level.getMinY() + level.getHeight();
		this.columnSeed = generator.columnSeed;
		this.locatorContext = new StructureLocator.Context(generator, generator.configuredColumnFactory(level, ColumnUsage.GENERIC.dhHints(0)), level);
		// the climate sampler Big Globe 6.5's context carries: RandomState.sampler() on 26.1 and 26.2, one made for the
		// context on 26.3 (which has no RandomState.sampler()); only a biome source that is not Big Globe's reads it
		this.biomes = new BiomeLookup(generator.biome_source(), this.locatorContext.climateSampler(), level.getChunkSource().randomState(), plains(level));
		GlobeConfig config = GlobeConfig.get();
		this.locator = new LodStructureLocator(generator.structureLocator(), this.biomes, false);
		this.centredLocator = config.earlyBiomeCheck ? new LodStructureLocator(generator.structureLocator(), this.biomes, true) : this.locator;
		this.overriders = generator.getOverriders();
		this.structureRegistry = StructureLocator.structureRegistry(level);
		this.fullDetail = config.structureDetail;
		this.fullPrecompute = config.fullStructurePrecompute;
		Holder<ColumnValueOverrider.Entry>[] raw = this.overriders.rawColumnValues.overriders();
		// with the full precompute every quad computes cave noise anyway, and stays exactly like Big Globe's chunks
		this.caveDecision = config.skipCaveOverriders && !this.fullPrecompute
			? CaveOverriders.find(generator, raw)
			: CaveOverriders.Result.none(raw.length, "");
		this.caveOnly = this.caveDecision.caveOnly();
		DifficultyInstance difficulty = null;
		try {
			difficulty = this.levelAccess.getCurrentDifficultyAt(new BlockPos(0, Math.max(this.levelMinY, 64), 0));
		}
		catch (RuntimeException | LinkageError error) {
			SeedGenGlobe.LOGGER.debug("SeedGenGlobe: no difficulty for structure mobs", error);
		}
		this.difficulty = difficulty;
		this.index = new StructureIndex(this, placements.toArray(new Placement[0]));
	}

	/**
	 * @return null when structures are turned off (in SeedGenGlobe's config or for the world) or Big Globe has none here
	 */
	public static @Nullable LodStructures create(ServerLevel level, BigGlobeScriptedChunkGenerator generator, String name) {
		if (!GlobeConfig.get().structures) return null;
		try {
			if (!generator.structuresEnabled) {
				SeedGenGlobe.LOGGER.info("SeedGenGlobe: structures are turned off for {}, so LODs have none either.", name);
				return null;
			}
			ChunkGeneratorStructureState state = level.getChunkSource().getGeneratorState();
			if (state == null) state = generator.structureState;
			if (state == null) {
				SeedGenGlobe.LOGGER.warn("SeedGenGlobe: {} has no structure state yet, so LODs get no structures.", name);
				return null;
			}
			TagKey<Structure> lodlessStructures = TagKey.create(Registries.STRUCTURE, Identifier.parse("bigglobe:underground"));
			TagKey<?> lodlessTypes = TagKey.create(Registries.STRUCTURE_TYPE, Identifier.parse("bigglobe:underground"));
			List<Placement> placements = new ArrayList<>();
			List<String> left = new ArrayList<>();
			for (Object element : state.possibleStructureSets()) {
				@SuppressWarnings("unchecked")
				Holder<StructureSet> set = (Holder<StructureSet>)(element);
				StructureSet value = (StructureSet)(set.value());
				String setName = setName(set);
				if (!(value.placement() instanceof SmartStructurePlacement)) {
					left.add(setName);
					continue;
				}
				int radius = 0;
				boolean visible = false;
				boolean script = value.placement() instanceof ScriptedStructurePlacement;
				// script placements choose their own positions and biomes; vanilla ones start structures in a chunk
				boolean centred = !script && !value.structures().isEmpty();
				for (Object selection : value.structures()) {
					@SuppressWarnings("unchecked")
					Holder<Structure> structure = (Holder<Structure>)(((StructureSelectionEntry)(selection)).structure());
					radius = Math.max(radius, radiusOf(structure));
					if (!lodless(structure, lodlessStructures, lodlessTypes)) visible = true;
					if (!LodStructureLocator.centredOnChunk(structure)) centred = false;
				}
				if (!visible) {
					left.add(setName);
					continue;
				}
				int tier = radius >= GIANT_RADIUS ? 2 : (radius >= LARGE_RADIUS ? 1 : 0);
				placements.add(new Placement(placements.size(), set, setName, radius, tier, script, centred));
			}
			if (placements.isEmpty()) {
				SeedGenGlobe.LOGGER.info("SeedGenGlobe: {} has no structures that show in LODs.", name);
				return null;
			}
			LodStructures structures = new LodStructures(level, generator, name, placements);
			SeedGenGlobe.LOGGER.info(
				"SeedGenGlobe: LODs of {} get {} structure sets up to detail {}, the {} large ones up to detail {} and the {} giant ones at every detail level{}",
				name,
				placements.size(),
				structures.fullDetail,
				structures.index.tiers[1].length,
				structures.fullDetail + LARGE_EXTRA_DETAIL,
				structures.index.tiers[2].length,
				left.isEmpty() ? "" : "; left out, as Big Globe does for LODs: " + String.join(", ", left)
			);
			String centred = structures.centredSets();
			if (!centred.isEmpty()) {
				SeedGenGlobe.LOGGER.info(
					"SeedGenGlobe: {} checks the centre column of a chunk for {}'s biomes before Minecraft looks at its surroundings{}",
					name,
					centred,
					structures.centredLocator == structures.locator ? " (off: earlyBiomeCheck=false)"
						: structures.columnBiomeList() ? " (from Big Globe's column biome list)"
						: " (reading the column top down: this biome source has no column biome list)"
				);
			}
			if (!structures.caveDecision.note().isEmpty()) {
				SeedGenGlobe.LOGGER.info("SeedGenGlobe: of Big Globe's cave-only structure overriders, {} {}", name, structures.caveDecision.note());
			}
			return structures;
		}
		catch (RuntimeException | LinkageError error) {
			SeedGenGlobe.LOGGER.error("SeedGenGlobe could not set up structures for {}; LODs get none.", name, error);
			return null;
		}
	}

	static String setName(Holder<StructureSet> set) {
		Object key = set.unwrapKey().orElse(null);
		return key instanceof ResourceKey<?> resourceKey ? resourceKey.identifier().toString() : String.valueOf(set);
	}

	static int radiusOf(Holder<Structure> structure) {
		try {
			return ((SizedStructure)(structure.value())).bigglobe_getMaxRadiusInBlocks();
		}
		catch (RuntimeException | LinkageError error) {
			return 128;
		}
	}

	/**
	 * Big Globe's "underground" structure overrider removes these whenever its hints say LOD. Like the overrider, this
	 * looks at the structure a delegating structure (Big Globe's wrappers around vanilla ones) ends up at.
	 */
	@SuppressWarnings({ "unchecked", "rawtypes" })
	static boolean lodless(Holder<Structure> structure, TagKey<Structure> structures, TagKey types) {
		try {
			for (int depth = 0; depth < 16 && structure.value() instanceof DelegatingStructure delegating; depth++) {
				structure = delegating.delegate();
			}
			if (structure.is(structures)) return true;
			return BuiltInRegistries.STRUCTURE_TYPE.wrapAsHolder(((Structure)(structure.value())).type()).is(types);
		}
		catch (RuntimeException | LinkageError error) {
			return false;
		}
	}

	/**
	 * The column values (and world traits) a set of raw column value overriders depends on, computed for a quad before
	 * those overriders change it. Big Globe computes the dependencies of all of its raw overriders before every quad,
	 * so that each overrider sees the values as they were before any of them ran. Near a structure only the overriders
	 * of the structures around it do anything, and what they read is all that has to be fixed beforehand. The rest
	 * (cave and chasm values, for example, which the default Fill underground mode never computes at all) is the
	 * likely bulk of 1.3.0's "structure terrain" time, which was as long as the terrain itself.
	 * <p>
	 * A value one of these overriders does not read, but which depends on a value it changes, is then computed after
	 * the change rather than before it, unlike in Big Globe's own chunks; {@code fullStructurePrecompute} restores the
	 * exact behaviour if that ever shows.
	 */
	record Precompute(ColumnValueInfo[] columns, WorldTraitInfo[] traits) {

		void apply(QuadColumn quad) {
			this.apply(quad.object00);
			this.apply(quad.object01);
			this.apply(quad.object10);
			this.apply(quad.object11);
		}

		private void apply(ScriptedColumn column) {
			for (ColumnValueInfo value : this.columns) value.preCompute(column);
			for (WorldTraitInfo trait : this.traits) trait.preCompute(column.worldTraits(), column);
		}
	}

	/** What to compute before the raw overriders whose indices are the set bits of {@code mask} run. */
	@SuppressWarnings({ "unchecked", "rawtypes" })
	Precompute precompute(long mask) {
		Precompute known = this.precomputes.get(mask);
		if (known != null) return known;
		Holder<ColumnValueOverrider.Entry>[] all = this.overriders.rawColumnValues.overriders();
		List<Holder<ColumnValueOverrider.Entry>> chosen = new ArrayList<>();
		for (int index = 0; index < all.length && index < 64; index++) {
			if ((mask & (1L << index)) != 0L) chosen.add(all[index]);
		}
		FilteredSortingDependencyAnalyzer dependencies = this.overriders.extractDependencies(chosen.toArray(new Holder[0]), this.generator);
		Precompute computed = new Precompute(dependencies.columnValueInfos(), dependencies.worldTraitInfos());
		Precompute raced = this.precomputes.putIfAbsent(mask, computed);
		return raced != null ? raced : computed;
	}

	/** Whether {@link #precompute} can describe every combination of this generator's raw overriders. */
	boolean filteredPrecompute() {
		return !this.fullPrecompute && this.overriders.rawColumnValues.overriders().length <= 64;
	}

	/** The raw overriders of a structure that still run where the hints do not carve: all but the cave-only ones. */
	int[] surfaceOverriders(int[] rawOverriders) {
		int kept = 0;
		for (int index : rawOverriders) {
			if (!this.caveOnly[index]) kept++;
		}
		if (kept == rawOverriders.length) return rawOverriders;
		int[] surface = new int[kept];
		kept = 0;
		for (int index : rawOverriders) {
			if (!this.caveOnly[index]) surface[kept++] = index;
		}
		return surface;
	}

	/** The structure sets whose chunks are checked by their centre column's biomes, for the log. */
	String centredSets() {
		List<String> names = new ArrayList<>();
		for (Placement placement : this.index.all) {
			if (placement.centred()) names.add(placement.name());
		}
		return String.join(", ", names);
	}

	/** Whether the biome source has Big Globe 6.5's list of the biomes a column can have, for the early biome check. */
	boolean columnBiomeList() {
		return this.biomes.scripted() != null && this.biomes.scripted().column_biomes != null;
	}

	/** The locator a structure set's placement reports to. */
	LodStructureLocator locatorFor(Placement placement) {
		return placement.centred() ? this.centredLocator : this.locator;
	}

	public StructureFrame newFrame(SectionSampler sampler) {
		return new StructureFrame(this, sampler);
	}

	/** Which structure sets a detail level gets: 0 = all of them, 1 = the large ones, 2 = the giant ones. */
	int tier(int detail) {
		if (detail <= this.fullDetail) return 0;
		return detail <= this.fullDetail + LARGE_EXTRA_DETAIL ? 1 : 2;
	}

	PalettedContainerFactory containers() {
		PalettedContainerFactory containers = this.containers;
		if (containers == null) {
			containers = this.containers = PalettedContainerFactory.create(this.level.registryAccess());
		}
		return containers;
	}

	@Nullable Holder<Biome> biomeAt(int quartX, int quartY, int quartZ) {
		return this.biomes.at(quartX, quartY, quartZ);
	}

	static @Nullable Holder<Biome> plains(ServerLevel level) {
		try {
			return level.registryAccess().lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS);
		}
		catch (RuntimeException exception) {
			return null;
		}
	}

	/** The generator closes: errors from here on come from the server going away and are not logged. */
	public void close() {
		this.closing = true;
		// the structure starts found so far hold their pieces, the level's structure templates and so on
		this.index.clear();
	}

	/** Logs once that an ordinary structure set turned out small enough to leave out of coarse LODs. */
	void logSizeDecision(String set, int starts, int span, int detail) {
		if (this.closing) return;
		SeedGenGlobe.LOGGER.info(
			"SeedGenGlobe [{}]: {} structures are small (the largest of the first {} is {} blocks wide), so LODs coarser than detail {} leave them out",
			this.name, set, starts, span, detail
		);
	}

	/** Structure lookup time by set, largest first, for the status page and the log when the generator closes. */
	public String lookupBreakdown(int limit) {
		List<Placement> sets = new ArrayList<>(List.of(this.index.all));
		sets.sort(Comparator.comparingLong((Placement placement) -> this.index.setNanos.get(placement.index())).reversed());
		long total = Math.max(1L, this.index.nanos.get());
		StringBuilder line = new StringBuilder();
		int shown = 0;
		for (Placement placement : sets) {
			int set = placement.index();
			long tiles = this.index.setTiles.get(set);
			if (tiles == 0L || shown == limit) continue;
			if (line.length() > 0) line.append(", ");
			int detail = this.index.sizeDetail(placement);
			line.append(String.format(
				Locale.ROOT,
				"%s %.0f%% (%,d tiles, %.1f ms each, %,d starts%s)",
				placement.name(),
				100.0D * this.index.setNanos.get(set) / total,
				tiles,
				this.index.setNanos.get(set) / 1.0e6D / tiles,
				this.index.setStarts.get(set),
				placement.tier() == 2 ? ", every detail"
					: placement.tier() == 1 ? ", to detail " + (this.fullDetail + LARGE_EXTRA_DETAIL)
					: detail < this.fullDetail ? ", to detail " + detail + ", widest " + this.index.setSpan.get(set) + " blocks"
					: ""
			));
			shown++;
		}
		return line.toString();
	}

	void reportFailure(String what, Throwable error) {
		if (this.closing) return;
		int count = this.reported.incrementAndGet();
		if (count <= DETAILED_FAILURES) {
			SeedGenGlobe.LOGGER.warn("SeedGenGlobe [{}]: structure error while {}", this.name, what, error);
		}
		else if (Integer.bitCount(count) == 1) {
			SeedGenGlobe.LOGGER.warn("SeedGenGlobe [{}]: {} structure errors so far, latest while {}: {}", this.name, count, what, error.toString());
		}
	}

	public List<String> statusLines() {
		List<String> lines = new ArrayList<>();
		long computed = this.index.computed.get();
		long sections = this.sections.get();
		lines.add(String.format(
			Locale.ROOT,
			"%s structures: %d sets (%d large, %d giant), %,d set-tiles computed (%.1f ms each), %,d starts found, %,d cached; %,d sections had structures nearby, %,d got blocks (%,d pieces, %.1f ms per section), terrain shaped around them in %,d column quads (%.1f us each)%s",
			this.name,
			this.index.all.length,
			this.index.tiers[1].length,
			this.index.tiers[2].length,
			computed,
			computed > 0 ? this.index.nanos.get() / 1.0e6D / computed : 0.0D,
			this.index.found.get(),
			this.index.cachedEntries(),
			sections,
			this.sectionsWithBlocks.get(),
			this.pieces.get(),
			sections > 0 ? this.placeNanos.get() / 1.0e6D / sections : 0.0D,
			this.overriddenQuads.get(),
			this.overriddenQuads.get() > 0 ? this.overrideNanos.get() / 1.0e3D / this.overriddenQuads.get() : 0.0D,
			this.index.failures.get() + this.placementFailures.get() > 0 ? ", " + (this.index.failures.get() + this.placementFailures.get()) + " errors (see the log)" : ""
		));
		String breakdown = this.lookupBreakdown(6);
		if (!breakdown.isEmpty()) lines.add("Structure lookup time by set: " + breakdown);
		long checked = this.centredLocator.checked.get();
		if (this.centredLocator != this.locator && checked > 0L) {
			long rejected = this.centredLocator.rejected.get();
			long listed = this.centredLocator.listed.get();
			lines.add(String.format(
				Locale.ROOT,
				"Early biome check (%s): %,d of %,d candidate chunks (%.0f%%) ruled out by the biomes of their centre column (%s)",
				this.centredSets(), rejected, checked, 100.0D * rejected / checked,
				listed == checked ? "Big Globe's column biome list"
					: listed == 0L ? "read top down"
					: String.format(Locale.ROOT, "%,d from Big Globe's column biome list, the rest read top down", listed)
			));
		}
		if (!this.fullPrecompute) {
			StringBuilder line = new StringBuilder(String.format(Locale.ROOT, "Structure terrain: inputs computed for %d combinations of overriders", this.precomputes.size()));
			if (this.caveDecision.count() > 0) {
				line.append(String.format(
					Locale.ROOT,
					"; %d cave-only overriders left out in %,d quads that are not carved (%,d of them needed no other overrider)",
					this.caveDecision.count(), this.caveSkippedQuads.get(), this.caveOnlyQuads.get()
				));
			}
			else if (!this.caveDecision.note().isEmpty()) {
				line.append("; cave-only overriders: ").append(this.caveDecision.note());
			}
			lines.add(line.toString());
		}
		return lines;
	}

	/**
	 * The structures SeedGenGlobe puts into LODs near a position, nearest first. Blocks while they are computed,
	 * so call it off the server thread.
	 *
	 * @param tier 0 for all structure sets, 1 for the large ones, 2 for the giant ones (what far LODs get)
	 */
	public List<String> describe(int x, int z, int radius, int tier, int limit) {
		// a detail level of each tier: the finest, one just past the structure detail, the coarsest
		int detail = switch (Math.max(0, Math.min(TIERS - 1, tier))) {
			case 0 -> 0;
			case 1 -> Math.min(15, this.fullDetail + 1);
			default -> 15;
		};
		List<Candidate> found = this.index.near(x - radius, z - radius, x + radius, z + radius, detail, false);
		found.sort(Comparator.comparingLong(candidate -> distanceSquared(candidate, x, z)));
		List<String> lines = new ArrayList<>();
		for (Candidate candidate : found) {
			if (lines.size() == limit) break;
			long distance = Math.round(Math.sqrt(distanceSquared(candidate, x, z)));
			lines.add(String.format(
				Locale.ROOT,
				"%s at %d, %d, %d (%,d blocks, %d x %d x %d, %d pieces)",
				candidate.id,
				candidate.start.pos().getX(),
				candidate.start.pos().getY(),
				candidate.start.pos().getZ(),
				distance,
				candidate.box.maxX() - candidate.box.minX() + 1,
				candidate.box.maxY() - candidate.box.minY() + 1,
				candidate.box.maxZ() - candidate.box.minZ() + 1,
				candidate.start.start().getPieces().size()
			));
		}
		return lines;
	}

	static long distanceSquared(Candidate candidate, int x, int z) {
		long dx = Math.max(Math.max(candidate.box.minX() - x, x - candidate.box.maxX()), 0);
		long dz = Math.max(Math.max(candidate.box.minZ() - z, z - candidate.box.maxZ()), 0);
		return dx * dx + dz * dz;
	}

	public int fullDetail() {
		return this.fullDetail;
	}

	public String name() {
		return this.name;
	}
}
