package net.irisshaders.iris.compat.dh;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.FramebufferDescription;
import net.irisshaders.iris.backend.GraphicsPipeline;
import net.irisshaders.iris.backend.GraphicsShader;
import net.irisshaders.iris.backend.PipelineState;
import net.irisshaders.iris.gl.blending.BlendMode;
import net.irisshaders.iris.gl.blending.BlendModeFunction;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder.TextureBinding;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.pipeline.transform.TransformPatcher;
import net.irisshaders.iris.pipeline.transform.UniformPlan;
import net.irisshaders.iris.pipeline.transform.WorldShaderTransformer;
import net.irisshaders.iris.pipeline.transform.vulkan.VulkanShaderPatcher;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import net.irisshaders.iris.shaderpack.texture.TextureStage;
import net.irisshaders.iris.targets.ColorAttachmentPlan;
import net.irisshaders.iris.targets.RenderFramebuffer;
import net.irisshaders.iris.targets.WorldRenderTargets;
import net.irisshaders.iris.uniforms.CommonUniforms;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import net.irisshaders.iris.vertices.ImmediateState;
import net.irisshaders.iris.vulkan.VulkanCommandBridge;
import net.irisshaders.iris.vulkan.VulkanGraphicsShader;
import net.irisshaders.iris.vulkan.VulkanRenderBackend;
import net.minecraft.client.Minecraft;
import org.joml.Vector2i;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK12;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Compiles a shaderpack's {@code dh_terrain} or {@code dh_water} program with SeeMore's
 * SSBO vertex-pulling Set 2 layout and executes it via a single GPU-driven indirect draw call.
 */
final class SeeMoreLodProgram implements AutoCloseable {
	private final RenderFramebuffer framebuffer;
	private final DrawUniforms uniforms;
	private final ProgramSamplers resources;
	private final Map<PatchShaderType, String> sources;
	private final ColorAttachmentPlan.Program outputs;
	private final ProgramSource source;
	private final String name;
	private final boolean translucent;
	private GraphicsShader shader;
	private GraphicsPipeline pipeline;

	SeeMoreLodProgram(SeeMoreLodRenderer renderer, IrisRenderingPipeline parent, ProgramSource source, boolean translucent) {
		this.source = source;
		this.translucent = translucent;
		this.name = source.getName() + "_seemore";
		var patchedSources = TransformPatcher.patchSeeMoreTerrain(
			this.name,
			source.getVertexSource().orElseThrow(),
			source.getTessControlSource().orElse(null),
			source.getTessEvalSource().orElse(null),
			source.getGeometrySource().orElse(null),
			source.getFragmentSource().orElseThrow(),
			translucent,
			parent.getTextureMap(),
			parent.getTextureOverrides(TextureStage.GBUFFERS_AND_SHADOW));
		patchedSources = WorldShaderTransformer.patchDhUniforms(patchedSources, false);
		this.sources = patchedSources;
		var layout = VulkanShaderPatcher.discover(patchedSources).layout();
		this.uniforms = new DrawUniforms(layout, UniformPlan.Profile.DH);
		try {
			this.uniforms.useFrameUniforms(parent.getFrameUniforms());
			CommonUniforms.addDrawUniforms(this.uniforms);

			this.resources = new ProgramSamplers(parent.getPackSamplers(), layout);
			this.resources.setExternalBindings(
				unit -> new TextureBinding("dh/lightmap", () -> Minecraft.getInstance().gameRenderer.levelLightmap(), () -> GlSampler.NEAREST));
			parent.addGbufferOrShadowSamplers(
				this.resources,
				this.resources,
				translucent ? parent::getFlippedAfterTranslucent : parent::getFlippedAfterPrepare,
				false,
				false,
				true,
				false,
				translucent ? WorldRenderTargets.Phase.TRANSLUCENT : WorldRenderTargets.Phase.OPAQUE);
			this.resources.addTextureSampler(
				new TextureBinding("dh/blockAtlas", () -> parent.getWhitePixel().getTextureView(), () -> GlSampler.MIPPED_NEAREST),
				false,
				"dhBlockAtlas");
			this.resources.finish();

			int limit = RenderSystem.getDevice().getDeviceInfo().limits().maxColorAttachments();
			this.outputs = new ColorAttachmentPlan.Builder().program(this.name, source.getDirectives(), Set.of()).build(limit).program(this.name);
			this.framebuffer = parent.createDHFramebuffer(source, translucent);
			this.framebuffer.addDepthAttachment(renderer.getDepthTexture(false).texture());
		} catch (RuntimeException | Error failure) {
			this.uniforms.close();
			throw failure;
		}
	}

