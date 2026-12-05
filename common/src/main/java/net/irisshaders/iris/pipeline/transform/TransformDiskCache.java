package net.irisshaders.iris.pipeline.transform;

import com.google.common.hash.HashCode;
import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import it.unimi.dsi.fastutil.ints.Int2IntMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.PipelineState;
import net.irisshaders.iris.gl.IrisLimits;
import net.irisshaders.iris.gl.blending.AlphaTest;
import net.irisshaders.iris.gl.state.ShaderAttributeInputs;
import net.irisshaders.iris.gl.texture.TextureType;
import net.irisshaders.iris.helpers.Tri;
import net.irisshaders.iris.pipeline.transform.parameter.ComputeParameters;
import net.irisshaders.iris.pipeline.transform.parameter.DHParameters;
import net.irisshaders.iris.pipeline.transform.parameter.GeometryInfoParameters;
import net.irisshaders.iris.pipeline.transform.parameter.Parameters;
import net.irisshaders.iris.pipeline.transform.parameter.SodiumParameters;
import net.irisshaders.iris.pipeline.transform.parameter.TextureStageParameters;
import net.irisshaders.iris.pipeline.transform.parameter.VanillaParameters;
import net.irisshaders.iris.samplers.SamplerBindingPlan;
import net.irisshaders.iris.samplers.SamplerHeapLayout;
import net.irisshaders.iris.shaderpack.texture.TextureStage;
import net.irisshaders.iris.vulkan.VulkanDiskCache;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.CRC32;

/**
 * Persistent disk cache for GLSL AST transformation stages (TransformPatcher, VulkanShaderPatcher, WorldShaderTransformer).
 * Uses length-delimited SHA-256 keys over all inputs + parameters + version salt, CRC32 integrity verification,
 * and asynchronous atomic writes so cold cache misses incur no main-thread disk I/O latency.
 */
public final class TransformDiskCache {
	private static final String CACHE_VERSION = "v1-glsl-transform-3";
	private static final int MAGIC = 0x49524743; // 'IRGC'
	private static final int FORMAT_VERSION = 1;
	private static final int MAX_ENTRY_BYTES = 16 * 1024 * 1024;
	private static final PatchShaderType[] STAGES = PatchShaderType.values();
	private static final ShaderResourceLayout.Kind[] KINDS = ShaderResourceLayout.Kind.values();
	private static final ShaderResourceLayout.Access[] ACCESSES = ShaderResourceLayout.Access.values();
	private static final SamplerHeapLayout.Type[] SAMPLER_TYPES = SamplerHeapLayout.Type.values();

