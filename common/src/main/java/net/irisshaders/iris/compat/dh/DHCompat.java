package net.irisshaders.iris.compat.dh;

import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.GraphicsBackend;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.WorldRenderingPipeline;
import net.irisshaders.iris.platform.IrisPlatformHelpers;
import net.irisshaders.iris.shadows.ShadowRenderingState;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.function.Supplier;

public class DHCompat {
	private static boolean dhPresent;
	private static boolean lastExternalEnabled;
	private static boolean externalEnabledTracked;
	private final DHCompatInternal compat;
	private final SeeMoreLodRenderer externalLod;

	public DHCompat(WorldRenderingPipeline pipeline, boolean renderDHShadow) {
		if (dhPresent && DHCompatInternal.hasRenderingEnabled() && pipeline instanceof IrisRenderingPipeline iris) {
			this.compat = new DHCompatInternal(iris, renderDHShadow);
			this.externalLod = null;
		} else if (!dhPresent && IrisExternalLodApi.isProviderEnabled() && !GraphicsBackend.isOpenGL()
			&& pipeline instanceof IrisRenderingPipeline iris) {
			this.compat = null;
			this.externalLod = new SeeMoreLodRenderer(iris);
			lastExternalEnabled = true;
			externalEnabledTracked = true;
		} else {
			this.compat = null;
			this.externalLod = null;
			if (!dhPresent && pipeline instanceof IrisRenderingPipeline) {
				lastExternalEnabled = IrisExternalLodApi.isProviderEnabled();
				externalEnabledTracked = true;
			}
		}
	}

	public static void run() {
		dhPresent = IrisPlatformHelpers.getInstance().isModLoaded("distanthorizons");
		if (dhPresent) {
			LodRendererEvents.setupEventHandlers();
		}
	}

	public static Matrix4f getProjection() {
		return hasAnyLodEnabled() ? getProjection(getNearPlane(), getFarPlane()) : new Matrix4f(
			CapturedRenderingState.INSTANCE.getGbufferProjection());
	}

	public static Matrix4f getProjection(float nearPlane, float farPlane) {
		var projection = CapturedRenderingState.INSTANCE.getGbufferProjection();
		return new Matrix4f().setPerspective(projection.perspectiveFov(), projection.m11() / projection.m00(), nearPlane, farPlane);
	}

	public static boolean lastPackIncompatible() {
		var compat = dhPresent ? DHCompatInternal.current() : null;
		return hasRenderingEnabled() && compat != null && compat.incompatiblePack();
	}

	public static float getFarPlane() {
		if (dhPresent) {
			return DHCompatInternal.getFarPlane();
		}
		return IrisExternalLodApi.isProviderEnabled() ? IrisExternalLodApi.getFarPlane() : 0.01f;
	}

	public static float getNearPlane() {
		if (dhPresent) {
			return DHCompatInternal.getNearPlane();
		}
		return IrisExternalLodApi.isProviderEnabled() ? IrisExternalLodApi.getNearPlane() : 0.01f;
	}

	public static int getRenderDistance() {
		if (dhPresent) {
			return DHCompatInternal.getRenderDistance();
		}
		return IrisExternalLodApi.isProviderEnabled() ? IrisExternalLodApi.getRenderDistanceBlocks()
			: Minecraft.getInstance().options.getEffectiveRenderDistance();
	}

	public static boolean checkFrame() {
		if (dhPresent) {
			LodRendererEvents.updateRenderer();
		} else {
			boolean extEnabled = IrisExternalLodApi.isProviderEnabled();
			if (!externalEnabledTracked) {
				lastExternalEnabled = extEnabled;
				externalEnabledTracked = true;
			} else if (extEnabled != lastExternalEnabled) {
				lastExternalEnabled = extEnabled;
				if (Iris.isPackInUseQuick()) {
					try {
						Iris.reload();
					} catch (IOException e) {
						throw new UncheckedIOException("unable to reload shaders for external LOD state change", e);
					}
				}
			}
		}
		return hasRenderingEnabled();
	}

	public static boolean hasRenderingEnabled() {
		return hasAnyLodEnabled();
	}

	private static boolean hasAnyLodEnabled() {
		return (dhPresent && DHCompatInternal.hasRenderingEnabled())
			|| (!dhPresent && IrisExternalLodApi.isProviderEnabled());
	}

	public static void addDepthSamplers(SamplerHolder samplers, Supplier<DHCompat> compat) {
		if (!dhPresent && !IrisExternalLodApi.isProviderRegistered()) {
			return;
		}

		samplers.addTextureSampler(depthBinding("dhDepthTex", compat, false), false, "dhDepthTex", "dhDepthTex0");
		samplers.addTextureSampler(depthBinding("dhDepthTex1", compat, true), false, "dhDepthTex1");
	}

	private static SamplerHolder.TextureBinding depthBinding(String name, Supplier<DHCompat> compat, boolean opaque) {
		return new SamplerHolder.TextureBinding(name, () -> {
			var current = compat.get();
			if (current != null && current.compat != null && !current.compat.incompatiblePack()) {
				return current.compat.getDepthTexture(opaque);
			}
			if (current != null && current.externalLod != null && !current.externalLod.incompatiblePack()) {
				return current.externalLod.getDepthTexture(opaque);
			}
			return Minecraft.getInstance().gameRenderer.mainRenderTarget().getDepthTextureView();
		}, () -> GlSampler.NEAREST);
	}

	public void prepare() {
		if (this.compat != null) {
			this.compat.prepare();
		}
		if (this.externalLod != null) {
			this.externalLod.prepare();
		}
	}

	public static void renderLodPass(boolean deferred) {
		if (dhPresent) {
			LodRendererEvents.renderLodPass(deferred);
		} else if (!ShadowRenderingState.areShadowsCurrentlyBeingRendered() && IrisExternalLodApi.isProviderEnabled()) {
			SeeMoreLodRenderer ext = currentExternalLod();
			if (ext != null && !ext.incompatiblePack()) {
				if (deferred) {
					ext.renderTranslucent();
				} else {
					ext.renderOpaque();
				}
			}
		}
	}

	public void clearPipeline() {
		if (this.compat != null) {
			this.compat.close();
		}
		if (this.externalLod != null) {
			this.externalLod.close();
		}
	}

	public DHCompatInternal getInstance() {
		return this.compat;
	}

	static SeeMoreLodRenderer currentExternalLod() {
		var pipeline = Iris.getPipelineManager().getPipelineNullable();
		var compat = pipeline == null ? null : pipeline.getDHCompat();
		return compat == null ? null : compat.externalLod;
	}
}
