package net.irisshaders.iris.vulkan;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.pipeline.transform.VulkanPushConstants;
import net.irisshaders.iris.samplers.SamplerHeapLayout;
import net.irisshaders.iris.samplers.VulkanHeapLayout;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkPhysicalDevicePushDescriptorPropertiesKHR;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkSamplerCreateInfo;

import java.nio.LongBuffer;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLongArray;

import static net.irisshaders.iris.vulkan.VulkanChecks.check;

/**
 * Device-lifetime descriptor set layouts, heap pipeline layouts, and immutable samplers shared across
 * shader reloads so cached shader libraries and mipmap pipelines never reference destroyed layouts.
 */
public class VulkanDescriptorLayouts implements AutoCloseable {
	private final VkDevice device;
	private final VulkanHeapLayout layout;
	private final int maxPushDescriptors;
	private long setLayout;
	private long emptySetLayout;
	private long graphicsLayout;
	private long computeLayout;
	private final Object2LongMap<List<VulkanShaderBindings.LayoutBinding>> drawLayouts = new Object2LongOpenHashMap<>();
	private final Long2ObjectMap<List<VulkanShaderBindings.LayoutBinding>> drawLayoutKeys = new Long2ObjectOpenHashMap<>();
	private final AtomicLongArray samplers = new AtomicLongArray(32);
	private boolean closed;

	public VulkanDescriptorLayouts(VkDevice device) {
		this.device = device;
		try (var stack = MemoryStack.stackPush()) {
			this.layout = VulkanSamplerHeap.selectLayout(this.device, stack);
			Iris.logger.info("Using Vulkan heap: {} samplers, {} images, {} buffers",
				this.layout.samplers(), this.layout.images(), this.layout.buffers());
			var push = VkPhysicalDevicePushDescriptorPropertiesKHR.calloc(stack).sType$Default();
			VK11.vkGetPhysicalDeviceProperties2(this.device.getPhysicalDevice(),
				VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(push));
			this.maxPushDescriptors = push.maxPushDescriptors();
			var handle = stack.mallocLong(1);
			check(VK10.vkCreateDescriptorSetLayout(this.device, VulkanSamplerHeap.layoutInfo(this.layout, stack), null, handle),
				"create global heap layout");
			this.setLayout = handle.get(0);
			check(VK10.vkCreateDescriptorSetLayout(this.device, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default(),
				null, handle), "create empty placeholder descriptor set layout");
			this.emptySetLayout = handle.get(0);
			this.graphicsLayout = this.createPipelineLayout(VK10.VK_SHADER_STAGE_ALL_GRAPHICS, stack);
			this.computeLayout = this.createPipelineLayout(VK10.VK_SHADER_STAGE_COMPUTE_BIT, stack);
		} catch (RuntimeException | Error failure) {
			this.close();
			throw failure;
		}
	}

	private long createPipelineLayout(int stages, MemoryStack stack) {
		var handle = stack.mallocLong(1);
		check(VK10.vkCreatePipelineLayout(this.device, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
			.pSetLayouts(stack.longs(this.setLayout))
			.pPushConstantRanges(VkPushConstantRange.calloc(1, stack).stageFlags(stages).offset(0).size(VulkanPushConstants.MAX_SIZE)),
			null, handle), "create heap pipeline layout");
		return handle.get(0);
	}

	public VulkanHeapLayout layout() {
		return this.layout;
	}

	public long setLayout() {
		return this.setLayout;
	}

	public long graphicsLayout() {
		return this.graphicsLayout;
	}

	public long computeLayout() {
		return this.computeLayout;
	}

	public LongBuffer pipelineSetLayouts(MemoryStack stack, long draw) {
		return draw == 0 ? stack.longs(this.setLayout) : stack.longs(this.setLayout, draw);
	}

	public LongBuffer pipelineSetLayouts(MemoryStack stack, long draw, long extraSet2) {
		if (extraSet2 == 0L) {
			return this.pipelineSetLayouts(stack, draw);
		}
		return stack.longs(this.setLayout, draw == 0L ? this.emptySetLayout : draw, extraSet2);
	}

