package dev.seedgenglobe.structures;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.stream.Stream;

import com.google.common.base.Predicates;
import org.jetbrains.annotations.Nullable;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.util.random.WeightedList;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.MobSpawnSettings.SpawnerData;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.structures.OceanMonumentStructure;

import builderb0y.bigglobe.chunkgen.BigGlobeScriptedChunkGenerator;
import builderb0y.bigglobe.chunkgen.ScriptedColumnBiomeSource;
import builderb0y.bigglobe.chunkgen.ScriptedColumnBiomeSource.BiomeSet;
import builderb0y.bigglobe.columns.ScriptedColumn;
import builderb0y.bigglobe.columns.ScriptedColumn.ColumnUsage;
import builderb0y.bigglobe.scripting.wrappers.StructureStartWrapper;
import builderb0y.bigglobe.scripting.wrappers.entries.BiomeEntry;
import builderb0y.bigglobe.structures.DelegatingStructure;
import builderb0y.bigglobe.structures.management.StructureLocator;
import builderb0y.bigglobe.util.Streamable;

/**
 * The structure locator Big Globe's placement code reports back to while {@link StructureIndex} asks it for structure
 * starts. The only question placements ask it is {@link #maybeHasBiomes}: whether a structure's biomes could occur
 * near a chunk at all, which Big Globe answers from the set of every biome in a 128-block cell (64 before Big Globe
 * 6.5), kept in its structure caches and, since 6.5, saved with the world. That set is far more expensive to compute
 * than the check it saves, and it never changes the outcome: a start whose position is in a suitable biome always
 * passes it, and Big Globe checks the biome at that position afterwards anyway. So the plain locator always says yes.
 * <p>
 * The {@linkplain #centreColumn centre column} one, used for ocean monuments only, looks at the one column where Big
 * Globe checks a monument's biome in the end. A monument stands on the centre of its chunk (its position is the
 * chunk's middle block, its 58 x 58 footprint is around it) and Big Globe's structure overriders can only move a
 * structure up or down, so the biome Big Globe finally checks is the one of that column, at the height the monument
 * ends up at. When no height of the column, over the generator's height (the range Big Globe's own check covers), has
 * a biome the monument allows, it cannot be placed, and saying so here saves Minecraft's check of the monument's
 * surroundings: 225 biome columns for every candidate chunk, most of them on land.
 * <p>
 * This was brought over from Minecraft 26.3's early biome checks ({@code couldValidBiomeExistOnTopOfChunkCenter}) and
 * is still needed on 26.3 itself: the ocean monument looks at its surroundings before that check, and Big Globe asks
 * Minecraft for a generation point with a predicate that accepts every biome, so Minecraft's own checks never rule a
 * chunk out in a Big Globe world.
 * <p>
 * Which biomes a column can have at any height comes from Big Globe 6.5's {@code column_biomes} script when the biome
 * source has one (the overworld's: every underground biome plus the column's surface biome, which is exactly what its
 * biome decision tree can give at any height), which costs one surface biome; without it, the column is read top down,
 * a biome per 4 blocks (the overworld is 2,048 blocks high).
 * <p>
 * Nothing is cached here, so SeedGenGlobe never fills Big Globe's own structure caches with LOD-only results.
 */
final class LodStructureLocator extends StructureLocator {

	private final StructureLocator real;
	private final BiomeLookup biomes;
	private final boolean centreColumn;
	/** Centre column checks made, the chunks they ruled out, and the checks Big Globe's column biome list answered. */
	final AtomicLong checked = new AtomicLong(), rejected = new AtomicLong(), listed = new AtomicLong();

	/**
	 * @param centreColumn rule out chunks whose centre column has no allowed biome (only for structures that
	 * {@link #centredOnChunk} says are placed there)
	 */
	LodStructureLocator(StructureLocator real, BiomeLookup biomes, boolean centreColumn) {
		this.real = real;
		this.biomes = biomes;
		this.centreColumn = centreColumn;
	}

	/** Big Globe 6.5 starts and closes its own locator (and its structure files); this one owns nothing. */
	@Override
	public void start() {}

	@Override
	public void close() {}

