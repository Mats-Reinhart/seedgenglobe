package dev.seedgenglobe.structures;

import java.lang.reflect.Method;
import java.util.Optional;

import org.jetbrains.annotations.Nullable;

import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;

/**
 * Configured features on Minecraft 26.1 to 26.3.
 * <p>
 * Up to 26.2 a configured feature is a {@code ConfiguredFeature}: a feature and its configuration ({@code feature()}
 * and {@code config()}), kept in the {@code worldgen/configured_feature} registry. Minecraft 26.3 dropped that class:
 * a feature carries its own configuration and the {@code worldgen/feature} registry holds them, and Big Globe 6.5's
 * features answer {@code config()} themselves. Neither shape exists on the other version, so both are read by name,
 * once per class.
 */
public final class Features {

	/** The registries configured features are in: up to Minecraft 26.2, then 26.3's. */
	private static final String[] REGISTRIES = { "minecraft:worldgen/configured_feature", "minecraft:worldgen/feature" };

	private static final ClassValue<Optional<Method>> CONFIG = accessor("config"), FEATURE = accessor("feature");

	private Features() {}

	private static ClassValue<Optional<Method>> accessor(String name) {
		return new ClassValue<>() {

			@Override
			protected Optional<Method> computeValue(Class<?> type) {
				try {
					Method method = type.getMethod(name);
					return method.getReturnType() == void.class ? Optional.empty() : Optional.of(method);
				}
				catch (NoSuchMethodException | RuntimeException | LinkageError none) {
					return Optional.empty();
				}
			}
		};
	}

	/** The configured feature (26.1, 26.2) or feature (26.3) registered under this id, or null. */
	public static @Nullable Object byId(RegistryAccess registries, Identifier id) {
		for (String name : REGISTRIES) {
			Optional<Registry<Object>> registry = registries.lookup(ResourceKey.<Object>createRegistryKey(Identifier.parse(name)));
			Object value = registry.isPresent() ? registry.get().getValue(id) : null;
			if (value != null && config(value) != null) return value;
		}
		return null;
	}

	/** The configuration of a configured feature (26.1, 26.2) or of a feature that carries one (26.3), or null. */
	public static @Nullable Object config(@Nullable Object feature) {
		return call(CONFIG, feature);
	}

	/** The feature a configured feature (26.1, 26.2) places, or null for anything else. */
	public static @Nullable Object feature(@Nullable Object configured) {
		return call(FEATURE, configured);
	}

	private static @Nullable Object call(ClassValue<Optional<Method>> accessor, @Nullable Object target) {
		if (target == null) return null;
		Method method = accessor.get(target.getClass()).orElse(null);
		if (method == null) return null;
		try {
			return method.invoke(target);
		}
		catch (ReflectiveOperationException | RuntimeException | LinkageError unreadable) {
			return null;
		}
	}
}