	void prepare() {
		if (this.shader != null) {
			return;
		}
		long set2Layout = IrisExternalLodApi.getDescriptorSetLayout();
		if (set2Layout == 0L) {
			return;
		}
		GraphicsShader createdShader = null;
		try {
			var patched = TransformPatcher.patchProgram(this.name, this.sources, this.resources, this.uniforms, this.outputs);
			var backend = (VulkanRenderBackend) Iris.getRenderBackend();
			createdShader = backend.createExternalLodGraphicsShader(this.name, patched, this.resources, this.uniforms, set2Layout);
			this.uniforms.resolveLayout(createdShader.getSource().layout());
			var fixedState = RenderPipeline.builder()
				.withLocation("iris/" + this.name)
				.withVertexShader("core/screenquad")
				.withFragmentShader("core/blit_screen")
				.withVertexBinding(0, DefaultVertexFormat.POSITION)
				.withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
				.withCull(!this.translucent)
				.withColorTargetState(ColorTargetState.DEFAULT)
				.withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN, true))
				.build();
			var description = new FramebufferDescription(
				this.framebuffer.getColorViews(),
				this.framebuffer.getDepthView().texture().getFormat());
			BlendMode blend = this.translucent
				? new BlendMode(
					BlendModeFunction.SRC_ALPHA.getGlId(),
					BlendModeFunction.ONE_MINUS_SRC_ALPHA.getGlId(),
					BlendModeFunction.ONE.getGlId(),
					BlendModeFunction.ONE_MINUS_SRC_ALPHA.getGlId())
				: null;
			this.pipeline = createdShader.createPipeline(new PipelineState(
				description,
				this.outputs.blends(this.source.getDirectives(), blend),
				List.of(),
				0,
				fixedState,
				false,
				null,
				List.of()));
			this.shader = createdShader;
		} catch (RuntimeException | Error failure) {
			this.framebuffer.destroy();
			if (createdShader != null) {
				createdShader.close();
			}
			throw failure;
		}
	}

	boolean isReady() {
		return this.pipeline != null;
	}

	RenderFramebuffer getFramebuffer() {
		return this.framebuffer;
	}

	void drawIndirect(
		long set2DescriptorSet,
		long indexBuffer,
		long indirectBuffer,
		long drawCountBuffer,
		long drawCountOffset,
		int maxDrawCount,
		int indirectStride,
		boolean supportsIndirectCount,
		int fallbackDrawCount) {
		if (this.pipeline == null || set2DescriptorSet == 0L || indexBuffer == 0L || indirectBuffer == 0L) {
			return;
		}
		CommonUniforms.writeDrawUniforms(this.uniforms);
		var backend = Iris.getRenderBackend();
		var colors = this.framebuffer.getColorViews();
		var depth = this.framebuffer.getDepthView();
		boolean ignore = ImmediateState.temporarilyIgnorePass;
		ImmediateState.temporarilyIgnorePass = true;
		try (var pass = backend.createRenderPass(
			this.name,
			this.pipeline.framebuffer(),
			colors,
			depth,
			new Vector2i(depth.getWidth(0), depth.getHeight(0)))) {
			pass.bindPipeline(this.pipeline);
			var cmd = VulkanCommandBridge.commandBuffer();
			long pipelineLayout = ((VulkanGraphicsShader.Pipeline) this.pipeline).pipelineLayout();
			try (var stack = MemoryStack.stackPush()) {
				VK10.vkCmdBindDescriptorSets(
					cmd,
					VK10.VK_PIPELINE_BIND_POINT_GRAPHICS,
					pipelineLayout,
					2,
					stack.longs(set2DescriptorSet),
					null);
			}
			VK10.vkCmdBindIndexBuffer(cmd, indexBuffer, 0L, VK10.VK_INDEX_TYPE_UINT32);
			if (supportsIndirectCount && drawCountBuffer != 0L) {
				VK12.vkCmdDrawIndexedIndirectCount(
					cmd,
					indirectBuffer,
					0L,
					drawCountBuffer,
					drawCountOffset,
					maxDrawCount,
					indirectStride);
			} else if (fallbackDrawCount > 0) {
				VK10.vkCmdDrawIndexedIndirect(cmd, indirectBuffer, 0L, fallbackDrawCount, indirectStride);
			}
		} finally {
			ImmediateState.temporarilyIgnorePass = ignore;
		}
	}

	@Override
	public void close() {
		this.uniforms.close();
		this.framebuffer.destroy();
		if (this.pipeline != null) {
			Iris.getRenderBackend().retire(this.pipeline::close);
		}
		if (this.shader != null) {
			Iris.getRenderBackend().retire(this.shader::close);
		}
	}
}
