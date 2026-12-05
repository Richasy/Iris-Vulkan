package net.irisshaders.iris.compat.dh;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.shadows.ShadowRenderingState;
import net.minecraft.client.Minecraft;

import java.util.Arrays;

/**
 * Manages Reverse-Z {@code dhDepthTex0/1} targets and native G-Buffer {@code dh_terrain} /
 * {@code dh_water} passes driven directly by SeeMore's GPU indirect draw buffers.
 */
final class SeeMoreLodRenderer implements AutoCloseable {
	private final long[] ioScratch = new long[IrisExternalLodApi.IO_ARRAY_LENGTH];
	private SeeMoreLodProgram terrain;
	private SeeMoreLodProgram water;
	private GpuTexture depth;
	private GpuTexture opaqueDepth;
	private GpuTextureView depthView;
	private GpuTextureView opaqueDepthView;
	private boolean closed;

	SeeMoreLodRenderer(IrisRenderingPipeline pipeline) {
		var terrainSource = pipeline.getDHTerrainShader();
		if (terrainSource.isEmpty()) {
			return;
		}
		try {
			this.resizeDepth();
			this.terrain = new SeeMoreLodProgram(this, pipeline, terrainSource.get(), false);
			var waterSource = pipeline.getDHWaterShader();
			if (waterSource.isPresent()) {
				this.water = new SeeMoreLodProgram(this, pipeline, waterSource.get(), true);
			}
		} catch (RuntimeException | Error failure) {
			Iris.logger.error("Failed to initialize native SeeMore dh_terrain/dh_water programs; falling back to post-final compositing", failure);
			this.close();
		}
	}

	void prepare() {
		if (this.closed || this.terrain == null) {
			return;
		}
		try {
			this.terrain.prepare();
			if (this.water != null) {
				this.water.prepare();
			}
		} catch (RuntimeException | Error failure) {
			Iris.logger.error("Failed to compile native SeeMore dh_terrain/dh_water Vulkan pipelines; falling back to post-final compositing", failure);
			this.close();
		}
	}

	boolean incompatiblePack() {
		return this.closed || this.terrain == null || !this.terrain.isReady();
	}

	GpuTextureView getDepthTexture(boolean opaque) {
		return opaque ? this.opaqueDepthView : this.depthView;
	}

	void renderOpaque() {
		if (this.incompatiblePack() || ShadowRenderingState.areShadowsCurrentlyBeingRendered()) {
			return;
		}
		this.resizeDepth();
		var encoder = RenderSystem.getDevice().createCommandEncoder();
		encoder.clearDepthTexture(this.depth, 0);

		this.fillInputHeader();
		IrisExternalLodApi.prepareAndQueryPass(false, this.ioScratch);
		if (this.ioScratch[IrisExternalLodApi.OUT_ACTIVE] != 0L) {
			this.terrain.drawIndirect(
				this.ioScratch[IrisExternalLodApi.OUT_SET2_DESCRIPTOR_SET],
				this.ioScratch[IrisExternalLodApi.OUT_INDEX_BUFFER],
				this.ioScratch[IrisExternalLodApi.OUT_INDIRECT_BUFFER],
				this.ioScratch[IrisExternalLodApi.OUT_DRAW_COUNT_BUFFER],
				this.ioScratch[IrisExternalLodApi.OUT_DRAW_COUNT_OFFSET],
				(int) this.ioScratch[IrisExternalLodApi.OUT_MAX_DRAW_COUNT],
				(int) this.ioScratch[IrisExternalLodApi.OUT_INDIRECT_STRIDE],
				this.ioScratch[IrisExternalLodApi.OUT_SUPPORTS_INDIRECT_COUNT] != 0L,
				(int) this.ioScratch[IrisExternalLodApi.OUT_FALLBACK_DRAW_COUNT]);
		}
		encoder.copyTextureToTexture(
			this.depth,
			this.opaqueDepth,
			0,
			0,
			0,
			0,
			0,
			this.depthView.getWidth(0),
			this.depthView.getHeight(0));
		IrisExternalLodApi.afterOpaquePass();
	}