	public synchronized long drawLayout(List<ShaderResourceLayout.Descriptor> descriptors) {
		var key = descriptors.stream().filter(d -> d.set() == SamplerHeapLayout.DRAW_DESCRIPTOR_SET)
			.map(d -> new VulkanShaderBindings.LayoutBinding(d.binding(), VulkanShaderBindings.descriptorType(d), d.count(),
				VulkanShaderBindings.stageFlags(d)))
			.sorted(Comparator.comparingInt(VulkanShaderBindings.LayoutBinding::binding)).toList();
		if (key.isEmpty()) {
			return 0;
		}
		long existing = this.drawLayouts.getOrDefault(key, 0L);
		if (existing != 0L) {
			return existing;
		}
		try (var stack = MemoryStack.stackPush()) {
			if (key.stream().mapToInt(VulkanShaderBindings.LayoutBinding::count).sum() > this.maxPushDescriptors) {
				throw new IllegalArgumentException("draw descriptors exceed maxPushDescriptors: " + key);
			}
			var bindings = VkDescriptorSetLayoutBinding.calloc(key.size(), stack);
			for (int i = 0; i < key.size(); i++) {
				var binding = key.get(i);
				bindings.get(i).binding(binding.binding()).descriptorType(binding.type())
					.descriptorCount(binding.count()).stageFlags(binding.stages());
			}
			var handle = stack.mallocLong(1);
			check(VK10.vkCreateDescriptorSetLayout(this.device, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
				.flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR).pBindings(bindings), null, handle),
				"create draw push-descriptor layout");
			long created = handle.get(0);
			this.drawLayouts.put(key, created);
			this.drawLayoutKeys.put(created, key);
			return created;
		}
	}

	public synchronized List<VulkanShaderBindings.LayoutBinding> drawLayoutKey(long layout) {
		if (layout == 0L) {
			return List.of();
		}
		return this.drawLayoutKeys.getOrDefault(layout, List.of());
	}

	public static int samplerKey(boolean linear, boolean linearMips, boolean mipmapped, boolean hardwareShadow, boolean clamp) {
		return (linear ? 1 : 0)
			| (linearMips ? 2 : 0)
			| (mipmapped ? 4 : 0)
			| (hardwareShadow ? 8 : 0)
			| (clamp ? 16 : 0);
	}

	public long sampler(GlSampler.Description description) {
		return this.sampler(description.linear(), description.linearMips(), description.mipmapped(),
			description.hardwareShadow(), description.clamp());
	}

	public long sampler(GlSampler.Description state, boolean comparison) {
		return this.sampler(state.linear(), state.linearMips(), state.mipmapped(), comparison, state.clamp());
	}

	public long sampler(boolean linear, boolean linearMips, boolean mipmapped, boolean hardwareShadow, boolean clamp) {
		int key = samplerKey(linear, linearMips, mipmapped, hardwareShadow, clamp);
		long existing = this.samplers.getAcquire(key);
		if (existing != 0L) {
			return existing;
		}
		return this.createSamplerCached(key, linear, linearMips, mipmapped, hardwareShadow, clamp);
	}

	private synchronized long createSamplerCached(int key, boolean linear, boolean linearMips, boolean mipmapped,
		boolean hardwareShadow, boolean clamp) {
		if (this.closed) {
			throw new IllegalStateException("descriptor layouts closed");
		}
		long existing = this.samplers.get(key);
		if (existing != 0L) {
			return existing;
		}
		long created = this.createSampler(linear, linearMips, mipmapped, hardwareShadow, clamp);
		this.samplers.setRelease(key, created);
		return created;
	}

	private long createSampler(boolean linear, boolean linearMips, boolean mipmapped, boolean hardwareShadow, boolean clamp) {
		try (var stack = MemoryStack.stackPush()) {
			int address = clamp ? VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE : VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT;
			int filter = linear ? VK10.VK_FILTER_LINEAR : VK10.VK_FILTER_NEAREST;
			var info = VkSamplerCreateInfo.calloc(stack).sType$Default().minFilter(filter).magFilter(filter).mipmapMode(
					mipmapped && linearMips ? VK10.VK_SAMPLER_MIPMAP_MODE_LINEAR : VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
				.addressModeU(address).addressModeV(address).addressModeW(address).maxLod(mipmapped ? VK10.VK_LOD_CLAMP_NONE : 0)
				.compareEnable(hardwareShadow).compareOp(VK10.VK_COMPARE_OP_LESS_OR_EQUAL);
			var handle = stack.mallocLong(1);
			check(VK10.vkCreateSampler(this.device, info, null, handle), "create Iris sampler");
			return handle.get(0);
		}
	}

	@Override
	public synchronized void close() {
		if (this.closed) {
			return;
		}
		this.closed = true;
		for (int i = 0; i < this.samplers.length(); i++) {
			long sampler = this.samplers.getAndSet(i, 0L);
			if (sampler != 0L) {
				VK10.vkDestroySampler(this.device, sampler, null);
			}
		}
		if (this.graphicsLayout != 0L) {
			VK10.vkDestroyPipelineLayout(this.device, this.graphicsLayout, null);
			this.graphicsLayout = 0L;
		}
		if (this.computeLayout != 0L) {
			VK10.vkDestroyPipelineLayout(this.device, this.computeLayout, null);
			this.computeLayout = 0L;
		}
		if (this.setLayout != 0L) {
			VK10.vkDestroyDescriptorSetLayout(this.device, this.setLayout, null);
			this.setLayout = 0L;
		}
		if (this.emptySetLayout != 0L) {
			VK10.vkDestroyDescriptorSetLayout(this.device, this.emptySetLayout, null);
			this.emptySetLayout = 0L;
		}
		this.drawLayouts.values().forEach(layout -> VK10.vkDestroyDescriptorSetLayout(this.device, layout, null));
		this.drawLayouts.clear();
		this.drawLayoutKeys.clear();
	}
}
