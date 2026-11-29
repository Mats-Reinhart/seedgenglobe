package dev.seedgenglobe.structures;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

import org.jetbrains.annotations.Nullable;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.RandomState;

import builderb0y.bigglobe.chunkgen.ScriptedColumnBiomeSource;

import dev.seedgenglobe.SeedGenGlobe;

/**
 * The biome at a quart position of a Big Globe generator's biome source, on Minecraft 26.1 to 26.3.
 * <p>
 * Big Globe's own biome source has {@code getNoiseBiome(x, y, z, sampler)} on every Minecraft version (it reads its
 * column scripts and does not use the sampler), so that is called directly: every Big Globe world preset uses it.
 * Minecraft 26.3 took {@code BiomeSource.getNoiseBiome} away (a biome source now hands out a {@code BiomeResolver}),
 * so any other biome source a data pack gives a Big Globe generator is asked through methods looked up once by name:
 * 26.1's and 26.2's {@code getNoiseBiome(x, y, z, sampler)}, or 26.3's {@code createUncachedResolver(randomState)}
 * (one per thread, the resolver Big Globe itself uses for its final structure biome check) and its
 * {@code getNoiseBiome(x, y, z)}.
 */
final class BiomeLookup {

	/** (BiomeSource, int, int, int, Climate.Sampler) -> Holder: Minecraft 26.1 and 26.2 */
	private static final @Nullable MethodHandle NOISE_BIOME;
	/** (BiomeSource, RandomState) -> BiomeResolver and (BiomeResolver, int, int, int) -> Holder: Minecraft 26.3 */
	private static final @Nullable MethodHandle UNCACHED_RESOLVER, RESOLVE;

	static {
		MethodHandles.Lookup lookup = MethodHandles.publicLookup();
		MethodHandle noiseBiome = null, uncachedResolver = null, resolve = null;
		try {
			noiseBiome = lookup.findVirtual(BiomeSource.class, "getNoiseBiome", MethodType.methodType(Holder.class, int.class, int.class, int.class, Climate.Sampler.class));
		}
		catch (ReflectiveOperationException | RuntimeException | LinkageError notThisVersion) {
			try {
				uncachedResolver = lookup.findVirtual(BiomeSource.class, "createUncachedResolver", MethodType.methodType(BiomeResolver.class, RandomState.class));
				resolve = lookup.findVirtual(BiomeResolver.class, "getNoiseBiome", MethodType.methodType(Holder.class, int.class, int.class, int.class));
			}
			catch (ReflectiveOperationException | RuntimeException | LinkageError neither) {
				uncachedResolver = resolve = null;
			}
		}
		NOISE_BIOME = noiseBiome;
		UNCACHED_RESOLVER = uncachedResolver;
		RESOLVE = resolve;
	}

	private final BiomeSource source;
	private final @Nullable ScriptedColumnBiomeSource scripted;
	private final @Nullable Climate.Sampler sampler;
	private final RandomState randomState;
	private final @Nullable Holder<Biome> fallback;
	private final ThreadLocal<@Nullable Object> resolvers;
	private volatile boolean reported;

	/**
	 * @param sampler the climate sampler Big Globe's structure context carries (only used for a biome source that is
	 * not Big Globe's, on Minecraft 26.1 and 26.2)
	 * @param fallback what to answer when the biome source cannot be asked (plains)
	 */
	BiomeLookup(BiomeSource source, @Nullable Climate.Sampler sampler, RandomState randomState, @Nullable Holder<Biome> fallback) {
		this.source = source;
		this.scripted = source instanceof ScriptedColumnBiomeSource scriptedSource ? scriptedSource : null;
		this.sampler = sampler;
		this.randomState = randomState;
		this.fallback = fallback;
		this.resolvers = ThreadLocal.withInitial(this::newResolver);
	}

	/** Big Globe's biome source, or null for any other one. */
	@Nullable ScriptedColumnBiomeSource scripted() {
		return this.scripted;
	}

	@SuppressWarnings("unchecked")
	@Nullable Holder<Biome> at(int quartX, int quartY, int quartZ) {
		if (this.scripted != null) return this.scripted.getNoiseBiome(quartX, quartY, quartZ, this.sampler);
		try {
			if (NOISE_BIOME != null) return (Holder<Biome>)(NOISE_BIOME.invoke(this.source, quartX, quartY, quartZ, this.sampler));
			Object resolver = this.resolvers.get();
			if (resolver != null && RESOLVE != null) return (Holder<Biome>)(RESOLVE.invoke(resolver, quartX, quartY, quartZ));
		}
		catch (RuntimeException | Error passed) {
			throw passed;
		}
		catch (Throwable impossible) {
			throw new IllegalStateException(impossible);
		}
		if (!this.reported) {
			this.reported = true;
			SeedGenGlobe.LOGGER.warn("SeedGenGlobe: could not ask the biome source {} for biomes on this Minecraft version; structures in LODs see {} instead.", this.source, this.fallback);
		}
		return this.fallback;
	}

	private @Nullable Object newResolver() {
		if (UNCACHED_RESOLVER == null) return null;
		try {
			return UNCACHED_RESOLVER.invoke(this.source, this.randomState);
		}
		catch (RuntimeException | Error passed) {
			throw passed;
		}
		catch (Throwable impossible) {
			throw new IllegalStateException(impossible);
		}
	}
}
