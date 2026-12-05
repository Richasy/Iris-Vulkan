package net.irisshaders.iris.vulkan;

import com.google.common.hash.HashCode;
import com.google.common.hash.Hashing;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.platform.IrisPlatformHelpers;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPipelineCacheCreateInfo;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

import static net.irisshaders.iris.vulkan.VulkanChecks.check;

/**
 * Persistent disk cache for Vulkan VkPipelineCache blobs and validated SPIR-V shader stages.
 */
public final class VulkanDiskCache {
	private static final String SPIRV_CACHE_VERSION = "v1-vk12-spv15-perf";
	private static final long MAX_PIPELINE_CACHE_BYTES = 128L * 1024L * 1024L;
	private static final long MAX_SPIRV_FILE_BYTES = 16L * 1024L * 1024L;
	private static final AtomicReference<HashCode> LAST_SAVED_PIPELINE_HASH = new AtomicReference<>();
	private static final Object PIPELINE_SAVE_LOCK = new Object();

	private VulkanDiskCache() {
	}

	public static Path cacheRoot() {
		String override = System.getenv("IRIS_VULKAN_CACHE_DIR");
		if (override != null && !override.isBlank()) {
			return Path.of(override);
		}
		return IrisPlatformHelpers.getInstance().getGameDir().resolve("iris-vulkan-cache");
	}

	private static Path pipelineCacheFile(VkPhysicalDeviceProperties props) {
		StringBuilder uuid = new StringBuilder(32);
		var uuidBuf = props.pipelineCacheUUID();
		for (int i = 0; i < 16; i++) {
			uuid.append(String.format(Locale.ROOT, "%02x", uuidBuf.get(i) & 0xFF));
		}
		String name = String.format(Locale.ROOT, "pipeline-cache-v1-%04x-%04x-%08x-%s.bin",
			props.vendorID(), props.deviceID(), props.driverVersion(), uuid);
		return cacheRoot().resolve(name);
	}

	public static long createPipelineCache(VkDevice device) {
		try (var stack = MemoryStack.stackPush()) {
			var props = VkPhysicalDeviceProperties.calloc(stack);
			VK10.vkGetPhysicalDeviceProperties(device.getPhysicalDevice(), props);
			Path file = pipelineCacheFile(props);
			ByteBuffer initialData = loadValidatedPipelineCache(file, props);
			var handle = stack.mallocLong(1);
			try {
				var createInfo = VkPipelineCacheCreateInfo.calloc(stack).sType$Default();
				if (initialData != null) {
					createInfo.pInitialData(initialData);
				}
				int result = VK10.vkCreatePipelineCache(device, createInfo, null, handle);
				if (result != VK10.VK_SUCCESS && initialData != null) {
					Iris.logger.warn("Failed to load persisted Vulkan pipeline cache ({}); falling back to empty cache", result);
					handle.put(0, 0L);
					check(VK10.vkCreatePipelineCache(device, VkPipelineCacheCreateInfo.calloc(stack).sType$Default(), null, handle),
						"create pipeline cache");
				} else {
					check(result, "create pipeline cache");
					if (initialData != null) {
						Iris.logger.info("Loaded Vulkan pipeline cache ({} KiB) from {}", initialData.remaining() / 1024, file.getFileName());
					}
				}
				return handle.get(0);
			} finally {
				if (initialData != null) {
					MemoryUtil.memFree(initialData);
				}
			}
		}
	}

	private static ByteBuffer loadValidatedPipelineCache(Path file, VkPhysicalDeviceProperties props) {
		if (!Files.isRegularFile(file)) {
			return null;
		}
		try {
			long size = Files.size(file);
			if (size < 32 || size > MAX_PIPELINE_CACHE_BYTES) {
				return null;
			}
			byte[] bytes = Files.readAllBytes(file);
			if (bytes.length < 32) {
				return null;
			}
			ByteBuffer view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
			int headerSize = view.getInt(0);
			int headerVersion = view.getInt(4);
			int vendorId = view.getInt(8);
			int deviceId = view.getInt(12);
			if (headerSize < 32 || headerSize > bytes.length
				|| headerVersion != VK10.VK_PIPELINE_CACHE_HEADER_VERSION_ONE
				|| vendorId != props.vendorID()
				|| deviceId != props.deviceID()) {
				Iris.logger.debug("Ignoring incompatible Vulkan pipeline cache " + file.getFileName());
				return null;
			}
			var expectedUuid = props.pipelineCacheUUID();
			for (int i = 0; i < 16; i++) {
				if (bytes[16 + i] != expectedUuid.get(i)) {
					Iris.logger.debug("Ignoring stale UUID Vulkan pipeline cache " + file.getFileName());
					return null;
				}
			}
			LAST_SAVED_PIPELINE_HASH.set(Hashing.sha256().hashBytes(bytes));
			return MemoryUtil.memAlloc(bytes.length).put(bytes).flip();
		} catch (Exception e) {
			Iris.logger.warn("Failed reading Vulkan pipeline cache {}", file, e);
			return null;
		}
	}

