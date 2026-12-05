package net.irisshaders.iris.vulkan;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass.RenderArea;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.bench.IrisBench;
import net.irisshaders.iris.backend.ComputePipeline;
import net.irisshaders.iris.backend.GraphicsPipeline;
import net.irisshaders.iris.backend.GraphicsShader;
import net.irisshaders.iris.backend.IrisRenderPass;
import net.irisshaders.iris.backend.IrisGpuFormats;
import net.irisshaders.iris.backend.IrisImage;
import net.irisshaders.iris.backend.PackResources;
import net.irisshaders.iris.backend.RenderBackend;
import net.irisshaders.iris.backend.WorldPassCommands;
import net.irisshaders.iris.gl.framebuffer.ViewportData;
import net.irisshaders.iris.gl.texture.TextureType;
import net.irisshaders.iris.mixinterface.VulkanWorldPassAccess;
import net.irisshaders.iris.pipeline.transform.PatchedShader;
import net.irisshaders.iris.samplers.PackSamplers;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.targets.RenderTarget;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkFormatProperties;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkViewport;

import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import java.util.Optional;

public class VulkanRenderBackend implements RenderBackend {
	private static final int COMPOSITE_VERTEX_STRIDE = 56;

	public final VulkanTextureState textures = new VulkanTextureState();
	private final VulkanSynchronization synchronization = new VulkanSynchronization();
	private final VulkanColorMipmaps mipmaps = new VulkanColorMipmaps();
	private final VulkanDepthMipmaps depthMipmaps = new VulkanDepthMipmaps();
	private final Map<GpuFormat, GpuFormat> renderTargetFormats = new EnumMap<>(GpuFormat.class);
	private final VulkanRenderPassCache renderPassCache = new VulkanRenderPassCache(VulkanCommandBridge.getDevice().vkDevice());
	private VulkanShaderCache shaderCache;
	private VulkanDescriptorLayouts descriptorLayouts;
	public VulkanSamplerHeap activeHeap;
	private GpuBuffer compositeQuadVertices;
	private GpuBuffer compositeQuadIndices;
	private long compositeQuadVerticesVk;
	private long compositeQuadIndicesVk;
	private Vector4fc[] compositeClearScratch = new Vector4fc[16];
	private volatile boolean closed;

	public VulkanRenderBackend() {
		((VulkanWorldPassAccess) VulkanCommandBridge.getDevice().createCommandEncoder()).iris$setTextureState(this.textures);
	}

	public VulkanSynchronization synchronization() {
		return this.synchronization;
	}

	@Override
	public WorldPassCommands createRenderPass(RenderPassDescriptor descriptor) {
		return new VulkanWorldCommands(this.textures.takeClears(descriptor));
	}

	@Override
	public IrisRenderPass createCompositeRenderPass(String name, GraphicsPipeline pipeline, List<GpuTextureView> colors,
		int width, int height) {
		var builder = RenderPassDescriptor.builder(() -> name).withRenderArea(new RenderArea(0, 0, width, height));
		for (int i = 0; i < colors.size(); i++) {
			builder.withColorAttachment(colors.get(i), Optional.empty());
		}
		var descriptor = this.textures.takeClears(builder.build());
		if (pipeline instanceof VulkanGraphicsShader.Pipeline vkPipeline) {
			vkPipeline.bindings().syncForGraphicsPass(this.synchronization, this.textures, descriptor, vkPipeline.hasBlending());
			return new VulkanWorldCommands(descriptor, true);
		}
		return new VulkanWorldCommands(descriptor, false);
	}

	@Override
	public boolean usesSharedCompositeQuad() {
		return true;
	}

	private void ensureCompositeQuad() {
		if (this.compositeQuadVertices != null) {
			return;
		}
		try (var stack = MemoryStack.stackPush()) {
			var data = stack.calloc(4 * COMPOSITE_VERTEX_STRIDE).order(ByteOrder.nativeOrder());
			float[] corners = {0, 0, 1, 0, 1, 1, 0, 1};
			for (int vertex = 0; vertex < 4; vertex++) {
				int offset = vertex * COMPOSITE_VERTEX_STRIDE;
				data.putFloat(offset, corners[vertex * 2]);
				data.putFloat(offset + 4, corners[vertex * 2 + 1]);
				data.putFloat(offset + 12, corners[vertex * 2]);
				data.putFloat(offset + 16, corners[vertex * 2 + 1]);
			}
			this.compositeQuadVertices = RenderSystem.getDevice()
				.createBuffer(() -> "Iris shared composite vertices", GpuBuffer.USAGE_VERTEX, data);
			this.compositeQuadVerticesVk = ((VulkanGpuBuffer) this.compositeQuadVertices).vkBuffer();

			var indexData = stack.malloc(12).order(ByteOrder.nativeOrder());
			indexData.asShortBuffer().put(new short[]{0, 1, 2, 2, 3, 0});
			this.compositeQuadIndices = RenderSystem.getDevice()
				.createBuffer(() -> "Iris shared composite indices", GpuBuffer.USAGE_INDEX, indexData);
			this.compositeQuadIndicesVk = ((VulkanGpuBuffer) this.compositeQuadIndices).vkBuffer();
		}
	}