	/**
	 * Whether Big Globe checks this structure's biome in the centre column of the chunk it is started in, whatever
	 * happens to it: Minecraft's ocean monument, also when wrapped by Big Globe's delegating structures (which hand
	 * the generation point through unchanged). Exactly that class, not a mod's subclass, which could place it anywhere.
	 */
	static boolean centredOnChunk(Holder<Structure> structure) {
		try {
			for (int depth = 0; depth < 16 && structure.value() instanceof DelegatingStructure delegating; depth++) {
				structure = delegating.delegate();
			}
			return structure.value().getClass() == OceanMonumentStructure.class;
		}
		catch (RuntimeException | LinkageError error) {
			return false;
		}
	}

	@Override
	public boolean maybeHasBiomes(BiomeParams params) {
		if (!this.centreColumn || params.predicate() == Predicates.<Holder<Biome>>alwaysTrue()) return true;
		try {
			BoundingBox area = params.area();
			// a chunk's box, as Big Globe's createIn passes it; anything else is left to Big Globe's own checks
			if (area.maxX() - area.minX() != 15 || area.maxZ() - area.minZ() != 15 || (area.minX() & 15) != 0 || (area.minZ() & 15) != 0) {
				return true;
			}
			int centreX = area.minX() + 8, centreZ = area.minZ() + 8;
			this.checked.incrementAndGet();
			boolean may = this.listedMayHave(params.chunkGenerator(), centreX, centreZ, params.predicate());
			if (!may) this.rejected.incrementAndGet();
			return may;
		}
		catch (RuntimeException | StackOverflowError | LinkageError error) {
			// Big Globe's own checks decide (and report what went wrong)
			return true;
		}
	}

	/**
	 * Whether the column at the centre of a chunk can have an allowed biome at any height, from Big Globe's column
	 * biome list where the biome source has one ({@link #columnMayHave} otherwise).
	 */
	private boolean listedMayHave(BigGlobeScriptedChunkGenerator generator, int blockX, int blockZ, Predicate<Holder<Biome>> allowed) {
		ScriptedColumnBiomeSource source = this.biomes.scripted();
		ScriptedColumn column = source != null && source.column_biomes != null ? source.columnThreadLocal.get() : null;
		if (column == null) return this.columnMayHave(generator, blockX, blockZ, allowed);
		this.listed.incrementAndGet();
		// the column the biome source itself answers biomes with, set up the way its getNoiseBiome does
		column.setParams(column.params.at(blockX, blockZ).hints(ColumnUsage.GENERIC.maybeDhHints()));
		BiomeSet possible = new BiomeSet();
		source.column_biomes.addBiomesTo(column, possible);
		for (BiomeEntry biome : possible) {
			if (allowed.test(biome.entry)) return true;
		}
		return false;
	}

	/** Top down: an ocean column has the monument's biome right at the top, a land column has to be looked at whole. */
	private boolean columnMayHave(BigGlobeScriptedChunkGenerator generator, int blockX, int blockZ, Predicate<Holder<Biome>> allowed) {
		int quartX = blockX >> 2, quartZ = blockZ >> 2;
		for (int quartY = (generator.height.max_y() - 1) >> 2, minQuartY = generator.height.min_y() >> 2; quartY >= minQuartY; quartY--) {
			Holder<Biome> biome = this.biomes.at(quartX, quartY, quartZ);
			if (biome != null && allowed.test(biome)) return true;
		}
		return false;
	}

	@Override
	public Streamable<Holder<Structure>> allStructures() {
		return this.real.allStructures();
	}

	@Override
	public Stream<StructureStartWrapper> getStructuresIntersecting(Params params) {
		return Stream.empty();
	}

	@Override
	public @Nullable WeightedList<SpawnerData> getMobSpawns(Context context, BlockPos blockPos, MobCategory group) {
		return null;
	}

	@Override
	public Stream<StructureStartWrapper> getStructuresInside(Params params) {
		return Stream.empty();
	}

	@Override
	public Stream<StructureStartWrapper> getStructuresNearby(Params params, BlockPos center) {
		return Stream.empty();
	}
}
