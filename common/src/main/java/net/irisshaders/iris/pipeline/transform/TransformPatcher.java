package net.irisshaders.iris.pipeline.transform;

import com.mojang.blaze3d.systems.RenderSystem;
import io.github.douira.glsl_transformer.ast.node.Profile;
import io.github.douira.glsl_transformer.ast.node.TranslationUnit;
import io.github.douira.glsl_transformer.ast.node.Version;
import io.github.douira.glsl_transformer.ast.node.VersionStatement;
import io.github.douira.glsl_transformer.ast.print.PrintType;
import io.github.douira.glsl_transformer.ast.query.Root;
import io.github.douira.glsl_transformer.ast.query.RootSupplier;
import io.github.douira.glsl_transformer.ast.transform.EnumASTTransformer;
import io.github.douira.glsl_transformer.ast.transform.SingleASTTransformer;
import io.github.douira.glsl_transformer.ast.transform.TransformationException;
import io.github.douira.glsl_transformer.parser.ParsingException;
import io.github.douira.glsl_transformer.token_filter.ChannelFilter;
import io.github.douira.glsl_transformer.token_filter.TokenChannel;
import io.github.douira.glsl_transformer.token_filter.TokenFilter;
import io.github.douira.glsl_transformer.util.LRUCache;
import it.unimi.dsi.fastutil.ints.Int2IntMap;
import it.unimi.dsi.fastutil.ints.Int2IntMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.gl.IrisLimits;
import net.irisshaders.iris.gl.blending.AlphaTest;
import net.irisshaders.iris.gl.shader.ShaderCompileException;
import net.irisshaders.iris.gl.shader.ShaderType;
import net.irisshaders.iris.gl.state.ShaderAttributeInputs;
import net.irisshaders.iris.gl.texture.TextureType;
import net.irisshaders.iris.helpers.Tri;
import net.irisshaders.iris.pipeline.GraphicsBackend;
import net.irisshaders.iris.pipeline.transform.parameter.ComputeParameters;
import net.irisshaders.iris.pipeline.transform.parameter.DHParameters;
import net.irisshaders.iris.pipeline.transform.parameter.Parameters;
import net.irisshaders.iris.pipeline.transform.parameter.SodiumParameters;
import net.irisshaders.iris.pipeline.transform.parameter.TextureStageParameters;
import net.irisshaders.iris.pipeline.transform.parameter.VanillaParameters;
import net.irisshaders.iris.pipeline.transform.transformer.CommonTransformer;
import net.irisshaders.iris.pipeline.transform.transformer.CompatibilityTransformer;
import net.irisshaders.iris.pipeline.transform.transformer.CompositeCoreTransformer;
import net.irisshaders.iris.pipeline.transform.transformer.CompositeTransformer;
import net.irisshaders.iris.pipeline.transform.transformer.DHGenericTransformer;
import net.irisshaders.iris.pipeline.transform.transformer.DHTerrainTransformer;
import net.irisshaders.iris.pipeline.transform.transformer.DepthTransformer;
import net.irisshaders.iris.pipeline.transform.transformer.GlintTransformer;
import net.irisshaders.iris.pipeline.transform.transformer.LayoutTransformer;
import net.irisshaders.iris.pipeline.transform.transformer.SodiumCoreTransformer;
import net.irisshaders.iris.pipeline.transform.transformer.SodiumTransformer;
import net.irisshaders.iris.pipeline.transform.transformer.TextureTransformer;
import net.irisshaders.iris.pipeline.transform.transformer.VanillaCoreTransformer;
import net.irisshaders.iris.pipeline.transform.transformer.VanillaTransformer;
import net.irisshaders.iris.pipeline.transform.vulkan.VulkanResourceTransformer;
import net.irisshaders.iris.pipeline.transform.vulkan.VulkanShaderPatcher;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.samplers.SamplerBindingPlan;
import net.irisshaders.iris.shaderpack.texture.TextureStage;
import net.irisshaders.iris.targets.ColorAttachmentPlan;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import org.antlr.v4.runtime.Token;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The transform patcher (triforce 2) uses glsl-transformer's ASTTransformer to
 * do shader transformation.
 * <p>
 * The TransformPatcher does caching on the source string and associated
 * parameters. For this to work, all objects contained in a parameter must have
 * an equals method and they must never be changed after having been used for
 * patching. Since the cache also contains the source string, it doesn't need to
 * be disabled when developing shaderpacks. However, when changes are made to
 * the patcher, the cache should be disabled with {@link #useCache}.
 * <p>
 * NOTE: This patcher expects (and ensures) that the string doesn't contain any
 * (!) preprocessor directives. The only allowed ones are #extension and #pragma
 * as they are considered "parsed" directives. If any other directive appears in
 * the string, it will throw.
 */
public class TransformPatcher {
	// TODO: Only do the NewLines patches if the source code isn't from
	// gbuffers_lines (what does this mean?)
	static final TokenFilter<Parameters> parseTokenFilter = new ChannelFilter<>(TokenChannel.PREPROCESSOR) {
		@Override
		public boolean isTokenAllowed(Token token) {
			if (!super.isTokenAllowed(token)) {
				throw new IllegalArgumentException(
					"Unparsed preprocessor directives such as '" + token.getText() + "' may not be present at this stage of shader processing!");
			}
			return true;
		}
	};
	private static final boolean useCache = true;
	private static final Map<CacheKey, Map<PatchShaderType, String>> cache = new LRUCache<>(400);
	private static final Map<ProgramCacheKey, PatchedShader> programCache = new LRUCache<>(256);
	private static final List<String> internalPrefixes = List.of("iris_", "irisMain", "moj_import");
	private static final Pattern versionPattern = Pattern.compile("#version\\s+(\\d+)", Pattern.DOTALL);
	private static volatile EnumASTTransformer<Parameters, PatchShaderType> transformer;
	static Logger LOGGER = LogManager.getLogger(TransformPatcher.class);

	private static EnumASTTransformer<Parameters, PatchShaderType> getTransformer() {
		var instance = transformer;
		if (instance != null) {
			return instance;
		}
		synchronized (TransformPatcher.class) {
			if (transformer != null) {
				return transformer;
			}
			var created = new EnumASTTransformer<Parameters, PatchShaderType>(PatchShaderType.class) {
			{
				setRootSupplier(RootSupplier.PREFIX_UNORDERED_ED_EXACT);
				setParsingCacheStrategy(ParsingCacheStrategy.TWO_TIER);
			}

			@Override
			public TranslationUnit parseTranslationUnit(Root rootInstance, String input) {
				// parse #version directive using an efficient regex before parsing so that the
				// parser can be set to the correct version
				Matcher matcher = versionPattern.matcher(input);
				if (!matcher.find()) {
					throw new IllegalArgumentException(
						"No #version directive found in source code! See debugging.md for more information.");
				}
				this.getLexer().version = Version.fromNumber(Integer.parseInt(matcher.group(1)));

				return super.parseTranslationUnit(rootInstance, input);
			}
		};
		created.setTransformation((trees, parameters) -> {
			for (PatchShaderType type : PatchShaderType.values()) {
				TranslationUnit tree = trees.get(type);
				if (tree == null) {
					continue;
				}
				tree.outputOptions.enablePrintInfo();

				parameters.type = type;
				Root root = tree.getRoot();

				// check for illegal references to internal Iris shader interfaces
				internalPrefixes.stream().flatMap(root.getPrefixIdentifierIndex()::prefixQueryFlat).findAny().ifPresent(id -> {
					throw new IllegalArgumentException("unsupported internal shader reference: " + id.getName());
				});

				root.indexBuildSession(() -> {
					VersionStatement versionStatement = tree.getVersionStatement();
					if (versionStatement == null) {
						throw new IllegalStateException("missing shader version");
					}
					Profile profile = versionStatement.profile;
					Version version = versionStatement.version;
					if (Objects.requireNonNull(
						parameters.patch) == Patch.COMPUTE) {// we can assume the version is at least 400 because it's a compute shader
						versionStatement.profile = Profile.CORE;
						CommonTransformer.transform(created, tree, root, parameters, true);
					} else {// handling of Optifine's special core profile mode
						boolean isLine = (parameters.patch == Patch.VANILLA && ((VanillaParameters) parameters).isLines());

						if (profile == Profile.CORE || version.number >= 150 && profile == null || isLine) {
							// patch the version number to at least 330
							if (version.number < 330) {
								versionStatement.version = Version.GLSL33;
							}

							switch (parameters.patch) {
								case COMPOSITE:
									CompositeCoreTransformer.transform(created, tree, root, parameters);
									break;
								case SODIUM:
									SodiumParameters sodiumParameters = (SodiumParameters) parameters;
									SodiumCoreTransformer.transform(created, tree, root, sodiumParameters);
									break;
								case VANILLA:
									VanillaCoreTransformer.transform(created, tree, root, (VanillaParameters) parameters);
									break;
								default:
									throw new UnsupportedOperationException("Unknown patch type: " + parameters.patch);
							}

							if (parameters.type == PatchShaderType.FRAGMENT) {
								CompatibilityTransformer.transformFragmentCore(created, tree, root, parameters);
							}
						} else {
							// patch the version number to at least 330
							if (version.number < 330) {
								versionStatement.version = Version.GLSL33;
							}
							versionStatement.profile = Profile.CORE;

							switch (parameters.patch) {
								case COMPOSITE:
									CompositeTransformer.transform(created, tree, root, parameters);
									break;
								case SODIUM:
									SodiumParameters sodiumParameters = (SodiumParameters) parameters;
									SodiumTransformer.transform(created, tree, root, sodiumParameters);
									break;
								case VANILLA:
									VanillaTransformer.transform(created, tree, root, (VanillaParameters) parameters);
									break;
								case DH_TERRAIN:
								case DH_TERRAIN_SEEMORE_OPAQUE:
								case DH_TERRAIN_SEEMORE_TRANSLUCENT:
									DHTerrainTransformer.transform(created, tree, root, parameters);
									break;
								case DH_GENERIC:
									DHGenericTransformer.transform(created, tree, root, parameters);
									break;
								default:
									throw new UnsupportedOperationException("Unknown patch type: " + parameters.patch);
							}
						}
					}
					CommonTransformer.transformTextureFunctions(created, root);
					GlintTransformer.transform(created, tree, root, parameters);
					TextureTransformer.transform(created, tree, root, parameters.getTextureStage(), parameters.getTextureMap());
					CommonTransformer.transformDepth(created, tree, root, parameters);
					CompatibilityTransformer.transformEach(created, tree, root, parameters);
				});
			}

			if (parameters.patch == Patch.DH_TERRAIN
				|| parameters.patch == Patch.DH_TERRAIN_SEEMORE_OPAQUE
				|| parameters.patch == Patch.DH_TERRAIN_SEEMORE_TRANSLUCENT) {
				DHTerrainTransformer.transformGrouped(created, trees);
			}
			GlintTransformer.transformGrouped(created, trees, parameters);

			// the compatibility transformer does a grouped transformation
			CompatibilityTransformer.transformGrouped(created, trees, parameters);

			if (IrisLimits.VK_CONFORMANCE) {
				LayoutTransformer.transformGrouped(created, trees, true);
				VulkanResourceTransformer.transform(created, trees);
			}
			CommonTransformer.transformDepthPosition(created, trees, parameters);
		});
		created.setTokenFilter(parseTokenFilter);
		transformer = created;
		return created;
		}
	}

	private static Map<PatchShaderType, String> transformInternal(String name, Map<PatchShaderType, String> inputs, Parameters parameters) {
		try {
			// set shader name
			parameters.name = name;
			return getTransformer().transform(inputs, parameters);
		} catch (TransformationException | ParsingException | IllegalStateException | IllegalArgumentException e) {
			// print the offending programs and rethrow to stop the loading process
			ShaderPrinter.printProgram("errored_" + name).addSources(inputs).print();
			throw new ShaderCompileException(name, e);
		}
	}

	private static Map<PatchShaderType, String> transform(String name, String vertex, String geometry, String tessControl, String tessEval,
		String fragment, Parameters parameters) {
		// stop if all are null
		if (vertex == null && geometry == null && tessControl == null && tessEval == null && fragment == null) {
			return null;
		}

		// check if this has been cached
		CacheKey key = null;
		Map<PatchShaderType, String> result = null;
		if (useCache) {
			key = new CacheKey(parameters, name, vertex, geometry, tessControl, tessEval, fragment);
			result = cache.get(key);
		}

		// if there is no cache result, transform the shaders
		if (result == null) {
			boolean debugPrint = Iris.getIrisConfig() != null && Iris.getIrisConfig().areDebugOptionsEnabled();
			var diskHash = useCache
				? TransformDiskCache.hashStage1(key.zZeroToOne, key.shadow, debugPrint, parameters,
					vertex, geometry, tessControl, tessEval, fragment, null)
				: null;
			if (diskHash != null) {
				result = TransformDiskCache.loadStage1(diskHash);
				if (result != null) {
					cache.put(key, result);
					return result;
				}
			}
			getTransformer().setPrintType(debugPrint ? PrintType.INDENTED : PrintType.SIMPLE);
			EnumMap<PatchShaderType, String> inputs = new EnumMap<>(PatchShaderType.class);
			inputs.put(PatchShaderType.VERTEX, vertex);
			inputs.put(PatchShaderType.GEOMETRY, geometry);
			inputs.put(PatchShaderType.TESS_CONTROL, tessControl);
			inputs.put(PatchShaderType.TESS_EVAL, tessEval);
			inputs.put(PatchShaderType.FRAGMENT, fragment);

			result = transformInternal(name, inputs, parameters);
			if (useCache) {
				cache.put(key, result);
				TransformDiskCache.saveStage1(diskHash, result);
			}
		}
		return result;
	}

	private static Map<PatchShaderType, String> transformCompute(String name, String compute, Parameters parameters) {
		// stop if all are null
		if (compute == null) {
			return null;
		}

		// check if this has been cached
		CacheKey key = null;
		Map<PatchShaderType, String> result = null;
		if (useCache) {
			key = new CacheKey(parameters, name, compute);
			result = cache.get(key);
		}

		// if there is no cache result, transform the shaders
		if (result == null) {
			boolean debugPrint = Iris.getIrisConfig() != null && Iris.getIrisConfig().areDebugOptionsEnabled();
			var diskHash = useCache
				? TransformDiskCache.hashStage1(key.zZeroToOne, key.shadow, debugPrint, parameters,
					null, null, null, null, null, compute)
				: null;
			if (diskHash != null) {
				result = TransformDiskCache.loadStage1(diskHash);
				if (result != null) {
					cache.put(key, result);
					return result;
				}
			}
			getTransformer().setPrintType(debugPrint ? PrintType.INDENTED : PrintType.SIMPLE);
			EnumMap<PatchShaderType, String> inputs = new EnumMap<>(PatchShaderType.class);
			inputs.put(PatchShaderType.COMPUTE, compute);

			result = transformInternal(name, inputs, parameters);
			if (useCache) {
				cache.put(key, result);
				TransformDiskCache.saveStage1(diskHash, result);
			}
		}
		return result;
	}

	public static PatchedShader patchProgram(String name, Map<PatchShaderType, String> sources, ProgramSamplers resources,
		DrawUniforms uniforms, ColorAttachmentPlan.Program outputs) {
		boolean vulkan = GraphicsBackend.isVulkan();
		var inputs = new EnumMap<PatchShaderType, String>(PatchShaderType.class);
		sources.forEach((stage, source) -> {
			if (source != null) {
				inputs.put(stage, source);
			}
		});
		var pack = vulkan ? (net.irisshaders.iris.vulkan.VulkanPackResources) resources.getPackSamplers().getResources() : null;
		var samplers = pack == null ? null : pack.assign(resources);
		var buffers = pack == null ? Int2IntMaps.EMPTY_MAP : pack.assignStorageBuffers(resources);
		var storageImages = pack == null ? Map.<String, Integer>of() : pack.assignStorageImages(resources);
		var key = new ProgramCacheKey(Map.copyOf(inputs), samplers, buffers, storageImages,
			outputs == null ? null : outputs.outputLocations(), outputs == null ? 0 : outputs.attachmentCount(),
			uniforms.registeredUniforms(), uniforms.plan(), vulkan);
		var result = programCache.get(key);
		if (result == null) {
			var diskHash = useCache ? TransformDiskCache.hashProgram(key.sources(), key.samplers(), key.buffers(),
				key.storageImages(), key.outputs(), key.attachmentCount(), key.registered(), key.uniforms(), key.vulkan()) : null;
			result = TransformDiskCache.loadPatchedShader("s2", diskHash, samplers);
			if (result == null) {
				result = VulkanShaderPatcher.patch(key.sources(), key.samplers(), outputs,
					key.registered()::contains, key.uniforms(), key.vulkan(), key.buffers(), key.storageImages());
				TransformDiskCache.savePatchedShader("s2", diskHash, result);
			}
			programCache.put(key, result);
		}
		if (Iris.getIrisConfig() != null && Iris.getIrisConfig().areDebugOptionsEnabled()) {
			ShaderPrinter.printProgram(name).addSources(result.sources()).print();
		}
		return result;
	}

	public static String patchDepth(String input, ShaderType type) {
		if (input == null) {
			return null;
		}

		Matcher matcher = versionPattern.matcher(input);
		if (!matcher.find()) {
			throw new IllegalArgumentException("No #version directive found in source code!");
		}

		PatchShaderType patchType = PatchShaderType.fromGlShaderType(type)[0];
		boolean zZeroToOne = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
		SingleASTTransformer<Parameters> depthTransformer = new SingleASTTransformer<>();
		depthTransformer.setRootSupplier(RootSupplier.PREFIX_UNORDERED_ED_EXACT);
		depthTransformer.setTokenFilter(parseTokenFilter);
		depthTransformer.setPrintType(PrintType.SIMPLE);
		depthTransformer.getLexer().version = Version.fromNumber(Integer.parseInt(matcher.group(1)));
		depthTransformer.setTransformation((tree, root) -> root.indexBuildSession(() -> {
			DepthTransformer.transform(depthTransformer, tree, root, patchType, false, zZeroToOne);
			DepthTransformer.transformPosition(depthTransformer, Map.of(patchType, tree), zZeroToOne, false);
		}));
		return depthTransformer.transform(input);
	}

	public static Map<PatchShaderType, String> patchVanilla(String name, String vertex, String geometry, String tessControl,
		String tessEval, String fragment, AlphaTest alpha, boolean isLines, boolean isClouds, boolean hasChunkOffset,
		ShaderAttributeInputs inputs, Object2ObjectMap<Tri<String, TextureType, TextureStage>, String> textureMap,
		Set<String> textureOverrides) {
		return transform(name, vertex, geometry, tessControl, tessEval, fragment,
			new VanillaParameters(Patch.VANILLA, textureMap, textureOverrides, alpha, isLines, isClouds, hasChunkOffset, inputs,
				geometry != null, tessControl != null || tessEval != null));
	}

	public static Map<PatchShaderType, String> patchDHTerrain(String name, String vertex, String tessControl, String tessEval,
		String geometry, String fragment, Object2ObjectMap<Tri<String, TextureType, TextureStage>, String> textureMap,
		Set<String> textureOverrides) {
		return transform(name, vertex, geometry, tessControl, tessEval, fragment,
			new DHParameters(Patch.DH_TERRAIN, textureMap, textureOverrides));
	}

	public static Map<PatchShaderType, String> patchSeeMoreTerrain(String name, String vertex, String tessControl, String tessEval,
		String geometry, String fragment, boolean translucent, Object2ObjectMap<Tri<String, TextureType, TextureStage>, String> textureMap,
		Set<String> textureOverrides) {
		return transform(name, vertex, geometry, tessControl, tessEval, fragment,
			new DHParameters(translucent ? Patch.DH_TERRAIN_SEEMORE_TRANSLUCENT : Patch.DH_TERRAIN_SEEMORE_OPAQUE,
				textureMap, textureOverrides));
	}

	public static Map<PatchShaderType, String> patchDHGeneric(String name, String vertex, String tessControl, String tessEval,
		String geometry, String fragment, Object2ObjectMap<Tri<String, TextureType, TextureStage>, String> textureMap,
		Set<String> textureOverrides) {
		return transform(name, vertex, geometry, tessControl, tessEval, fragment,
			new DHParameters(Patch.DH_GENERIC, textureMap, textureOverrides));

	}

	public static Map<PatchShaderType, String> patchSodium(String name, String vertex, String geometry, String tessControl, String tessEval,
		String fragment, AlphaTest alpha, Object2ObjectMap<Tri<String, TextureType, TextureStage>, String> textureMap,
		Set<String> textureOverrides, boolean shadow) {
		return transform(name, vertex, geometry, tessControl, tessEval, fragment,
			new SodiumParameters(Patch.SODIUM, textureMap, textureOverrides, alpha, shadow));
	}

	public static Map<PatchShaderType, String> patchComposite(String name, String vertex, String geometry, String fragment,
		TextureStage stage, Object2ObjectMap<Tri<String, TextureType, TextureStage>, String> textureMap, Set<String> textureOverrides) {
		return transform(name, vertex, geometry, null, null, fragment,
			new TextureStageParameters(Patch.COMPOSITE, stage, textureMap, textureOverrides));
	}

	public static String patchCompute(String name, String compute, TextureStage stage,
		Object2ObjectMap<Tri<String, TextureType, TextureStage>, String> textureMap, Set<String> textureOverrides) {
		return transformCompute(name, compute, new ComputeParameters(Patch.COMPUTE, stage, textureMap, textureOverrides)).getOrDefault(
			PatchShaderType.COMPUTE, null);
	}

	private record ProgramCacheKey(Map<PatchShaderType, String> sources, SamplerBindingPlan samplers, Int2IntMap buffers,
		Map<String, Integer> storageImages, List<Integer> outputs, int attachmentCount, Set<String> registered, UniformPlan uniforms, boolean vulkan) {
	}

	private static class CacheKey {
		final boolean zZeroToOne = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
		final boolean shadow;
		final Parameters parameters;
		final String vertex;
		final String geometry;
		final String tessControl;
		final String tessEval;
		final String fragment;
		final String compute;

		public CacheKey(Parameters parameters, String name, String vertex, String geometry, String tessControl, String tessEval,
			String fragment) {
			this.parameters = parameters;
			this.shadow = CommonTransformer.isShadowPass(parameters, name);
			this.vertex = vertex;
			this.geometry = geometry;
			this.tessControl = tessControl;
			this.tessEval = tessEval;
			this.fragment = fragment;
			this.compute = null;
		}

		public CacheKey(Parameters parameters, String name, String compute) {
			this.parameters = parameters;
			this.shadow = CommonTransformer.isShadowPass(parameters, name);
			this.vertex = null;
			this.geometry = null;
			this.tessControl = null;
			this.tessEval = null;
			this.fragment = null;
			this.compute = compute;
		}

		@Override
		public int hashCode() {
			final int prime = 31;
			int result = 1;
			result = prime * result + Boolean.hashCode(zZeroToOne);
			result = prime * result + Boolean.hashCode(shadow);
			result = prime * result + ((parameters == null) ? 0 : parameters.hashCode());
			result = prime * result + ((vertex == null) ? 0 : vertex.hashCode());
			result = prime * result + ((geometry == null) ? 0 : geometry.hashCode());
			result = prime * result + ((tessControl == null) ? 0 : tessControl.hashCode());
			result = prime * result + ((tessEval == null) ? 0 : tessEval.hashCode());
			result = prime * result + ((fragment == null) ? 0 : fragment.hashCode());
			result = prime * result + ((compute == null) ? 0 : compute.hashCode());
			return result;
		}

		@Override
		public boolean equals(Object obj) {
			if (this == obj) {
				return true;
			}

			if (obj == null) {
				return false;
			}

			if (this.getClass() != obj.getClass()) {
				return false;
			}

			CacheKey other = (CacheKey) obj;
			if (this.zZeroToOne != other.zZeroToOne || this.shadow != other.shadow) {
				return false;
			}

			if (parameters == null) {
				if (other.parameters != null) {
					return false;
				}
			} else if (!this.parameters.equals(other.parameters)) {
				return false;
			}

			if (vertex == null) {
				if (other.vertex != null) {
					return false;
				}
			} else if (!this.vertex.equals(other.vertex)) {
				return false;
			}

			if (geometry == null) {
				if (other.geometry != null) {
					return false;
				}
			} else if (!this.geometry.equals(other.geometry)) {
				return false;
			}

			if (tessControl == null) {
				if (other.tessControl != null) {
					return false;
				}
			} else if (!this.tessControl.equals(other.tessControl)) {
				return false;
			}

			if (tessEval == null) {
				if (other.tessEval != null) {
					return false;
				}
			} else if (!this.tessEval.equals(other.tessEval)) {
				return false;
			}

			if (fragment == null) {
				if (other.fragment != null) {
					return false;
				}
			} else if (!this.fragment.equals(other.fragment)) {
				return false;
			}

			if (compute == null) {
				return other.compute == null;
			} else {
				return this.compute.equals(other.compute);
			}
		}
	}
}