	void renderTranslucent() {
		if (this.incompatiblePack() || this.water == null || !this.water.isReady() || ShadowRenderingState.areShadowsCurrentlyBeingRendered()) {
			return;
		}
		this.fillInputHeader();
		IrisExternalLodApi.prepareAndQueryPass(true, this.ioScratch);
		if (this.ioScratch[IrisExternalLodApi.OUT_ACTIVE] != 0L) {
			this.water.drawIndirect(
				this.ioScratch[IrisExternalLodApi.OUT_SET2_DESCRIPTOR_SET],
				this.ioScratch[IrisExternalLodApi.OUT_INDEX_BUFFER],
				this.ioScratch[IrisExternalLodApi.OUT_INDIRECT_BUFFER],
				this.ioScratch[IrisExternalLodApi.OUT_DRAW_COUNT_BUFFER],
				this.ioScratch[IrisExternalLodApi.OUT_DRAW_COUNT_OFFSET],
				(int) this.ioScratch[IrisExternalLodApi.OUT_MAX_DRAW_COUNT],
				(int) this.ioScratch[IrisExternalLodApi.OUT_INDIRECT_STRIDE],
				this.ioScratch[IrisExternalLodApi.OUT_SUPPORTS_INDIRECT_COUNT] != 0L,
				(int) this.ioScratch[IrisExternalLodApi.OUT_FALLBACK_DRAW_COUNT]);
		}
	}

	private void fillInputHeader() {
		Arrays.fill(this.ioScratch, 0L);
		var main = Minecraft.getInstance().gameRenderer.mainRenderTarget();
		this.ioScratch[IrisExternalLodApi.IN_VIEWPORT_WIDTH] = this.depthView.getWidth(0);
		this.ioScratch[IrisExternalLodApi.IN_VIEWPORT_HEIGHT] = this.depthView.getHeight(0);
		if (this.opaqueDepthView instanceof VulkanGpuTextureView vkDhView) {
			this.ioScratch[IrisExternalLodApi.IN_DH_DEPTH_IMAGE] = ((VulkanGpuTexture) vkDhView.texture()).vkImage();
			this.ioScratch[IrisExternalLodApi.IN_DH_DEPTH_VIEW] = vkDhView.vkImageView();
		}
		this.ioScratch[IrisExternalLodApi.IN_DH_NEAR_BITS] = Integer.toUnsignedLong(Float.floatToRawIntBits(IrisExternalLodApi.getNearPlane()));
		this.ioScratch[IrisExternalLodApi.IN_DH_FAR_BITS] = Integer.toUnsignedLong(Float.floatToRawIntBits(IrisExternalLodApi.getFarPlane()));
		if (main.getDepthTextureView() instanceof VulkanGpuTextureView vkMainDepth) {
			this.ioScratch[IrisExternalLodApi.IN_MAIN_DEPTH_IMAGE] = ((VulkanGpuTexture) vkMainDepth.texture()).vkImage();
			this.ioScratch[IrisExternalLodApi.IN_MAIN_DEPTH_VIEW] = vkMainDepth.vkImageView();
		}
	}

	private void resizeDepth() {
		var main = Minecraft.getInstance().gameRenderer.mainRenderTarget();
		if (this.depth != null && this.depthView.getWidth(0) == main.width && this.depthView.getHeight(0) == main.height) {
			return;
		}
		this.closeDepth();
		var device = RenderSystem.getDevice();
		int usage = GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_COPY_DST;
		this.depth = device.createTexture("SeeMore DH depth", usage, GpuFormat.D32_FLOAT, main.width, main.height, 1, 1);
		this.opaqueDepth = device.createTexture("SeeMore DH depth / Opaque", usage, GpuFormat.D32_FLOAT, main.width, main.height, 1, 1);
		this.depthView = device.createTextureView(this.depth);
		this.opaqueDepthView = device.createTextureView(this.opaqueDepth);
		if (this.terrain != null) {
			this.terrain.getFramebuffer().addDepthAttachment(this.depth);
		}
		if (this.water != null) {
			this.water.getFramebuffer().addDepthAttachment(this.depth);
		}
		var encoder = device.createCommandEncoder();
		encoder.clearDepthTexture(this.depth, 0);
		encoder.clearDepthTexture(this.opaqueDepth, 0);
	}

	private void closeDepth() {
		if (this.depth != null) {
			this.depthView.close();
			this.opaqueDepthView.close();
			this.depth.close();
			this.opaqueDepth.close();
			this.depth = null;
			this.opaqueDepth = null;
			this.depthView = null;
			this.opaqueDepthView = null;
		}
	}

	@Override
	public void close() {
		if (this.closed) {
			return;
		}
		this.closed = true;
		if (this.terrain != null) {
			this.terrain.close();
			this.terrain = null;
		}
		if (this.water != null) {
			this.water.close();
			this.water = null;
		}
		this.closeDepth();
	}
}
