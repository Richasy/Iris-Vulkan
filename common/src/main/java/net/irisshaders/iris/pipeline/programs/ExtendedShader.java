package net.irisshaders.iris.pipeline.programs;

import com.google.common.collect.ImmutableSet;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.renderpearl.backend.opengl.GlConst;
import com.mojang.renderpearl.frontend.FrontendRenderPipeline;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.FramebufferDescription;
import net.irisshaders.iris.bench.IrisBench;
import net.irisshaders.iris.backend.GraphicsPipeline;
import net.irisshaders.iris.backend.GraphicsShader;
import net.irisshaders.iris.backend.IrisRenderPass;
import net.irisshaders.iris.backend.PipelineState;
import net.irisshaders.iris.gl.blending.AlphaTest;
import net.irisshaders.iris.gl.blending.BlendMode;
import net.irisshaders.iris.gl.blending.BlendModeOverride;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder.TextureBinding;
import net.irisshaders.iris.gl.state.ShaderAttributeInputs;
import net.irisshaders.iris.pipeline.GraphicsBackend;
import net.irisshaders.iris.pipeline.IrisRenderPipeline;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.pipeline.transform.TransformPatcher;
import net.irisshaders.iris.pipeline.transform.WorldShaderTransformer;
import net.irisshaders.iris.pipeline.transform.vulkan.VulkanShaderPatcher;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.shaderpack.properties.ProgramDirectives;
import net.irisshaders.iris.targets.WorldRenderTargets;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.irisshaders.iris.uniforms.CommonUniforms;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import net.irisshaders.iris.vertices.IrisVertexFormats;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public class ExtendedShader implements AutoCloseable {
	private static final String[] UNIT0_NAMES = {"Sampler0", "u_BlockTex", "u_MainSampler"};
	private static final String[] UNIT1_NAMES = {"Sampler1"};
	private static final String[] UNIT2_NAMES = {"Sampler2", "u_LightTex", "u_Lightmap"};
	private final IrisRenderingPipeline parent;
	private final String name;
	private final Map<PatchShaderType, String> sources;
	private final ProgramDirectives directives;
	private final int[] drawBuffers;
	private final BlendModeOverride blendOverride;
	private final AlphaTest alpha;
	private final VertexFormat vertexFormat;
	private final Map<List<VertexFormat>, Map<PatchShaderType, String>> inputSources = new HashMap<>();
	private final Map<OverrideKey, FrontendRenderPipeline> overrides = new HashMap<>();
	private final Map<WorldRenderTargets.Phase, Variant> variants = new EnumMap<>(WorldRenderTargets.Phase.class);
	private Map<String, Object> drawResources = Map.of();
	private TextureViewAndSampler cachedTex0;
	private TextureViewAndSampler cachedTex1;
	private TextureViewAndSampler cachedTex2;
	private TextureViewAndSampler cachedGlint;
	private boolean cachedTex0Resolved;
	private boolean cachedTex1Resolved;
	private boolean cachedTex2Resolved;
	private boolean cachedGlintResolved;
	private Map<String, List<GpuBufferSlice>> uniformBuffers = Map.of();
	private Variant activeVariant;
	private boolean closed;
	private GpuBuffer zeroVertices;

	public ExtendedShader(IrisRenderingPipeline parent, String name, Map<PatchShaderType, String> sources, ProgramDirectives directives,
		int[] drawBuffers, BlendModeOverride blendOverride, AlphaTest alpha, ShaderAttributeInputs inputs, VertexFormat vertexFormat,
		ShaderKey shaderKey) {
		this.parent = parent;
		this.name = name;
		this.directives = directives;
		this.drawBuffers = drawBuffers.clone();
		this.blendOverride = blendOverride;
		this.alpha = alpha;
		this.vertexFormat = vertexFormat;

		var filtered = new EnumMap<PatchShaderType, String>(PatchShaderType.class);
		sources.forEach((stage, text) -> {
			if (text != null) {
				filtered.put(stage, text);
			}
		});
		this.sources = WorldShaderTransformer.patchMatrices(filtered, shaderKey.isIntensity());

		var layout = VulkanShaderPatcher.discover(this.sources).layout();

		for (var resource : layout.descriptors()) {
			if (resource.kind() != ShaderResourceLayout.Kind.STORAGE_BUFFER && resource.kind() != ShaderResourceLayout.Kind.SAMPLER && resource.kind() != ShaderResourceLayout.Kind.UNIFORM_BUFFER && resource.kind() != ShaderResourceLayout.Kind.IMAGE) {
				throw new UnsupportedOperationException("world resource is not implemented: " + name + ": " + resource.name());
			}
		}

		boolean shadow = shaderKey.isShadow();
		var phases = shaderKey.getRenderPhases();
		parent.getWorldTargets().register(name, drawBuffers, phases);

		try {
			for (var phase : phases) {
				var samplers = new ProgramSamplers(parent.getPackSamplers(), layout);
				var uniforms = new DrawUniforms(layout);
				this.variants.put(phase, new Variant(uniforms, samplers, layout));
				uniforms.useFrameUniforms(parent.getFrameUniforms());
				CommonUniforms.addDrawUniforms(uniforms);

				uniforms.setUniformBuffers(() -> this.uniformBuffers);
				uniforms.setSingleUniformBufferLookup(this::lookupActiveUniformBuffer);
				samplers.setExternalBindings(unit -> new TextureBinding("world/texture/" + unit,
					() -> {
						var tex = this.texture(unit);
						return tex == null ? parent.getBiggerWhitePixel().getTextureView() : tex.view();
					},
					() -> GlSampler.NEAREST, () -> {
						var tex = this.texture(unit);
						return tex == null ? null : tex.sampler();
					}));

				var flipped = ImmutableSet.copyOf(shadow ? parent.getFlippedBeforeShadow() : parent.getWorldTargets().getFlippedBuffers(phase));
				parent.addGbufferOrShadowSamplers(samplers, samplers, () -> flipped, shadow, inputs.hasTex(), inputs.hasLight(),
					inputs.hasOverlay(), phase);

				samplers.addDrawTextureSampler(new TextureBinding("world/glint",
					() -> {
						var tex = inputs.isGlint() && inputs.hasOverlay() ? this.glintTexture() : null;
						return tex != null ? tex.view() : parent.getWhitePixel().getTextureView();
					},
					() -> GlSampler.NEAREST, () -> {
						var tex = inputs.isGlint() && inputs.hasOverlay() ? this.glintTexture() : null;
						return tex != null ? tex.sampler() : null;
					}), false, "glintTexture");

				for (var descriptor : layout.descriptors()) {
					if (descriptor.kind() == ShaderResourceLayout.Kind.SAMPLER && descriptor.type().endsWith("BUFFER")) {
						samplers.addTexelSampler(descriptor.name(), "world/texel/" + descriptor.name(), () -> {
							var view = this.drawResources.get(descriptor.name());

							if (!(view instanceof Long)) {
								throw new IllegalStateException("missing world texel buffer: " + descriptor.name());
							}

							return (Long) view;
						});
					}
				}

				samplers.finish();
			}
		} catch (RuntimeException | Error failure) {
			this.variants.values().forEach(variant -> variant.uniforms.close());
			throw failure;
		}
	}

	private GpuBufferSlice lookupActiveUniformBuffer(String blockName) {
		var variant = this.activeVariant;
		if (variant == null) {
			return null;
		}
		String[] names = variant.uboBlockNames;
		for (int i = 0; i < names.length; i++) {
			if (names[i].equals(blockName)) {
				return variant.resolvedUbos[i];
			}
		}
		return null;
	}

	private TextureViewAndSampler glintTexture() {
		if (!this.cachedGlintResolved) {
			this.cachedGlintResolved = true;
			this.cachedGlint = this.drawResources.get("GlintSampler") instanceof TextureViewAndSampler texture ? texture : null;
		}
		return this.cachedGlint;
	}

	private TextureViewAndSampler texture(int unit) {
		switch (unit) {
			case 0 -> {
				if (!this.cachedTex0Resolved) {
					this.cachedTex0Resolved = true;
					this.cachedTex0 = findTexture(UNIT0_NAMES);
					if (this.cachedTex0 == null) {
						throw new IllegalStateException("missing world texture for " + this.name + ": Sampler0/u_BlockTex/u_MainSampler");
					}
				}
				return this.cachedTex0;
			}
			case 1 -> {
				if (!this.cachedTex1Resolved) {
					this.cachedTex1Resolved = true;
					this.cachedTex1 = findTexture(UNIT1_NAMES);
				}
				return this.cachedTex1;
			}
			case 2 -> {
				if (!this.cachedTex2Resolved) {
					this.cachedTex2Resolved = true;
					this.cachedTex2 = findTexture(UNIT2_NAMES);
				}
				return this.cachedTex2;
			}
			default -> throw new IllegalArgumentException("unknown world sampler unit " + unit);
		}
	}

	private TextureViewAndSampler findTexture(String[] names) {
		for (int i = 0; i < names.length; i++) {
			if (this.drawResources.get(names[i]) instanceof TextureViewAndSampler texture) {
				return texture;
			}
		}
		return null;
	}

	public String getName() {
		return this.name;
	}

	public boolean isClosed() {
		return this.closed;
	}

	public FrontendRenderPipeline override(RenderPipeline source, FrontendRenderPipeline original) {
		return this.override(source, original, source.getVertexFormatBindings());
	}

	public FrontendRenderPipeline override(RenderPipeline source, FrontendRenderPipeline original, List<VertexFormat> vertexFormats) {
		if (this.closed) {
			throw new IllegalStateException("world shader is closed: " + this.name);
		}

		var formats = Collections.unmodifiableList(new ArrayList<>(vertexFormats));
		return this.overrides.computeIfAbsent(new OverrideKey(source, original, formats),
			key -> new FrontendRenderPipeline(original.name(), new IrisRenderPipeline(this, source, formats, this.blend(source)), original.usedVertexBufferSlots(),
				original.uniformIndices(), original.uniforms(), original.colorTargetStates(), original.wantsDepthTexture(),
				original.pushConstantSize(), original.subpass()));
	}

	public void apply(IrisRenderPass context, IrisRenderPipeline override, WorldRenderTargets.Phase phase, GpuFormat depthFormat,
		Map<String, Object> resources, ByteBuffer pushConstants, long tick, long frame) {
		long benchStart = IrisBench.isRecording() ? System.nanoTime() : 0L;
		if (this.closed) {
			throw new IllegalStateException("world program is closed: " + this.name);
		}

		var vanilla = override.source();
		var variant = Objects.requireNonNull(this.variants.get(phase), "world shader used in wrong phase");
		this.drawResources = resources;
		this.activeVariant = variant;
		this.cachedTex0Resolved = false;
		this.cachedTex1Resolved = false;
		this.cachedTex2Resolved = false;
		this.cachedGlintResolved = false;

		try {
			var pipeline = override.getCachedPipeline(phase, depthFormat);
			if (pipeline == null) {
				var key = new PipelineKey(vanilla, override.vertexFormats(), depthFormat);
				pipeline = variant.pipelines.computeIfAbsent(key,
					unused -> this.prepare(variant, vanilla, override.vertexFormats(), phase, depthFormat, false));
				override.putCachedPipeline(phase, depthFormat, pipeline);
			}
			CapturedRenderingState.INSTANCE.setCurrentAlphaTest(this.alpha.reference());
			CapturedRenderingState.INSTANCE.setBlendMode(override.blendMode());
			CommonUniforms.writeDrawUniforms(variant.uniforms);

			if (variant.requiresSodiumPushConstants && pushConstants == null) {
				throw new IllegalStateException("missing Sodium push constants for " + this.name);
			}
			String[] resKeys = variant.uboResourceKeys;
			for (int i = 0; i < resKeys.length; i++) {
				Object buffer = resources.get(resKeys[i]);
				if (!(buffer instanceof GpuBufferSlice slice)) {
					throw new IllegalStateException("missing world UBO for " + this.name + ": " + resKeys[i]);
				}
				variant.resolvedUbos[i] = slice;
			}
			if (!GraphicsBackend.isVulkan()) {
				var bindings = variant.glUniformBuffers;
				bindings.clear();
				for (int i = 0; i < resKeys.length; i++) {
					var list = variant.glUboLists[i];
					list.set(0, variant.resolvedUbos[i]);
					bindings.put(variant.uboBlockNames[i], list);
				}
				this.uniformBuffers = bindings;
			}

			context.bindPipeline(pipeline);

			if (pushConstants != null) {
				context.pushConstants(pushConstants);
			}
		} finally {
			this.drawResources = Map.of();
			this.activeVariant = null;
			this.cachedTex0 = null;
			this.cachedTex1 = null;
			this.cachedTex2 = null;
			this.cachedGlint = null;
			this.uniformBuffers = Map.of();
			if (benchStart != 0L) {
				IrisBench.addTime(IrisBench.T_SHADER_APPLY, System.nanoTime() - benchStart);
			}
		}
	}

	public void prepare() {
		this.prepare(List.of(this.vertexFormat));
	}

	public void prepare(List<VertexFormat> formats) {
		if (this.closed) {
			throw new IllegalStateException("world program is closed: " + this.name);
		}

		var inputs = this.inputSources(formats);
		this.variants.forEach((phase, variant) -> this.prepareShader(variant, phase, inputs).attributes(formats));
	}

	public void preparePipelines(RenderPipeline pipeline) {
		if (this.closed) {
			throw new IllegalStateException("world program is closed: " + this.name);
		}
		var formats = Collections.unmodifiableList(new ArrayList<>(IrisVertexFormats.getExtendedFormats(pipeline)));
		this.variants.forEach((phase, variant) -> {
			var depth = this.parent.getWorldTargets().getFramebuffer(phase, this.name).getDepthView();
			GpuFormat depthFormat = depth == null ? null : depth.texture().getFormat();
			variant.pipelines.computeIfAbsent(new PipelineKey(pipeline, formats, depthFormat),
				_ -> this.prepare(variant, pipeline, formats, phase, depthFormat, true));
			if (depthFormat != null && phase != WorldRenderTargets.Phase.SHADOW) {
				variant.pipelines.computeIfAbsent(new PipelineKey(pipeline, formats, null),
					_ -> this.prepare(variant, pipeline, formats, phase, null, true));
			}
		});
	}

	private Map<PatchShaderType, String> inputSources(List<VertexFormat> formats) {
		if (GraphicsBackend.isOpenGL()) {
			formats = List.of(this.vertexFormat);
		}
		return this.inputSources.computeIfAbsent(Collections.unmodifiableList(new ArrayList<>(formats)),
			key -> WorldShaderTransformer.vertexInputs(this.sources, WorldShaderTransformer.availableFormats(key)));
	}

	private PreparedShader prepareShader(Variant variant, WorldRenderTargets.Phase phase, Map<PatchShaderType, String> inputs) {
		return variant.shaders.computeIfAbsent(inputs.get(PatchShaderType.VERTEX), unused -> {
			var outputs = this.parent.getWorldTargets().getAttachmentPlan(phase, this.name).program(this.name);
			var patched = TransformPatcher.patchProgram(this.name, inputs, variant.samplers, variant.uniforms,
				GraphicsBackend.isOpenGL() ? outputs.withoutRemapping() : outputs);
			var shader = Iris.getRenderBackend().createGraphicsShader(this.name, patched, variant.samplers, variant.uniforms);
			variant.uniforms.resolveLayout(shader.getSource().layout());
			variant.setLayout(shader.getSource().layout());

			return new PreparedShader(shader, new HashMap<>());
		});
	}

	private GraphicsPipeline prepare(Variant variant, RenderPipeline vanilla, List<VertexFormat> formats, WorldRenderTargets.Phase phase,
		GpuFormat depthFormat, boolean background) {
		var prepared = this.prepareShader(variant, phase, this.inputSources(formats));
		var attributes = prepared.attributes(formats);
		int fallbackBinding = WorldShaderTransformer.fallbackVertexBinding(formats);
		boolean needsFallback = attributes.stream().anyMatch(attribute -> attribute.binding() == fallbackBinding);

		if (needsFallback && this.zeroVertices == null) {
			var data = MemoryUtil.memAlloc(32);
			try {
				MemoryUtil.memSet(data, 0);
				this.zeroVertices = RenderSystem.getDevice()
					.createBuffer(() -> "Iris zero vertex attributes", GpuBuffer.USAGE_VERTEX, data);
			} finally {
				MemoryUtil.memFree(data);
			}
		}

		var outputs = this.parent.getWorldTargets().getAttachmentPlan(phase, this.name).program(this.name);
		BlendMode blend = this.blend(vanilla);
		var blends = this.directives == null ? outputs.remapBlends(Collections.nCopies(this.drawBuffers.length, blend)) : outputs.blends(
			this.directives, blend);
		var targets = this.parent.getWorldTargets().getFramebuffer(phase, this.name).getColorViews();

		return prepared.shader().createPipeline(
			new PipelineState(new FramebufferDescription(targets, depthFormat), blends,
				attributes, 0, vanilla, phase == WorldRenderTargets.Phase.SHADOW, needsFallback ? this.zeroVertices : null, formats,
				GraphicsBackend.isOpenGL() ? outputs.outputLocations() : null), background);
	}

	private BlendMode blend(RenderPipeline vanilla) {
		BlendMode blend = null;

		if (this.blendOverride != null) {
			blend = this.blendOverride.blendMode();
		} else if (!vanilla.getColorTargetStates().isEmpty()) {
			var state = vanilla.getColorTargetStates().getFirst();

			if (state != null && state.blendFunction().isPresent()) {
				var function = state.blendFunction().get();
				blend = new BlendMode(GlConst.toGl(function.color().sourceFactor()), GlConst.toGl(function.color().destFactor()),
					GlConst.toGl(function.alpha().sourceFactor()), GlConst.toGl(function.alpha().destFactor()));
			}
		}

		return blend;
	}

	@Override
	public void close() {
		if (this.closed) {
			return;
		}

		this.closed = true;
		this.overrides.clear();

		if (this.zeroVertices != null) {
			this.zeroVertices.close();
		}

		var backend = Iris.getRenderBackend();

		for (var variant : this.variants.values()) {
			variant.shaders.values().forEach(shader -> shader.shader().cancelCompilation());
			variant.uniforms.close();
			variant.pipelines.values().forEach(p -> backend.retire(p::close));
			variant.shaders.values().forEach(shader -> backend.retire(shader.shader()::close));
		}
	}

	public record OverrideKey(RenderPipeline source, FrontendRenderPipeline pipeline, List<VertexFormat> vertexFormats) {
	}

	public record PipelineKey(RenderPipeline pipeline, List<VertexFormat> vertexFormats, GpuFormat depthFormat) {
	}

	public record PreparedShader(GraphicsShader shader, Map<List<VertexFormat>, List<PipelineState.Attribute>> vertexAttributes) {
		private List<PipelineState.Attribute> attributes(List<VertexFormat> formats) {
			return this.vertexAttributes.computeIfAbsent(Collections.unmodifiableList(new ArrayList<>(formats)),
				key -> WorldShaderTransformer.attributes(this.shader.getSource().sources().get(PatchShaderType.VERTEX), key));
		}
	}

	public static class Variant {
		private final DrawUniforms uniforms;
		private final ProgramSamplers samplers;
		private final Map<PipelineKey, GraphicsPipeline> pipelines = new HashMap<>();
		private final Map<String, PreparedShader> shaders = new HashMap<>();
		private ShaderResourceLayout layout;
		private String[] uboBlockNames = new String[0];
		private String[] uboResourceKeys = new String[0];
		private GpuBufferSlice[] resolvedUbos = new GpuBufferSlice[0];
		private boolean requiresSodiumPushConstants;
		private final LinkedHashMap<String, List<GpuBufferSlice>> glUniformBuffers = new LinkedHashMap<>();
		private ArrayList<GpuBufferSlice>[] glUboLists = new ArrayList[0];

		public Variant(DrawUniforms uniforms, ProgramSamplers samplers, ShaderResourceLayout layout) {
			this.uniforms = uniforms;
			this.samplers = samplers;
			this.setLayout(layout);
		}

		@SuppressWarnings("unchecked")
		private void setLayout(ShaderResourceLayout layout) {
			this.layout = layout;
			var blocks = new ArrayList<String>();
			var keys = new ArrayList<String>();
			boolean sodiumPush = false;
			for (var block : layout.descriptors()) {
				if (block.kind() == ShaderResourceLayout.Kind.UNIFORM_BUFFER && !block.name().equals(ShaderResourceLayout.FRAME_BLOCK)) {
					if (block.name().equals("iris_SodiumPushConstants")) {
						sodiumPush = true;
					} else {
						blocks.add(block.name());
						keys.add(block.name().startsWith("iris_") ? block.name().substring(5) : block.name());
					}
				}
			}
			this.requiresSodiumPushConstants = sodiumPush;
			this.uboBlockNames = blocks.toArray(String[]::new);
			this.uboResourceKeys = keys.toArray(String[]::new);
			this.resolvedUbos = new GpuBufferSlice[blocks.size()];
			this.glUboLists = new ArrayList[blocks.size()];
			for (int i = 0; i < blocks.size(); i++) {
				var list = new ArrayList<GpuBufferSlice>(1);
				list.add(null);
				this.glUboLists[i] = list;
			}
		}
	}

}