	@Override
	public boolean drawCompositePass(String name, GraphicsPipeline pipeline, List<GpuTextureView> colors,
		ViewportData viewport, int width, int height) {
		if (!(pipeline instanceof VulkanGraphicsShader.Pipeline vkPipeline)) {
			return false;
		}
		this.ensureCompositeQuad();
		int colorCount = colors.size();
		if (this.compositeClearScratch.length < colorCount) {
			this.compositeClearScratch = new Vector4fc[colorCount];
		}
		boolean hasClears = this.textures.takeClearsDirect(colors, width, height, this.compositeClearScratch);
		Vector4fc[] clears = hasClears ? this.compositeClearScratch : null;
		vkPipeline.bindings().syncForCompositePass(this.synchronization, this.textures, colors, clears, vkPipeline.hasBlending());

		var command = VulkanCommandBridge.commandBuffer();
		var debug = VulkanCommandBridge.getDevice().instance().debug();
		debug.beginDebugGroup(command, () -> name);
		try (var stack = MemoryStack.stackPush()) {
			this.renderPassCache.beginComposite(command, stack, colors, clears, width, height);
			int vx = (int) (viewport.viewportX() * width);
			int vy = (int) (viewport.viewportY() * height);
			int vw = (int) (width * viewport.scale());
			int vh = (int) (height * viewport.scale());
			VK10.vkCmdSetViewport(command, 0,
				VkViewport.calloc(1, stack).x(vx).y(vy).width(vw).height(vh).minDepth(0.0f).maxDepth(1.0f));
			var scissor = VkRect2D.calloc(1, stack);
			scissor.offset().set(0, 0);
			scissor.extent().set(width, height);
			VK10.vkCmdSetScissor(command, 0, scissor);
			VK10.vkCmdBindVertexBuffers(command, 0, stack.longs(this.compositeQuadVerticesVk), stack.longs(0L));
			VK10.vkCmdBindIndexBuffer(command, this.compositeQuadIndicesVk, 0L, VK10.VK_INDEX_TYPE_UINT16);
			vkPipeline.bind(command, false, null);
			VK10.vkCmdDrawIndexed(command, 6, 1, 0, 0, 0);
			VK10.vkCmdEndRenderPass(command);
		} finally {
			debug.endDebugGroup(command);
			if (hasClears) {
				Arrays.fill(this.compositeClearScratch, 0, colorCount, null);
			}
		}
		return true;
	}

	@Override
	public void copyTextures(List<TextureCopy> copies) {
		VulkanTextureOps.copyTextures(copies);
	}

	@Override
	public WorldPassCommands adaptRenderPass(RenderPassBackend pass, RenderArea area) {
		return new VulkanWorldCommands(pass, false);
	}

	@Override
	public PackResources createPackResources(PackSamplers pack) {
		return new VulkanPackResources(pack);
	}

	@Override
	public GraphicsShader createGraphicsShader(String name, PatchedShader source, ProgramSamplers resources,
		DrawUniforms uniforms) {
		return new VulkanGraphicsShader(this.getShaderCache(), name, source, resources, uniforms);
	}

	public GraphicsShader createExternalLodGraphicsShader(String name, PatchedShader source, ProgramSamplers resources,
		DrawUniforms uniforms, long extraSet2Layout) {
		return new VulkanGraphicsShader(this.getShaderCache(), name, source, resources, uniforms, extraSet2Layout);
	}

	@Override
	public ComputePipeline createComputePipeline(String name, PatchedShader source, ProgramSamplers resources,
		DrawUniforms uniforms) {
		return new VulkanComputePipeline(this.getShaderCache(), name, source, resources, uniforms);
	}

	@Override
	public void finishCompilation() {
		if (this.shaderCache != null) {
			this.shaderCache.finishCompilation();
			VulkanCommandBridge.savePipelineCache(true);
		}
	}

	private VulkanShaderCache getShaderCache() {
		if (this.shaderCache == null) {
			this.shaderCache = new VulkanShaderCache(VulkanCommandBridge.getDevice().vkDevice());
		}

		return this.shaderCache;
	}

	public synchronized VulkanDescriptorLayouts getDescriptorLayouts() {
		if (this.descriptorLayouts == null) {
			this.descriptorLayouts = new VulkanDescriptorLayouts(VulkanCommandBridge.getDevice().vkDevice());
		}

		return this.descriptorLayouts;
	}

	public VulkanRenderPassCache getRenderPassCache() {
		return this.renderPassCache;
	}