	private static final Set<Path> IN_FLIGHT = ConcurrentHashMap.newKeySet();
	private static final ExecutorService WRITER = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "Iris GLSL disk cache writer");
		t.setDaemon(true);
		return t;
	});

	private TransformDiskCache() {
	}

	private static Path cacheDir() {
		return VulkanDiskCache.cacheRoot().resolve("glsl-cache").resolve(CACHE_VERSION);
	}

	private static Path entryPath(String prefix, HashCode hash) {
		String hex = hash.toString();
		return cacheDir().resolve(hex.substring(0, 2)).resolve(prefix + "_" + hex + ".bin");
	}

	public static HashCode hashStage1(boolean zZeroToOne, boolean shadow, boolean debugPrint, Parameters parameters,
		String vertex, String geometry, String tessControl, String tessEval, String fragment, String compute) {
		Hasher h = Hashing.sha256().newHasher();
		putString(h, CACHE_VERSION);
		putString(h, "stage1");
		h.putBoolean(IrisLimits.VK_CONFORMANCE);
		h.putBoolean(zZeroToOne);
		h.putBoolean(shadow);
		h.putBoolean(debugPrint);
		if (!putParameters(h, parameters)) {
			return null;
		}
		putString(h, vertex);
		putString(h, geometry);
		putString(h, tessControl);
		putString(h, tessEval);
		putString(h, fragment);
		putString(h, compute);
		return h.hash();
	}

	public static HashCode hashDiscover(Map<PatchShaderType, String> sources) {
		Hasher h = Hashing.sha256().newHasher();
		putString(h, CACHE_VERSION);
		putString(h, "discover");
		putStageMap(h, sources);
		return h.hash();
	}

	public static HashCode hashProgram(Map<PatchShaderType, String> sources, SamplerBindingPlan samplers, Int2IntMap buffers,
		Map<String, Integer> storageImages, List<Integer> outputs, int attachmentCount, Set<String> registered, UniformPlan uniforms, boolean vulkan) {
		Hasher h = Hashing.sha256().newHasher();
		putString(h, CACHE_VERSION);
		putString(h, "program");
		h.putBoolean(vulkan);
		putStageMap(h, sources);
		putSamplerBindingPlan(h, samplers);
		putInt2IntMap(h, buffers);
		if (storageImages == null || storageImages.isEmpty()) {
			h.putInt(0);
		} else {
			h.putInt(storageImages.size());
			storageImages.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
				putString(h, e.getKey());
				h.putInt(e.getValue());
			});
		}
		if (outputs == null) {
			h.putInt(-1);
		} else {
			h.putInt(outputs.size());
			for (int i = 0; i < outputs.size(); i++) {
				h.putInt(outputs.get(i));
			}
		}
		h.putInt(attachmentCount);
		putSortedStrings(h, registered);
		putUniformPlan(h, uniforms);
		return h.hash();
	}

	public static HashCode hashMatrix(String source, boolean intensity) {
		Hasher h = Hashing.sha256().newHasher();
		putString(h, CACHE_VERSION);
		putString(h, "matrix");
		putString(h, source);
		h.putBoolean(intensity);
		return h.hash();
	}

	public static HashCode hashVertexInputs(String source, Map<String, GpuFormat> available) {
		Hasher h = Hashing.sha256().newHasher();
		putString(h, CACHE_VERSION);
		putString(h, "vertexInputs");
		putString(h, source);
		var entries = new ArrayList<>(available.entrySet());
		entries.sort(Map.Entry.comparingByKey());
		h.putInt(entries.size());
		for (var e : entries) {
			putString(h, e.getKey());
			putString(h, e.getValue() == null ? null : e.getValue().name());
		}
		return h.hash();
	}

	public static HashCode hashAttributes(String source, List<VertexFormat> formats) {
		Hasher h = Hashing.sha256().newHasher();
		putString(h, CACHE_VERSION);
		putString(h, "attributes");
		putString(h, source);
		h.putInt(formats.size());
		for (int i = 0; i < formats.size(); i++) {
			var format = formats.get(i);
			if (format == null) {
				h.putInt(-1);
			} else {
				h.putInt(format.getVertexSize());
				h.putInt(format.getStepRate());
				var elements = format.getElements();
				h.putInt(elements.size());
				for (int j = 0; j < elements.size(); j++) {
					var el = elements.get(j);
					putString(h, el.name());
					putString(h, el.format().name());
					h.putInt(el.offset());
				}
			}
		}
		return h.hash();
	}

	public static Map<PatchShaderType, String> loadStage1(HashCode hash) {
		if (hash == null) return null;
		Path path = entryPath("s1", hash);
		byte[] payload = readVerifiedPayload(path);
		if (payload == null) return null;
		try (var in = new DataInputStream(new ByteArrayInputStream(payload))) {
			int count = in.readInt();
			if (count < 0 || count > STAGES.length) {
				deleteQuiet(path);
				return null;
			}
			var result = new EnumMap<PatchShaderType, String>(PatchShaderType.class);
			for (int i = 0; i < count; i++) {
				int ord = in.readInt();
				if (ord < 0 || ord >= STAGES.length) {
					deleteQuiet(path);
					return null;
				}
				result.put(STAGES[ord], readString(in));
			}
			return result;
		} catch (Exception e) {
			deleteQuiet(path);
			return null;
		}
	}

	public static void saveStage1(HashCode hash, Map<PatchShaderType, String> map) {
		if (hash == null || map == null) return;
		Path path = entryPath("s1", hash);
		if (Files.isRegularFile(path) || !IN_FLIGHT.add(path)) return;
		var copy = new EnumMap<PatchShaderType, String>(PatchShaderType.class);
		copy.putAll(map);
		WRITER.execute(() -> {
			try {
				var baos = new ByteArrayOutputStream(4096);
				try (var out = new DataOutputStream(baos)) {
					out.writeInt(copy.size());
					for (var entry : copy.entrySet()) {
						out.writeInt(entry.getKey().ordinal());
						writeString(out, entry.getValue());
					}
				}
				writeFramedAtomic(path, baos.toByteArray());
			} catch (Exception e) {
				Iris.logger.debug("Failed writing GLSL stage1 cache entry " + path, e);
			} finally {
				IN_FLIGHT.remove(path);
			}
		});
	}

	public static PatchedShader loadPatchedShader(String prefix, HashCode hash, SamplerBindingPlan samplers) {
		if (hash == null) return null;
		Path path = entryPath(prefix, hash);
		byte[] payload = readVerifiedPayload(path);
		if (payload == null) return null;
		try (var in = new DataInputStream(new ByteArrayInputStream(payload))) {
			int sourceCount = in.readInt();
			if (sourceCount < 0 || sourceCount > STAGES.length) {
				deleteQuiet(path);
				return null;
			}
			var sources = new EnumMap<PatchShaderType, String>(PatchShaderType.class);
			for (int i = 0; i < sourceCount; i++) {
				int ord = in.readInt();
				if (ord < 0 || ord >= STAGES.length) {
					deleteQuiet(path);
					return null;
				}
				String src = readString(in);
				if (src != null) {
					sources.put(STAGES[ord], src);
				}
			}
			ShaderResourceLayout layout = readLayout(in);
			int bitLen = in.readInt();
			BitSet written = null;
			if (bitLen >= 0) {
				byte[] bits = new byte[bitLen];
				in.readFully(bits);
				written = BitSet.valueOf(bits);
			}
			return new PatchedShader(sources, layout, samplers, written);
		} catch (Exception e) {
			deleteQuiet(path);
			return null;
		}
	}

	public static void savePatchedShader(String prefix, HashCode hash, PatchedShader shader) {
		if (hash == null || shader == null) return;
		Path path = entryPath(prefix, hash);
		if (Files.isRegularFile(path) || !IN_FLIGHT.add(path)) return;
		WRITER.execute(() -> {
			try {
				var baos = new ByteArrayOutputStream(8192);
				try (var out = new DataOutputStream(baos)) {
					var sources = shader.sources();
					out.writeInt(sources.size());
					for (var stage : STAGES) {
						String src = sources.get(stage);
						if (src != null) {
							out.writeInt(stage.ordinal());
							writeString(out, src);
						}
					}
					writeLayout(out, shader.layout());
					BitSet written = shader.writtenAttachments();
					if (written == null) {
						out.writeInt(-1);
					} else {
						byte[] bits = written.toByteArray();
						out.writeInt(bits.length);
						out.write(bits);
					}
				}
				writeFramedAtomic(path, baos.toByteArray());
			} catch (Exception e) {
				Iris.logger.debug("Failed writing GLSL patched shader cache entry " + path, e);
			} finally {
				IN_FLIGHT.remove(path);
			}
		});
	}

	public static String loadString(String prefix, HashCode hash) {
		if (hash == null) return null;
		Path path = entryPath(prefix, hash);
		byte[] payload = readVerifiedPayload(path);
		if (payload == null) return null;
		try (var in = new DataInputStream(new ByteArrayInputStream(payload))) {
			return readString(in);
		} catch (Exception e) {
			deleteQuiet(path);
			return null;
		}
	}

	public static void saveString(String prefix, HashCode hash, String value) {
		if (hash == null || value == null) return;
		Path path = entryPath(prefix, hash);
		if (Files.isRegularFile(path) || !IN_FLIGHT.add(path)) return;
		WRITER.execute(() -> {
			try {
				var baos = new ByteArrayOutputStream(Math.max(256, value.length() + 16));
				try (var out = new DataOutputStream(baos)) {
					writeString(out, value);
				}
				writeFramedAtomic(path, baos.toByteArray());
			} catch (Exception e) {
				Iris.logger.debug("Failed writing GLSL string cache entry " + path, e);
			} finally {
				IN_FLIGHT.remove(path);
			}
		});
	}

	public static List<PipelineState.Attribute> loadAttributes(HashCode hash) {
		if (hash == null) return null;
		Path path = entryPath("attr", hash);
		byte[] payload = readVerifiedPayload(path);
		if (payload == null) return null;
		try (var in = new DataInputStream(new ByteArrayInputStream(payload))) {
			int count = in.readInt();
			if (count < 0 || count > 1024) {
				deleteQuiet(path);
				return null;
			}
			var list = new ArrayList<PipelineState.Attribute>(count);
			for (int i = 0; i < count; i++) {
				int location = in.readInt();
				int binding = in.readInt();
				GpuFormat format = GpuFormat.valueOf(readString(in));
				int offset = in.readInt();
				String name = readString(in);
				list.add(new PipelineState.Attribute(location, binding, format, offset, name));
			}
			return List.copyOf(list);
		} catch (Exception e) {
			deleteQuiet(path);
			return null;
		}
	}

	public static void saveAttributes(HashCode hash, List<PipelineState.Attribute> attributes) {
		if (hash == null || attributes == null) return;
		Path path = entryPath("attr", hash);
		if (Files.isRegularFile(path) || !IN_FLIGHT.add(path)) return;
		WRITER.execute(() -> {
			try {
				var baos = new ByteArrayOutputStream(512);
				try (var out = new DataOutputStream(baos)) {
					out.writeInt(attributes.size());
					for (int i = 0; i < attributes.size(); i++) {
						var a = attributes.get(i);
						out.writeInt(a.location());
						out.writeInt(a.binding());
						writeString(out, a.format().name());
						out.writeInt(a.offset());
						writeString(out, a.name());
					}
				}
				writeFramedAtomic(path, baos.toByteArray());
			} catch (Exception e) {
				Iris.logger.debug("Failed writing GLSL attribute cache entry " + path, e);
			} finally {
				IN_FLIGHT.remove(path);
			}
		});
	}

	private static boolean putParameters(Hasher h, Parameters p) {
		if (p == null) {
			h.putByte((byte) 0);
			return true;
		}
		Class<?> cls = p.getClass();
		if (cls != VanillaParameters.class && cls != SodiumParameters.class
			&& cls != TextureStageParameters.class && cls != ComputeParameters.class
			&& cls != DHParameters.class) {
			return false;
		}
		h.putByte((byte) 1);
		putString(h, cls.getName());
		putString(h, p.patch == null ? null : p.patch.name());
		TextureStage stage = p.getTextureStage();
		putString(h, stage == null ? null : stage.name());
		putTextureMap(h, p.getTextureMap());
		putSortedStrings(h, p.getTextureOverrides());

		if (p instanceof GeometryInfoParameters g) {
			h.putBoolean(g.hasGeometry);
			h.putBoolean(g.hasTesselation);
		}
		if (p instanceof VanillaParameters v) {
			putAlphaTest(h, v.alpha);
			h.putBoolean(v.hasChunkOffset);
			h.putBoolean(v.isLines());
			h.putBoolean(v.isClouds());
			putAttributeInputs(h, v.inputs);
		} else if (p instanceof SodiumParameters s) {
			putAlphaTest(h, s.alpha);
			h.putBoolean(s.shadow);
		}
		return true;
	}

	private static void putAlphaTest(Hasher h, AlphaTest alpha) {
		if (alpha == null) {
			h.putByte((byte) 0);
		} else {
			h.putByte((byte) 1);
			putString(h, alpha.function() == null ? null : alpha.function().name());
			h.putInt(Float.floatToIntBits(alpha.reference()));
		}
	}

	private static void putAttributeInputs(Hasher h, ShaderAttributeInputs inputs) {
		if (inputs == null) {
			h.putByte((byte) 0);
			return;
		}
		h.putByte((byte) 1);
		h.putBoolean(inputs.isIE());
		h.putBoolean(inputs.hasColor());
		h.putBoolean(inputs.hasTex());
		h.putBoolean(inputs.hasOverlay());
		h.putBoolean(inputs.hasLight());
		h.putBoolean(inputs.hasNormal());
		h.putBoolean(inputs.isNewLines());
		h.putBoolean(inputs.isGlint());
		h.putBoolean(inputs.isSpecialGlint());
		h.putBoolean(inputs.isText());
		h.putInt(inputs.getEntityComponents());
	}

	private static void putTextureMap(Hasher h, Object2ObjectMap<Tri<String, TextureType, TextureStage>, String> map) {
		if (map == null) {
			h.putInt(-1);
			return;
		}
		var list = new ArrayList<String[]>(map.size());
		for (var e : map.object2ObjectEntrySet()) {
			var k = e.getKey();
			list.add(new String[]{
				k.first() == null ? "" : k.first(),
				k.second() == null ? "" : k.second().name(),
				k.third() == null ? "" : k.third().name(),
				e.getValue() == null ? "" : e.getValue()
			});
		}
		list.sort((a, b) -> {
			for (int i = 0; i < 4; i++) {
				int cmp = a[i].compareTo(b[i]);
				if (cmp != 0) return cmp;
			}
			return 0;
		});
		h.putInt(list.size());
		for (int i = 0; i < list.size(); i++) {
			String[] row = list.get(i);
			for (int j = 0; j < 4; j++) {
				putString(h, row[j]);
			}
		}
	}

	private static void putStageMap(Hasher h, Map<PatchShaderType, String> sources) {
		for (PatchShaderType stage : STAGES) {
			putString(h, sources.get(stage));
		}
	}

	private static void putSortedStrings(Hasher h, Set<String> set) {
		if (set == null) {
			h.putInt(-1);
			return;
		}
		String[] arr = set.toArray(String[]::new);
		Arrays.sort(arr);
		h.putInt(arr.length);
		for (int i = 0; i < arr.length; i++) {
			putString(h, arr[i]);
		}
	}

	private static void putInt2IntMap(Hasher h, Int2IntMap map) {
		if (map == null) {
			h.putInt(-1);
			return;
		}
		int[] keys = map.keySet().toIntArray();
		Arrays.sort(keys);
		h.putInt(keys.length);
		for (int k : keys) {
			h.putInt(k);
			h.putInt(map.get(k));
		}
	}

	private static void putSamplerBindingPlan(Hasher h, SamplerBindingPlan plan) {
		if (plan == null) {
			h.putByte((byte) 0);
			return;
		}
		h.putByte((byte) 1);
		var vkHeap = plan.vulkanHeap();
		h.putInt(vkHeap.samplers());
		h.putInt(vkHeap.images());
		h.putInt(vkHeap.buffers());
		putHeapMap(h, plan.heap().heaps());
		putHeapMap(h, plan.heap().drawHeaps());

		var bindings = plan.bindings();
		h.putInt(bindings.size());
		// bindings is already a TreeMap in SamplerBindingPlan
		for (var e : bindings.entrySet()) {
			putString(h, e.getKey());
			var slots = e.getValue();
			h.putInt(slots.size());
			for (int i = 0; i < slots.size(); i++) {
				putSlot(h, slots.get(i));
			}
		}

		var descs = new ArrayList<>(plan.descriptors().entrySet());
		descs.sort(Comparator.comparingInt((Map.Entry<SamplerHeapLayout.Slot, SamplerBindingPlan.DescriptorIndices> e) -> e.getKey().type().ordinal())
			.thenComparingInt(e -> e.getKey().index())
			.thenComparing(e -> e.getKey().key()));
		h.putInt(descs.size());
		for (int i = 0; i < descs.size(); i++) {
			var e = descs.get(i);
			putSlot(h, e.getKey());
			h.putInt(e.getValue().image());
			h.putInt(e.getValue().sampler());
		}
	}

	private static void putHeapMap(Hasher h, Map<SamplerHeapLayout.Type, List<SamplerHeapLayout.Slot>> map) {
		for (var type : SAMPLER_TYPES) {
			var slots = map.get(type);
			if (slots == null) {
				h.putInt(-1);
			} else {
				h.putInt(slots.size());
				for (int i = 0; i < slots.size(); i++) {
					putSlot(h, slots.get(i));
				}
			}
		}
	}

	private static void putSlot(Hasher h, SamplerHeapLayout.Slot slot) {
		h.putInt(slot.type().ordinal());
		h.putInt(slot.index());
		putString(h, slot.key().resource());
		putString(h, slot.key().sampler());
	}

	private static void putUniformPlan(Hasher h, UniformPlan plan) {
		if (plan == null) {
			h.putByte((byte) 0);
			return;
		}
		h.putByte((byte) 1);
		putString(h, plan.profile().name());
		putSortedStrings(h, plan.draw());
		putLayout(h, plan.frame());
	}

	private static void putLayout(Hasher h, ShaderResourceLayout layout) {
		if (layout == null) {
			h.putByte((byte) 0);
			return;
		}
		h.putByte((byte) 1);
		h.putInt(layout.uniformBufferSize());
		putUniformMap(h, layout.uniforms());
		putUniformMap(h, layout.pushUniforms());
		var descs = layout.descriptors();
		h.putInt(descs.size());
		for (int i = 0; i < descs.size(); i++) {
			var d = descs.get(i);
			putString(h, d.name());
			h.putInt(d.kind().ordinal());
			putString(h, d.type());
			h.putInt(d.count());
			h.putInt(d.set());
			h.putInt(d.binding());
			h.putBoolean(d.originalBinding() != null);
			if (d.originalBinding() != null) {
				h.putInt(d.originalBinding());
			}
			h.putInt(stageMask(d.stages()));
			h.putInt(d.access().ordinal());
		}
	}

	private static void putUniformMap(Hasher h, Map<String, ShaderResourceLayout.Uniform> map) {
		var entries = new ArrayList<>(map.entrySet());
		entries.sort(Map.Entry.comparingByKey());
		h.putInt(entries.size());
		for (int i = 0; i < entries.size(); i++) {
			var e = entries.get(i);
			putString(h, e.getKey());
			var u = e.getValue();
			h.putInt(u.offset());
			var t = u.type();
			putString(h, t.glsl());
			h.putInt(t.scalarBytes());
			h.putInt(t.columns());
			h.putInt(t.rows());
			var dims = t.dimensions();
			h.putInt(dims.size());
			for (int j = 0; j < dims.size(); j++) {
				h.putInt(dims.get(j));
			}
		}
	}

	private static void putString(Hasher h, String s) {
		if (s == null) {
			h.putInt(-1);
		} else {
			byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
			h.putInt(bytes.length);
			h.putBytes(bytes);
		}
	}

	private static int stageMask(Set<PatchShaderType> stages) {
		int mask = 0;
		for (var s : stages) {
			mask |= 1 << s.ordinal();
		}
		return mask;
	}

	private static Set<PatchShaderType> decodeStageMask(int mask) {
		var set = EnumSet.noneOf(PatchShaderType.class);
		for (var s : STAGES) {
			if ((mask & (1 << s.ordinal())) != 0) {
				set.add(s);
			}
		}
		return set;
	}

	private static void writeLayout(DataOutputStream out, ShaderResourceLayout layout) throws IOException {
		if (layout == null) {
			out.writeBoolean(false);
			return;
		}
		out.writeBoolean(true);
		out.writeInt(layout.uniformBufferSize());
		writeUniformMap(out, layout.uniforms());
		writeUniformMap(out, layout.pushUniforms());
		var descs = layout.descriptors();
		out.writeInt(descs.size());
		for (int i = 0; i < descs.size(); i++) {
			var d = descs.get(i);
			writeString(out, d.name());
			out.writeInt(d.kind().ordinal());
			writeString(out, d.type());
			out.writeInt(d.count());
			out.writeInt(d.set());
			out.writeInt(d.binding());
			if (d.originalBinding() == null) {
				out.writeBoolean(false);
			} else {
				out.writeBoolean(true);
				out.writeInt(d.originalBinding());
			}
			out.writeInt(stageMask(d.stages()));
			out.writeInt(d.access().ordinal());
		}
	}

	private static ShaderResourceLayout readLayout(DataInputStream in) throws IOException {
		if (!in.readBoolean()) {
			return null;
		}
		int uboSize = in.readInt();
		var uniforms = readUniformMap(in);
		var pushUniforms = readUniformMap(in);
		int descCount = in.readInt();
		var descs = new ArrayList<ShaderResourceLayout.Descriptor>(descCount);
		for (int i = 0; i < descCount; i++) {
			String name = readString(in);
			var kind = KINDS[in.readInt()];
			String type = readString(in);
			int count = in.readInt();
			int set = in.readInt();
			int binding = in.readInt();
			Integer originalBinding = in.readBoolean() ? in.readInt() : null;
			var stages = decodeStageMask(in.readInt());
			var access = ACCESSES[in.readInt()];
			descs.add(new ShaderResourceLayout.Descriptor(name, kind, type, count, set, binding, originalBinding, stages, access));
		}
		return new ShaderResourceLayout(uboSize, uniforms, descs, pushUniforms);
	}

	private static void writeUniformMap(DataOutputStream out, Map<String, ShaderResourceLayout.Uniform> map) throws IOException {
		out.writeInt(map.size());
		for (var e : map.entrySet()) {
			writeString(out, e.getKey());
			var u = e.getValue();
			out.writeInt(u.offset());
			var t = u.type();
			writeString(out, t.glsl());
			out.writeInt(t.scalarBytes());
			out.writeInt(t.columns());
			out.writeInt(t.rows());
			var dims = t.dimensions();
			out.writeInt(dims.size());
			for (int i = 0; i < dims.size(); i++) {
				out.writeInt(dims.get(i));
			}
		}
	}

	private static Map<String, ShaderResourceLayout.Uniform> readUniformMap(DataInputStream in) throws IOException {
		int count = in.readInt();
		var map = new LinkedHashMap<String, ShaderResourceLayout.Uniform>(count);
		for (int i = 0; i < count; i++) {
			String name = readString(in);
			int offset = in.readInt();
			String glsl = readString(in);
			int scalarBytes = in.readInt();
			int columns = in.readInt();
			int rows = in.readInt();
			int dimCount = in.readInt();
			var dims = new ArrayList<Integer>(dimCount);
			for (int j = 0; j < dimCount; j++) {
				dims.add(in.readInt());
			}
			map.put(name, new ShaderResourceLayout.Uniform(offset, new Std140Type(glsl, scalarBytes, columns, rows, dims)));
		}
		return map;
	}

	private static void writeString(DataOutputStream out, String s) throws IOException {
		if (s == null) {
			out.writeInt(-1);
		} else {
			byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
			out.writeInt(bytes.length);
			out.write(bytes);
		}
	}

	private static String readString(DataInputStream in) throws IOException {
		int len = in.readInt();
		if (len < 0) {
			return null;
		}
		if (len > MAX_ENTRY_BYTES) {
			throw new IOException("corrupt string length: " + len);
		}
		byte[] bytes = new byte[len];
		in.readFully(bytes);
		return new String(bytes, StandardCharsets.UTF_8);
	}

	private static byte[] readVerifiedPayload(Path path) {
		if (!Files.isRegularFile(path)) {
			return null;
		}
		try {
			long size = Files.size(path);
			if (size < 16 || size > MAX_ENTRY_BYTES) {
				deleteQuiet(path);
				return null;
			}
			byte[] raw = Files.readAllBytes(path);
			if (raw.length < 16) {
				deleteQuiet(path);
				return null;
			}
			int magic = readIntBE(raw, 0);
			int version = readIntBE(raw, 4);
			int payloadLen = readIntBE(raw, 8);
			if (magic != MAGIC || version != FORMAT_VERSION || payloadLen < 0 || payloadLen != raw.length - 16) {
				deleteQuiet(path);
				return null;
			}
			int storedCrc = readIntBE(raw, raw.length - 4);
			CRC32 crc = new CRC32();
			crc.update(raw, 0, raw.length - 4);
			if ((int) crc.getValue() != storedCrc) {
				deleteQuiet(path);
				return null;
			}
			return Arrays.copyOfRange(raw, 12, 12 + payloadLen);
		} catch (Exception e) {
			deleteQuiet(path);
			return null;
		}
	}

	private static void writeFramedAtomic(Path target, byte[] payload) throws IOException {
		if (payload.length > MAX_ENTRY_BYTES - 16) {
			return;
		}
		byte[] framed = new byte[12 + payload.length + 4];
		writeIntBE(framed, 0, MAGIC);
		writeIntBE(framed, 4, FORMAT_VERSION);
		writeIntBE(framed, 8, payload.length);
		System.arraycopy(payload, 0, framed, 12, payload.length);
		CRC32 crc = new CRC32();
		crc.update(framed, 0, framed.length - 4);
		writeIntBE(framed, framed.length - 4, (int) crc.getValue());

		Path parent = target.getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
		Path tmp = target.resolveSibling(target.getFileName() + ".tmp." + ProcessHandle.current().pid() + "." + Thread.currentThread().threadId());
		try {
			Files.write(tmp, framed);
			try {
				Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (IOException ignored) {
				Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
			}
		} finally {
			deleteQuiet(tmp);
		}
	}

	private static int readIntBE(byte[] b, int off) {
		return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16) | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
	}

	private static void writeIntBE(byte[] b, int off, int v) {
		b[off] = (byte) (v >>> 24);
		b[off + 1] = (byte) (v >>> 16);
		b[off + 2] = (byte) (v >>> 8);
		b[off + 3] = (byte) v;
	}

	private static void deleteQuiet(Path path) {
		try {
			Files.deleteIfExists(path);
		} catch (IOException ignored) {
		}
	}
}
