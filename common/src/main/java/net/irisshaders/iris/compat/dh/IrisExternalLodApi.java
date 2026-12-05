package net.irisshaders.iris.compat.dh;

import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.GraphicsBackend;
import net.minecraft.client.Minecraft;

import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/**
 * Zero-dependency runtime bridge allowing pure-Vulkan LOD engines (such as SeeMore) to render
 * directly into Iris-Vulkan's G-Buffer {@code dh_terrain} and {@code dh_water} passes via
 * GPU-driven indirect drawing (descriptor Set 2) with zero CPU per-section draw loops.
 */
public final class IrisExternalLodApi {
	// Input slots written by Iris before calling prepareAndQueryPass(translucent, io):
	public static final int IN_VIEWPORT_WIDTH = 0;
	public static final int IN_VIEWPORT_HEIGHT = 1;
	public static final int IN_DH_DEPTH_IMAGE = 2;
	public static final int IN_DH_DEPTH_VIEW = 3;
	public static final int IN_DH_NEAR_BITS = 4;
	public static final int IN_DH_FAR_BITS = 5;
	public static final int IN_MAIN_DEPTH_IMAGE = 6;
	public static final int IN_MAIN_DEPTH_VIEW = 7;

	// Output slots filled by the external LOD engine inside prepareAndQueryPass(translucent, io):
	public static final int OUT_ACTIVE = 0;
	public static final int OUT_SET2_DESCRIPTOR_SET = 1;
	public static final int OUT_INDEX_BUFFER = 2;
	public static final int OUT_INDIRECT_BUFFER = 3;
	public static final int OUT_DRAW_COUNT_BUFFER = 4;
	public static final int OUT_DRAW_COUNT_OFFSET = 5;
	public static final int OUT_MAX_DRAW_COUNT = 6;
	public static final int OUT_INDIRECT_STRIDE = 7;
	public static final int OUT_SUPPORTS_INDIRECT_COUNT = 8;
	public static final int OUT_FALLBACK_DRAW_COUNT = 9;

	public static final int IO_ARRAY_LENGTH = 16;

	private static volatile Provider provider;

	private IrisExternalLodApi() {
	}

	/**
	 * Registers a pure-Vulkan GPU-driven LOD provider using only JDK functional interfaces so
	 * callers require no compile-time dependency on Iris.
	 */
	public static void registerSeeMoreProvider(
		BooleanSupplier isEnabled,
		IntSupplier renderDistanceBlocks,
		DoubleSupplier nearPlane,
		DoubleSupplier farPlane,
		LongSupplier descriptorSetLayout,
		BiConsumer<Boolean, long[]> prepareAndQueryPass,
		Runnable afterOpaquePass) {
		provider = new Provider(
			isEnabled,
			renderDistanceBlocks,
			nearPlane,
			farPlane,
			descriptorSetLayout,
			prepareAndQueryPass,
			afterOpaquePass);
		Iris.logger.info("Registered pure-Vulkan external LOD provider for native Iris G-Buffer dh_terrain/dh_water passes");
		if (Iris.isPackInUseQuick()) {
			Iris.loadShaderpackWhenPossible();
		}
	}

	public static void unregisterProvider() {
		provider = null;
	}

	public static boolean isProviderRegistered() {
		return provider != null;
	}

	public static boolean isProviderEnabled() {
		Provider current = provider;
		return current != null && !GraphicsBackend.isOpenGL() && current.isEnabled.getAsBoolean();
	}

	/**
	 * Returns {@code true} when Iris-Vulkan is actively running the native G-Buffer {@code dh_terrain}
	 * pass for the registered external LOD provider this frame. When {@code false} (e.g., shader pack
	 * lacks {@code dh_terrain}, no pack enabled, or OpenGL backend), the provider should fall back to
	 * its standalone rendering path.
	 */
	public static boolean isNativeLodActive() {
		if (!isProviderEnabled() || !Iris.isPackInUseQuick()) {
			return false;
		}
		SeeMoreLodRenderer current = DHCompat.currentExternalLod();
		return current != null && !current.incompatiblePack();
	}

	public static void notifyStateChanged() {
		if (Iris.isPackInUseQuick()) {
			Iris.loadShaderpackWhenPossible();
		}
	}

	static int getRenderDistanceBlocks() {
		Provider current = provider;
		if (current == null) {
			return Minecraft.getInstance().options.getEffectiveRenderDistance() * 16;
		}
		return Math.max(64, current.renderDistanceBlocks.getAsInt());
	}

	static float getNearPlane() {
		Provider current = provider;
		return current == null ? 0.05f : Math.max(0.5f, (float) current.nearPlane.getAsDouble());
	}

	static float getFarPlane() {
		Provider current = provider;
		return current == null ? 2048.0f : Math.max(256.0f, (float) current.farPlane.getAsDouble());
	}

	static long getDescriptorSetLayout() {
		Provider current = provider;
		return current == null ? 0L : current.descriptorSetLayout.getAsLong();
	}

	static void prepareAndQueryPass(boolean translucent, long[] io) {
		Provider current = provider;
		if (current != null) {
			current.prepareAndQueryPass.accept(translucent, io);
		}
	}

	static void afterOpaquePass() {
		Provider current = provider;
		if (current != null && current.afterOpaquePass != null) {
			current.afterOpaquePass.run();
		}
	}

	private record Provider(
		BooleanSupplier isEnabled,
		IntSupplier renderDistanceBlocks,
		DoubleSupplier nearPlane,
		DoubleSupplier farPlane,
		LongSupplier descriptorSetLayout,
		BiConsumer<Boolean, long[]> prepareAndQueryPass,
		Runnable afterOpaquePass) {
	}
}