	@Override
	public void close() {
		if (this.closed) {
			return;
		}

		if (this.shaderCache != null) {
			this.shaderCache.finishCompilation();
		}

		this.textures.flush();
		this.closed = true;
		this.mipmaps.close();
		this.depthMipmaps.close();
		if (this.compositeQuadVertices != null) {
			this.compositeQuadVertices.close();
			this.compositeQuadVertices = null;
			this.compositeQuadVerticesVk = 0L;
		}
		if (this.compositeQuadIndices != null) {
			this.compositeQuadIndices.close();
			this.compositeQuadIndices = null;
			this.compositeQuadIndicesVk = 0L;
		}

		if (this.shaderCache != null) {
			this.retire(this.shaderCache::close);
		}

		this.renderPassCache.close();

		if (this.descriptorLayouts != null) {
			this.retire(this.descriptorLayouts::close);
		}
	}

	@Override
	public IrisImage createImage(String name, TextureType type, GpuFormat format, int width, int height, int depth, boolean storage) {
		return new VulkanImage(VulkanCommandBridge.getDevice(), name, type, format, width, height, depth, storage);
	}

	@Override
	public GpuBuffer createStorageBuffer(String name, long size, byte[] content) {
		return new VulkanStorageBuffer(VulkanCommandBridge.getDevice(), name, size, content);
	}

	@Override
	public void retire(Runnable destructor) {
		VulkanCommandBridge.deleteWhenDone(destructor);
	}

	@Override
	public void sync(long stage, long reads, long writes) {
		this.synchronization.sync(stage, reads, writes);
	}

	@Override
	public void generateMipmaps(GpuTexture texture, boolean linear) {
		if (texture.getMipLevels() <= 1) {
			return;
		}
		long benchStart = IrisBench.isRecording() ? System.nanoTime() : 0L;
		if (IrisBench.ENABLED) {
			IrisBench.inc(IrisBench.C_COLOR_MIPMAPS);
		}
		this.textures.beforeAccess(texture);
		var command = VulkanCommandBridge.commandBuffer();
		var debug = VulkanCommandBridge.getDevice().instance().debug();
		debug.beginDebugGroup(command, () -> "Mipmaps: " + texture.getLabel());
		try {
			if (!linear || !this.mipmaps.generate(texture, this.activeHeap)) {
				VulkanTextureOps.generateMipmaps(texture, linear);
			}
		} finally {
			debug.endDebugGroup(command);
			if (benchStart != 0L) {
				IrisBench.addTime(IrisBench.T_MIPMAPS, System.nanoTime() - benchStart);
			}
		}
	}

	@Override
	public int getMipmapUsage(GpuFormat format) {
		return this.mipmaps.supports(format) ? RenderTarget.USAGE_STORAGE : 0;
	}

	@Override
	public GpuFormat getRenderTargetFormat(GpuFormat format) {
		return this.renderTargetFormats.computeIfAbsent(format, requested -> {
			try (var stack = MemoryStack.stackPush()) {
				var properties = VkFormatProperties.calloc(stack);
				VK10.vkGetPhysicalDeviceFormatProperties(VulkanCommandBridge.getDevice().vkDevice().getPhysicalDevice(),
					VulkanConst.toVk(requested), properties);
				if ((properties.optimalTilingFeatures() & VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT) != 0) {
					return requested;
				}
			}
			// Packed formats can support sampling without supporting color attachments.
			var replacement = requested == IrisGpuFormats.RGBA4_UNORM ? GpuFormat.RGBA8_UNORM
				: requested == IrisGpuFormats.RGB9E5_FLOAT ? GpuFormat.RGBA16_FLOAT : null;
			if (replacement == null) {
				throw new UnsupportedOperationException("Vulkan does not support render target format " + requested);
			}
			Iris.logger.warn("Vulkan does not support {} as a render target; using {}", requested, replacement);
			return replacement;
		});
	}

	public void onDeleteTexture(GpuTexture texture) {
		this.textures.release(texture);
		this.mipmaps.release(texture);
		this.depthMipmaps.release(texture);
		this.synchronization.forgetImage(((VulkanGpuTexture) texture).vkImage());
	}

	@Override
	public void clearColors(List<GpuTextureView> textures, Vector4f color) {
		this.textures.clear(textures, color);
	}

	@Override
	public void generateDepthMips(GpuTexture texture) {
		if (texture.getMipLevels() <= 1) {
			return;
		}
		long benchStart = IrisBench.isRecording() ? System.nanoTime() : 0L;
		if (IrisBench.ENABLED) {
			IrisBench.inc(IrisBench.C_DEPTH_MIPMAPS);
		}
		this.textures.beforeAccess(texture);
		var command = VulkanCommandBridge.commandBuffer();
		var debug = VulkanCommandBridge.getDevice().instance().debug();
		debug.beginDebugGroup(command, () -> "Depth mipmaps: " + texture.getLabel());
		try {
			this.depthMipmaps.generate(texture, this.activeHeap);
		} finally {
			debug.endDebugGroup(command);
			if (benchStart != 0L) {
				IrisBench.addTime(IrisBench.T_MIPMAPS, System.nanoTime() - benchStart);
			}
		}
	}
}