	public static void savePipelineCache(VkDevice device, long pipelineCache, boolean async) {
		if (pipelineCache == 0L) {
			return;
		}
		byte[] data;
		Path target;
		try (var stack = MemoryStack.stackPush()) {
			var props = VkPhysicalDeviceProperties.calloc(stack);
			VK10.vkGetPhysicalDeviceProperties(device.getPhysicalDevice(), props);
			target = pipelineCacheFile(props);

			var sizeBuf = stack.mallocPointer(1);
			int sizeRes = VK10.vkGetPipelineCacheData(device, pipelineCache, sizeBuf, null);
			if (sizeRes != VK10.VK_SUCCESS) {
				return;
			}
			long size = sizeBuf.get(0);
			if (size < 32 || size > MAX_PIPELINE_CACHE_BYTES) {
				return;
			}
			ByteBuffer nativeBuf = MemoryUtil.memAlloc((int) size);
			try {
				sizeBuf.put(0, size);
				int readRes = VK10.vkGetPipelineCacheData(device, pipelineCache, sizeBuf, nativeBuf);
				if (readRes != VK10.VK_SUCCESS && readRes != VK10.VK_INCOMPLETE) {
					return;
				}
				int actual = (int) Math.min(size, sizeBuf.get(0));
				if (actual < 32) {
					return;
				}
				data = new byte[actual];
				nativeBuf.limit(actual).position(0);
				nativeBuf.get(data);
			} finally {
				MemoryUtil.memFree(nativeBuf);
			}
		} catch (Exception e) {
			Iris.logger.warn("Failed extracting Vulkan pipeline cache data", e);
			return;
		}

		HashCode hash = Hashing.sha256().hashBytes(data);
		if (hash.equals(LAST_SAVED_PIPELINE_HASH.get())) {
			return;
		}

		Runnable writeTask = () -> {
			synchronized (PIPELINE_SAVE_LOCK) {
				if (hash.equals(LAST_SAVED_PIPELINE_HASH.get())) {
					return;
				}
				try {
					writeAtomic(target, data);
					LAST_SAVED_PIPELINE_HASH.set(hash);
					Iris.logger.info("Saved Vulkan pipeline cache ({} KiB) to {}", data.length / 1024, target.getFileName());
				} catch (Exception e) {
					Iris.logger.warn("Failed saving Vulkan pipeline cache {}", target, e);
				}
			}
		};

		if (async) {
			Thread.ofPlatform().daemon().name("Iris pipeline cache writer").start(writeTask);
		} else {
			writeTask.run();
		}
	}

	public static Path spirvCacheDir(VkDevice device, boolean debugInfo) {
		try (var stack = MemoryStack.stackPush()) {
			var props = VkPhysicalDeviceProperties.calloc(stack);
			VK10.vkGetPhysicalDeviceProperties(device.getPhysicalDevice(), props);
			var limits = props.limits();
			String limitsKey = limits.maxVertexOutputComponents() + ","
				+ limits.maxTessellationControlPerVertexInputComponents() + ","
				+ limits.maxTessellationControlPerVertexOutputComponents() + ","
				+ limits.maxTessellationEvaluationInputComponents() + ","
				+ limits.maxTessellationEvaluationOutputComponents() + ","
				+ limits.maxGeometryInputComponents() + ","
				+ limits.maxGeometryOutputComponents() + ","
				+ limits.maxFragmentInputComponents();
			String limitsHash = Hashing.sha256().hashString(limitsKey, StandardCharsets.UTF_8).toString().substring(0, 12);
			String bucket = SPIRV_CACHE_VERSION + "-" + (debugInfo ? "dbg" : "rel") + "-" + limitsHash;
			return cacheRoot().resolve("spirv").resolve(bucket);
		}
	}

	private static Path spirvFile(Path dir, PatchShaderType stage, HashCode sourceHash) {
		String hex = sourceHash.toString();
		return dir.resolve(hex.substring(0, 2)).resolve(stage.name().toLowerCase(Locale.ROOT) + "_" + hex + ".spv");
	}

	public static byte[] loadSpirv(Path dir, PatchShaderType stage, HashCode sourceHash) {
		if (dir == null) {
			return null;
		}
		Path file = spirvFile(dir, stage, sourceHash);
		if (!Files.isRegularFile(file)) {
			return null;
		}
		try {
			long size = Files.size(file);
			if (size < 20 || size > MAX_SPIRV_FILE_BYTES || (size & 3L) != 0L) {
				Files.deleteIfExists(file);
				return null;
			}
			byte[] bytes = Files.readAllBytes(file);
			if (bytes.length < 20 || (bytes.length & 3) != 0
				|| (bytes[0] & 0xFF) != 0x03 || (bytes[1] & 0xFF) != 0x02
				|| (bytes[2] & 0xFF) != 0x23 || (bytes[3] & 0xFF) != 0x07) {
				Files.deleteIfExists(file);
				return null;
			}
			return bytes;
		} catch (Exception e) {
			return null;
		}
	}

	public static void saveSpirv(Path dir, PatchShaderType stage, HashCode sourceHash, byte[] bytes) {
		if (dir == null || bytes == null || bytes.length < 20 || bytes.length > MAX_SPIRV_FILE_BYTES) {
			return;
		}
		Path file = spirvFile(dir, stage, sourceHash);
		if (Files.isRegularFile(file)) {
			return;
		}
		try {
			writeAtomic(file, bytes);
		} catch (Exception e) {
			Iris.logger.debug("Failed writing SPIR-V cache entry " + file, e);
		}
	}

	private static void writeAtomic(Path target, byte[] data) throws IOException {
		Path parent = target.getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
		Path tmp = target.resolveSibling(target.getFileName() + ".tmp." + ProcessHandle.current().pid() + "." + Thread.currentThread().threadId());
		try {
			Files.write(tmp, data);
			try {
				Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (IOException ignored) {
				Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
			}
		} finally {
			Files.deleteIfExists(tmp);
		}
	}
}
