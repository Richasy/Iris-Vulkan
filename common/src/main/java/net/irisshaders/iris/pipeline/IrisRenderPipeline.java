package net.irisshaders.iris.pipeline;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout.UniformDescription;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import net.irisshaders.iris.backend.GraphicsPipeline;
import net.irisshaders.iris.gl.blending.BlendMode;
import net.irisshaders.iris.pipeline.programs.ExtendedShader;
import net.irisshaders.iris.targets.WorldRenderTargets;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class IrisRenderPipeline implements BackendRenderPipeline {
	private static final int PHASE_COUNT = WorldRenderTargets.Phase.values().length;
	private final ExtendedShader shader;
	private final RenderPipeline source;
	private final List<VertexFormat> vertexFormats;
	private final Map<String, UniformDescription> uniforms;
	private final boolean hasTexelBuffers;
	private final BlendMode blendMode;
	private final GraphicsPipeline[] cachedNoDepth = new GraphicsPipeline[PHASE_COUNT];
	private final GpuFormat[] cachedDepthFormats = new GpuFormat[PHASE_COUNT];
	private final GraphicsPipeline[] cachedWithDepth = new GraphicsPipeline[PHASE_COUNT];

	public IrisRenderPipeline(ExtendedShader shader, RenderPipeline source, List<VertexFormat> vertexFormats) {
		this(shader, source, vertexFormats, null);
	}

	public IrisRenderPipeline(ExtendedShader shader, RenderPipeline source, List<VertexFormat> vertexFormats, BlendMode blendMode) {
		this.shader = shader;
		this.source = source;
		this.vertexFormats = Collections.unmodifiableList(new ArrayList<>(vertexFormats));
		var map = uniforms(source);
		this.uniforms = Map.copyOf(map);
		boolean texels = false;
		for (var desc : map.values()) {
			if (desc.type() == UniformType.TEXEL_BUFFER) {
				texels = true;
				break;
			}
		}
		this.hasTexelBuffers = texels;
		this.blendMode = blendMode;
	}

	public ExtendedShader shader() {
		return this.shader;
	}

	public RenderPipeline source() {
		return this.source;
	}

	public List<VertexFormat> vertexFormats() {
		return this.vertexFormats;
	}

	public Map<String, UniformDescription> uniforms() {
		return this.uniforms;
	}

	public boolean hasTexelBuffers() {
		return this.hasTexelBuffers;
	}

	public BlendMode blendMode() {
		return this.blendMode;
	}

	public GraphicsPipeline getCachedPipeline(WorldRenderTargets.Phase phase, GpuFormat depthFormat) {
		int ord = phase.ordinal();
		if (depthFormat == null) {
			return this.cachedNoDepth[ord];
		}
		return this.cachedDepthFormats[ord] == depthFormat ? this.cachedWithDepth[ord] : null;
	}

	public void putCachedPipeline(WorldRenderTargets.Phase phase, GpuFormat depthFormat, GraphicsPipeline pipeline) {
		int ord = phase.ordinal();
		if (depthFormat == null) {
			this.cachedNoDepth[ord] = pipeline;
		} else {
			this.cachedDepthFormats[ord] = depthFormat;
			this.cachedWithDepth[ord] = pipeline;
		}
	}

	private static Map<String, UniformDescription> uniforms(RenderPipeline source) {
		var uniforms = new LinkedHashMap<String, UniformDescription>();

		for (var group : source.getBindGroupLayouts()) {
			for (var uniform : group.uniforms()) {
				uniforms.put(uniform.name(), uniform);
			}
		}

		return uniforms;
	}

	@Override
	public boolean isClosed() {
		return this.shader.isClosed();
	}

	@Override
	public void close() {
	}
}
