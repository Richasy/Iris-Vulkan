package net.irisshaders.iris.uniforms.buffer;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.irisshaders.iris.gl.uniform.UniformType;
import net.irisshaders.iris.gl.uniform.UniformUpdateFrequency;
import net.irisshaders.iris.pipeline.GraphicsBackend;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.pipeline.transform.Std140Type;
import net.irisshaders.iris.pipeline.transform.UniformPlan;

import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

/** Per-program draw values: Vulkan push constants or OpenGL loose uniforms. */
public class DrawUniforms extends UniformValues {
	private final Set<String> draw = new HashSet<>();
	private final UniformPlan.Profile profile;
	private FrameUniforms frame;
	private Supplier<Map<String, List<GpuBufferSlice>>> uniformBuffers = Map::of;
	private Function<String, GpuBufferSlice> singleUniformBufferLookup;

	// Pre-resolved byte offsets for the 8 common per-draw uniforms (-1 when unused by the shader).
	private int atlasSizeOffset = -1;
	private int entityIdOffset = -1;
	private int irisCurrentAlphaTestOffset = -1;
	private int alphaTestRefOffset = -1;
	private int renderStageOffset = -1;
	private int gtextureIdOffset = -1;
	private int gtextureSizeOffset = -1;
	private int blendFuncOffset = -1;

	public DrawUniforms(ShaderResourceLayout layout) {
		this(layout, UniformPlan.Profile.STANDARD);
	}

	public DrawUniforms(ShaderResourceLayout layout, UniformPlan.Profile profile) {
		super(layout);
		this.profile = profile;
		this.cacheCommonOffsets();
	}

	public void useFrameUniforms(FrameUniforms frame) {
		this.frame = frame;
	}

	public FrameUniforms frameUniforms() {
		return this.frame;
	}

	public void setUniformBuffers(Supplier<Map<String, List<GpuBufferSlice>>> buffers) {
		this.uniformBuffers = buffers;
	}

	public void setSingleUniformBufferLookup(Function<String, GpuBufferSlice> lookup) {
		this.singleUniformBufferLookup = lookup;
	}

	public GpuBufferSlice singleUniformBuffer(String name) {
		return this.singleUniformBufferLookup != null ? this.singleUniformBufferLookup.apply(name) : null;
	}

	public Map<String, List<GpuBufferSlice>> uniformBuffers() {
		return this.uniformBuffers.get();
	}

	public UniformPlan plan() {
		return new UniformPlan(this.frame == null ? null : this.frame.getLayout(), this.draw, this.profile);
	}

	private boolean isFrame(String name) {
		return this.frame != null && this.frame.getLayout().uniforms().containsKey(name) && !this.draw.contains(name);
	}

	public void drawUniform(String name, UniformType type) {
		this.draw.add(name);
		this.externallyManagedUniform(name, type);
	}

	@Override
	public boolean isRegistered(String name) {
		return super.isRegistered(name) || this.isFrame(name);
	}

	@Override
	public Set<String> registeredUniforms() {
		var names = new HashSet<>(super.registeredUniforms());
		if (this.frame != null) {
			names.addAll(this.frame.getLayout().uniforms().keySet());
		}
		return Set.copyOf(names);
	}

	@Override
	protected UniformValues register(UniformUpdateFrequency frequency, String name, String expected, IntConsumer writer) {
		return this.isFrame(name) ? this : super.register(frequency, name, expected, writer);
	}

	@Override
	public void resolveLayout(ShaderResourceLayout layout) {
		if (GraphicsBackend.isVulkan()) {
			int size = layout.pushUniforms().values().stream().mapToInt(value -> value.offset() + value.type().std430Size()).max().orElse(0);
			super.resolveLayout(new ShaderResourceLayout(size, layout.pushUniforms(), List.of()));
		} else {
			super.resolveLayout(new ShaderResourceLayout(layout.uniformBufferSize(), layout.uniforms(), List.of()));
		}
		this.cacheCommonOffsets();
	}

	private void cacheCommonOffsets() {
		var uniforms = this.getLayout().uniforms();
		this.atlasSizeOffset = offsetOf(uniforms, "atlasSize");
		this.entityIdOffset = offsetOf(uniforms, "entityId");
		this.irisCurrentAlphaTestOffset = offsetOf(uniforms, "iris_currentAlphaTest");
		this.alphaTestRefOffset = offsetOf(uniforms, "alphaTestRef");
		this.renderStageOffset = offsetOf(uniforms, "renderStage");
		this.gtextureIdOffset = offsetOf(uniforms, "gtextureId");
		this.gtextureSizeOffset = offsetOf(uniforms, "gtextureSize");
		this.blendFuncOffset = offsetOf(uniforms, "blendFunc");
	}

	private static int offsetOf(Map<String, ShaderResourceLayout.Uniform> uniforms, String name) {
		var u = uniforms.get(name);
		return u == null ? -1 : u.offset();
	}

	public void writeCommonDrawUniforms(int atlasW, int atlasH, int entityId, float alphaTest, int renderStage,
		int gtexId, int gtexW, int gtexH, int blendSrcRgb, int blendDstRgb, int blendSrcAlpha, int blendDstAlpha) {
		var buf = this.rawData();
		if (this.atlasSizeOffset >= 0) {
			buf.putInt(this.atlasSizeOffset, atlasW);
			buf.putInt(this.atlasSizeOffset + 4, atlasH);
		}
		if (this.entityIdOffset >= 0) {
			buf.putInt(this.entityIdOffset, entityId);
		}
		if (this.irisCurrentAlphaTestOffset >= 0) {
			buf.putFloat(this.irisCurrentAlphaTestOffset, alphaTest);
		}
		if (this.alphaTestRefOffset >= 0) {
			buf.putFloat(this.alphaTestRefOffset, alphaTest);
		}
		if (this.renderStageOffset >= 0) {
			buf.putInt(this.renderStageOffset, renderStage);
		}
		if (this.gtextureIdOffset >= 0) {
			buf.putInt(this.gtextureIdOffset, gtexId);
		}
		if (this.gtextureSizeOffset >= 0) {
			buf.putInt(this.gtextureSizeOffset, gtexW);
			buf.putInt(this.gtextureSizeOffset + 4, gtexH);
		}
		if (this.blendFuncOffset >= 0) {
			buf.putInt(this.blendFuncOffset, blendSrcRgb);
			buf.putInt(this.blendFuncOffset + 4, blendDstRgb);
			buf.putInt(this.blendFuncOffset + 8, blendSrcAlpha);
			buf.putInt(this.blendFuncOffset + 12, blendDstAlpha);
		}
	}

	@Override
	protected int uniformSize(Std140Type type) {
		return GraphicsBackend.isVulkan() ? type.std430Size() : type.size();
	}

	public ByteBuffer pushConstants() {
		return this.data();
	}

	public void evaluateLocalValues(long tick, long frame) {
		this.update(tick, frame);
	}
}
