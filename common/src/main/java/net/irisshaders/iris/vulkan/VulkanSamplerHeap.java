package net.irisshaders.iris.vulkan;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.irisshaders.iris.bench.IrisBench;
import net.irisshaders.iris.gl.buffer.ShaderStorageBuffer;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.mixin.VulkanCommandEncoderAccessor;
import net.irisshaders.iris.samplers.SamplerBindingPlan.DescriptorIndices;
import net.irisshaders.iris.samplers.VulkanHeapLayout;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static net.irisshaders.iris.vulkan.VulkanChecks.check;

public class VulkanSamplerHeap implements AutoCloseable {
	private static final int DRAW_DESCRIPTOR_HEADROOM = 32;
	private static final int FRAME_UNIFORM_COUNT = 15;

	private final VkDevice device;
	private final VulkanDescriptorLayouts sharedLayouts;
	private final VulkanHeapLayout layout;
	private int imageCount;
	private final Long2IntMap samplerIndices = new Long2IntOpenHashMap();
	private final List<Supplier<GpuBufferSlice>> buffers = new ArrayList<>();
	private final List<LongSupplier> storageImages = new ArrayList<>();
	private GpuBufferSlice frameUniforms;
	private VulkanStorageBuffer mipmapCounter;
	private int mipmapCounterIndex;
	private final Frame[] frames = new Frame[VulkanHeapLayout.FRAMES_IN_FLIGHT];
	private volatile long pool;
	private boolean closed;

	// Command-buffer-level Set 0 binding cache (Set 0 persists across vkCmdBeginRenderPass / vkCmdEndRenderPass).
	private static VkCommandBuffer lastGraphicsCmd;
	private static long lastGraphicsSet;
	private static int lastGraphicsEpoch;
	private static VkCommandBuffer lastComputeCmd;
	private static long lastComputeSet;
	private static int lastComputeEpoch;

	public static void invalidateGraphicsSet() {
		lastGraphicsCmd = null;
	}

	public static void invalidateAllBoundSets() {
		lastGraphicsCmd = null;
		lastComputeCmd = null;
	}

	public VulkanSamplerHeap(VulkanDevice device, VulkanDescriptorLayouts sharedLayouts) {
		this.device = device.vkDevice();
		this.sharedLayouts = sharedLayouts;
		this.layout = sharedLayouts.layout();
		try (var stack = MemoryStack.stackPush()) {
			int[] types = {VK10.VK_DESCRIPTOR_TYPE_SAMPLER, VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE,
				VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE};
			int[] counts = {this.layout.samplers(), this.layout.images(), this.layout.buffers(), FRAME_UNIFORM_COUNT, this.layout.storageImages()};
			var handle = stack.mallocLong(1);
			long setLayout = this.sharedLayouts.setLayout();
			var sizes = VkDescriptorPoolSize.calloc(this.layout.storageImages() == 0 ? types.length - 1 : types.length, stack);
			for (int i = 0; i < sizes.capacity(); i++) {
				sizes.get(i).type(types[i]).descriptorCount(counts[i] * frames.length);
			}
			check(VK10.vkCreateDescriptorPool(this.device, VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
				.flags(VK12.VK_DESCRIPTOR_POOL_CREATE_UPDATE_AFTER_BIND_BIT).maxSets(frames.length).pPoolSizes(sizes), null, handle),
				"create global heap pool");
			this.pool = handle.get(0);
			var sets = stack.mallocLong(frames.length);
			var layouts = stack.mallocLong(frames.length);
			for (int i = 0; i < frames.length; i++) layouts.put(i, setLayout);
			check(VK10.vkAllocateDescriptorSets(this.device, VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
				.descriptorPool(this.pool).pSetLayouts(layouts), sets), "allocate frame heaps");
			for (int i = 0; i < frames.length; i++) this.frames[i] = new Frame(sets.get(i));
			this.mipmapCounter = new VulkanStorageBuffer(device, "Iris mipmap counter", 4, null);
			this.mipmapCounterIndex = this.addBuffer(this.mipmapCounter::slice);
		} catch (RuntimeException | Error failure) {
			this.close();
			throw failure;
		}
	}

	public VulkanHeapLayout layout() {
		return this.layout;
	}

	public VulkanStorageBuffer mipmapCounter() {
		return this.mipmapCounter;
	}

	public int mipmapCounterIndex() {
		return this.mipmapCounterIndex;
	}

	public long frameUniformsBuffer() {
		return this.frameUniforms == null ? 0L : ((VulkanGpuBuffer) this.frameUniforms.buffer()).vkBuffer();
	}

	public static VkDescriptorSetLayoutCreateInfo layoutInfo(VulkanHeapLayout layout, MemoryStack stack) {
		var bindings = VkDescriptorSetLayoutBinding.calloc(4 + layout.storageImages(), stack);
		bindings.get(0).binding(VulkanHeapLayout.SAMPLERS_BINDING).descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLER)
			.descriptorCount(layout.samplers()).stageFlags(VK10.VK_SHADER_STAGE_ALL);
		bindings.get(1).binding(VulkanHeapLayout.IMAGES_BINDING).descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE)
			.descriptorCount(layout.images()).stageFlags(VK10.VK_SHADER_STAGE_ALL);
		bindings.get(2).binding(VulkanHeapLayout.BUFFERS_BINDING).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
			.descriptorCount(layout.buffers()).stageFlags(VK10.VK_SHADER_STAGE_ALL);
		// our frame UBO! I actually only need 1, but I intentionally bumped it to 15 here just in case a few mods want to eat some, and it stays under the GTX limit
		bindings.get(3).binding(VulkanHeapLayout.FRAME_UNIFORMS_BINDING).descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
			.descriptorCount(FRAME_UNIFORM_COUNT).stageFlags(VK10.VK_SHADER_STAGE_ALL);
		int updateUnused = VK12.VK_DESCRIPTOR_BINDING_UPDATE_UNUSED_WHILE_PENDING_BIT | VK12.VK_DESCRIPTOR_BINDING_PARTIALLY_BOUND_BIT;
		int updateAfterBind = VK12.VK_DESCRIPTOR_BINDING_UPDATE_AFTER_BIND_BIT | updateUnused;
		var flags = stack.mallocInt(bindings.capacity());
		flags.put(0, updateAfterBind).put(1, updateAfterBind).put(2, updateAfterBind).put(3, updateUnused);
		for (int i = 0; i < layout.storageImages(); i++) {
			bindings.get(4 + i).binding(VulkanHeapLayout.STORAGE_IMAGES_BINDING + i)
				.descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1).stageFlags(VK10.VK_SHADER_STAGE_ALL);
			flags.put(4 + i, updateUnused);
		}
		return VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(bindings)
			.flags(VK12.VK_DESCRIPTOR_SET_LAYOUT_CREATE_UPDATE_AFTER_BIND_POOL_BIT)
			.pNext(VkDescriptorSetLayoutBindingFlagsCreateInfo.calloc(stack).sType$Default().pBindingFlags(flags));
	}

	public static VulkanHeapLayout selectLayout(VkDevice device, MemoryStack stack) {
		var indexing = VkPhysicalDeviceDescriptorIndexingProperties.calloc(stack).sType$Default();
		var properties = VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(indexing);
		VK11.vkGetPhysicalDeviceProperties2(device.getPhysicalDevice(), properties);
		var preferred = maximumLayout(indexing);
		if (supportsLayout(device, preferred, stack)) return preferred;

		VulkanHeapLayout selected = null;
		int low = 1;
		int high = preferred.images() - 1;
		while (low <= high) {
			int images = (low + high) / 2;
			var candidate = new VulkanHeapLayout(preferred.samplers(), images, preferred.buffers(), preferred.storageImages());
			if (supportsLayout(device, candidate, stack)) {
				selected = candidate;
				low = images + 1;
			} else {
				high = images - 1;
			}
		}
		if (selected == null) throw new IllegalArgumentException("device cannot support Iris's frame descriptor heap layout");
		return selected;
	}

	public static VulkanHeapLayout maximumLayout(VkPhysicalDeviceDescriptorIndexingProperties indexing) {
		int samplers = VulkanHeapLayout.SAMPLER_COUNT;
		long samplerLimit = Math.min(Integer.toUnsignedLong(indexing.maxPerStageDescriptorUpdateAfterBindSamplers()),
			Integer.toUnsignedLong(indexing.maxDescriptorSetUpdateAfterBindSamplers()));
		int buffers = (int) Math.min(VulkanHeapLayout.BUFFER_COUNT,
			Math.min(Integer.toUnsignedLong(indexing.maxPerStageDescriptorUpdateAfterBindStorageBuffers()),
				Integer.toUnsignedLong(indexing.maxDescriptorSetUpdateAfterBindStorageBuffers())));
		long resources = Math.min(Integer.toUnsignedLong(indexing.maxPerStageUpdateAfterBindResources()) - DRAW_DESCRIPTOR_HEADROOM,
			Integer.toUnsignedLong(indexing.maxUpdateAfterBindDescriptorsInAllPools()) / VulkanHeapLayout.FRAMES_IN_FLIGHT);
		long sampledImages = Math.min(Integer.toUnsignedLong(indexing.maxPerStageDescriptorUpdateAfterBindSampledImages()),
			Integer.toUnsignedLong(indexing.maxDescriptorSetUpdateAfterBindSampledImages())) - DRAW_DESCRIPTOR_HEADROOM;
		long storageImageLimit = Math.min(Integer.toUnsignedLong(indexing.maxPerStageDescriptorUpdateAfterBindStorageImages()),
			Integer.toUnsignedLong(indexing.maxDescriptorSetUpdateAfterBindStorageImages()));
		int storageImages = (int) Math.max(0, Math.min(VulkanHeapLayout.STORAGE_IMAGE_COUNT,
			Math.min(storageImageLimit, resources - samplers - buffers - FRAME_UNIFORM_COUNT - 1)));
		// WHY DOES THIS LIMIT EXIST???
		int images = (int) Math.min(VulkanHeapLayout.IMAGE_COUNT,
			Math.min(sampledImages, resources - samplers - buffers - FRAME_UNIFORM_COUNT - storageImages));
		if (samplerLimit < samplers + DRAW_DESCRIPTOR_HEADROOM || buffers < 128 || images < 1) {
			throw new IllegalArgumentException("device cannot support Iris's frame descriptor heap");
		}
		return new VulkanHeapLayout(samplers, images, buffers, storageImages);
	}

	private static boolean supportsLayout(VkDevice device, VulkanHeapLayout layout, MemoryStack stack) {
		var support = VkDescriptorSetLayoutSupport.calloc(stack).sType$Default();
		VK11.vkGetDescriptorSetLayoutSupport(device, layoutInfo(layout, stack), support);
		return support.supported();
	}

	public LongBuffer pipelineSetLayouts(MemoryStack stack, long draw) {
		return this.sharedLayouts.pipelineSetLayouts(stack, draw);
	}

	public LongBuffer pipelineSetLayouts(MemoryStack stack, long draw, long extraSet2) {
		return this.sharedLayouts.pipelineSetLayouts(stack, draw, extraSet2);
	}

	public void beginFrame(GpuBufferSlice uniforms) {
		if (uniforms != null) this.frameUniforms = uniforms;
		var frame = this.frame();
		if (uniforms != null) {
			frame.writeFrameUniforms(uniforms);
		}
		frame.flushDescriptors();
	}

	public void bind(VkCommandBuffer command, int bindPoint) {
		this.bind(this.frame(), command, bindPoint, null);
	}

	public void bind(VkCommandBuffer command, int bindPoint, VulkanBindingState state) {
		this.bind(this.frame(), command, bindPoint, state);
	}

	public void bind(Frame frame, VkCommandBuffer command, int bindPoint, VulkanBindingState state) {
		frame.flushDescriptors();
		if (bindPoint == VK10.VK_PIPELINE_BIND_POINT_GRAPHICS) {
			if (lastGraphicsCmd == command && lastGraphicsSet == frame.set && lastGraphicsEpoch == frame.nonUpdateAfterBindEpoch) {
				if (state != null) {
					state.descriptorSet(frame.set, frame.nonUpdateAfterBindEpoch);
				}
				return;
			}
		} else if (bindPoint == VK10.VK_PIPELINE_BIND_POINT_COMPUTE) {
			if (lastComputeCmd == command && lastComputeSet == frame.set && lastComputeEpoch == frame.nonUpdateAfterBindEpoch) {
				return;
			}
		}
		if (state != null && bindPoint == VK10.VK_PIPELINE_BIND_POINT_GRAPHICS
			&& !state.descriptorSet(frame.set, frame.nonUpdateAfterBindEpoch)) {
			return;
		}
		try (var stack = MemoryStack.stackPush()) {
			var sets = stack.longs(frame.set);
			VK10.vkCmdBindDescriptorSets(command, bindPoint,
				bindPoint == VK10.VK_PIPELINE_BIND_POINT_GRAPHICS ? this.sharedLayouts.graphicsLayout() : this.sharedLayouts.computeLayout(),
				VulkanHeapLayout.DESCRIPTOR_SET, sets, null);
			if (bindPoint == VK10.VK_PIPELINE_BIND_POINT_GRAPHICS) {
				lastGraphicsCmd = command;
				lastGraphicsSet = frame.set;
				lastGraphicsEpoch = frame.nonUpdateAfterBindEpoch;
			} else if (bindPoint == VK10.VK_PIPELINE_BIND_POINT_COMPUTE) {
				lastComputeCmd = command;
				lastComputeSet = frame.set;
				lastComputeEpoch = frame.nonUpdateAfterBindEpoch;
			}
			if (IrisBench.ENABLED) {
				IrisBench.inc(IrisBench.C_VK_BIND_SET0);
			}
		}
	}

	public Frame frame() {
		long submission = ((VulkanCommandEncoderAccessor) VulkanCommandBridge.encoder()).iris$getCurrentSubmitIndex();
		var frame = this.frames[Math.floorMod(submission, this.frames.length)];
		frame.begin(submission);
		return frame;
	}

	public long drawLayout(List<net.irisshaders.iris.pipeline.transform.ShaderResourceLayout.Descriptor> descriptors) {
		return this.sharedLayouts.drawLayout(descriptors);
	}

	public List<VulkanShaderBindings.LayoutBinding> drawLayoutKey(long layout) {
		return this.sharedLayouts.drawLayoutKey(layout);
	}

	/** Indices stay assigned until this dimension's heap is destroyed. */
	public int addImage(ImageSampler image) {
		if (this.imageCount == this.layout.images()) {
			throw new IllegalArgumentException("shader pack exceeds Vulkan image heap capacity: " + this.layout.images());
		}
		int index = this.imageCount++;
		this.frame().writeImage(index, image.imageView(), image.imageLayout());
		return index;
	}

	public int addSampler(long sampler) {
		int index = this.samplerIndices.getOrDefault(sampler, -1);
		if (index >= 0) return index;
		index = this.samplerIndices.size();
		if (index == this.layout.samplers()) {
			throw new IllegalArgumentException("shader pack exceeds Vulkan sampler heap capacity: " + this.layout.samplers());
		}
		this.samplerIndices.put(sampler, index);
		this.frame().writeSampler(index, sampler);
		return index;
	}

	public int addBuffer(ShaderStorageBuffer buffer) {
		return this.addBuffer(buffer::slice);
	}

	public int addBuffer(Supplier<GpuBufferSlice> buffer) {
		int index = this.buffers.size();
		if (index == this.layout.buffers()) {
			throw new IllegalArgumentException("shader pack exceeds Vulkan buffer heap capacity: " + this.layout.buffers());
		}
		this.buffers.add(buffer);
		this.frame().writeBuffer(index, buffer.get());
		return index;
	}

	int addStorageImage(LongSupplier view) {
		int index = this.storageImages.size();
		if (index == this.layout.storageImages()) {
			throw new IllegalArgumentException("shader pack exceeds Vulkan storage image heap capacity: " + this.layout.storageImages());
		}
		this.storageImages.add(view);
		return index;
	}

	void updateStorageImages(int[] indices) {
		if (indices.length == 0) return;
		var frame = this.frame();
		for (int index : indices) {
			frame.writeStorageImage(index, this.storageImages.get(index).getAsLong());
		}
	}

	public void update(DescriptorIndices indices, ImageSampler sampled) {
		var frame = this.frame();
		frame.writeImage(indices.image(), sampled.imageView(), sampled.imageLayout());
		frame.writeSampler(indices.sampler(), sampled.sampler());
	}

	@Override
	public void close() {
		if (this.closed) return;
		this.closed = true;
		if (this.mipmapCounter != null) this.mipmapCounter.close();
		if (this.pool != 0) {
			VK10.vkDestroyDescriptorPool(this.device, this.pool, null);
			this.pool = 0;
		}
	}

	public long sampler(GlSampler sampler) {
		return this.sampler(sampler.description());
	}

	public long sampler(GlSampler.Description description) {
		return this.sharedLayouts.sampler(description);
	}

	public long sampler(GlSampler.Description state, boolean comparison) {
		return this.sharedLayouts.sampler(state, comparison);
	}

	public sealed interface Entry permits ImageSampler, TexelBuffer {
	}

	public record TexelBuffer(long bufferView) implements Entry {
	}

	public record ImageSampler(long imageView, long sampler, int imageLayout) implements Entry {
	}

	public class Frame {
		private static final int STACK_FLUSH_THRESHOLD = 16;
		private final long set;
		private final long[] writtenImageViews;
		private final int[] writtenImageLayouts;
		private final long[] pendingImageViews;
		private final int[] pendingImageLayouts;
		private final boolean[] imageDirty;
		private final boolean[] imageQueued;
		private final int[] dirtyImages;
		private int dirtyImageCount;
		private int pendingImageCount;

		private final long[] writtenSamplers;
		private final long[] pendingSamplers;
		private final boolean[] samplerDirty;
		private final boolean[] samplerQueued;
		private final int[] dirtySamplers;
		private int dirtySamplerCount;
		private int pendingSamplerCount;

		private final long[] writtenBuffers;
		private final long[] writtenBufferOffsets;
		private final long[] writtenBufferRanges;
		private final long[] pendingBuffers;
		private final long[] pendingBufferOffsets;
		private final long[] pendingBufferRanges;
		private final boolean[] bufferDirty;
		private final boolean[] bufferQueued;
		private final int[] dirtyBuffers;
		private int dirtyBufferCount;
		private int pendingBufferCount;

		private final long[] writtenStorageImages;
		private final long[] pendingStorageImages;
		private final boolean[] storageImageDirty;
		private final boolean[] storageImageQueued;
		private final int[] dirtyStorageImages;
		private int dirtyStorageImageCount;
		private int pendingStorageImageCount;

		private long writtenFrameUboBuffer;
		private long writtenFrameUboOffset;
		private long writtenFrameUboRange;
		private long pendingFrameUboBuffer;
		private long pendingFrameUboOffset;
		private long pendingFrameUboRange;
		private boolean frameUboDirty;

		private int nonUpdateAfterBindEpoch;
		private long submission = -1;

		private Frame(long set) {
			this.set = set;
			int imageCap = layout.images();
			this.writtenImageViews = new long[imageCap];
			this.writtenImageLayouts = new int[imageCap];
			this.pendingImageViews = new long[imageCap];
			this.pendingImageLayouts = new int[imageCap];
			this.imageDirty = new boolean[imageCap];
			this.imageQueued = new boolean[imageCap];
			this.dirtyImages = new int[imageCap];

			int samplerCap = layout.samplers();
			this.writtenSamplers = new long[samplerCap];
			this.pendingSamplers = new long[samplerCap];
			this.samplerDirty = new boolean[samplerCap];
			this.samplerQueued = new boolean[samplerCap];
			this.dirtySamplers = new int[samplerCap];

			int bufferCap = layout.buffers();
			this.writtenBuffers = new long[bufferCap];
			this.writtenBufferOffsets = new long[bufferCap];
			this.writtenBufferRanges = new long[bufferCap];
			this.pendingBuffers = new long[bufferCap];
			this.pendingBufferOffsets = new long[bufferCap];
			this.pendingBufferRanges = new long[bufferCap];
			this.bufferDirty = new boolean[bufferCap];
			this.bufferQueued = new boolean[bufferCap];
			this.dirtyBuffers = new int[bufferCap];

			int storageImageCap = layout.storageImages();
			this.writtenStorageImages = new long[storageImageCap];
			this.pendingStorageImages = new long[storageImageCap];
			this.storageImageDirty = new boolean[storageImageCap];
			this.storageImageQueued = new boolean[storageImageCap];
			this.dirtyStorageImages = new int[storageImageCap];
		}

		private void clearPending() {
			this.clearDirtyImages();
			this.clearDirtySamplers();
			this.clearDirtyBuffers();
			this.clearDirtyStorageImages();
			this.frameUboDirty = false;
		}

		private void clearDirtyImages() {
			for (int i = 0; i < this.dirtyImageCount; i++) {
				int idx = this.dirtyImages[i];
				this.imageDirty[idx] = false;
				this.imageQueued[idx] = false;
			}
			this.dirtyImageCount = 0;
			this.pendingImageCount = 0;
		}

		private void clearDirtySamplers() {
			for (int i = 0; i < this.dirtySamplerCount; i++) {
				int idx = this.dirtySamplers[i];
				this.samplerDirty[idx] = false;
				this.samplerQueued[idx] = false;
			}
			this.dirtySamplerCount = 0;
			this.pendingSamplerCount = 0;
		}

		private void clearDirtyBuffers() {
			for (int i = 0; i < this.dirtyBufferCount; i++) {
				int idx = this.dirtyBuffers[i];
				this.bufferDirty[idx] = false;
				this.bufferQueued[idx] = false;
			}
			this.dirtyBufferCount = 0;
			this.pendingBufferCount = 0;
		}

		private void clearDirtyStorageImages() {
			for (int i = 0; i < this.dirtyStorageImageCount; i++) {
				int idx = this.dirtyStorageImages[i];
				this.storageImageDirty[idx] = false;
				this.storageImageQueued[idx] = false;
			}
			this.dirtyStorageImageCount = 0;
			this.pendingStorageImageCount = 0;
		}

		private void begin(long submission) {
			if (this.submission == submission) return;
			this.submission = submission;
			this.clearPending();
			for (int i = 0; i < buffers.size(); i++) {
				this.writeBuffer(i, buffers.get(i).get());
			}
			if (frameUniforms != null) {
				this.writeFrameUniforms(frameUniforms);
			}
		}

		public long submission() {
			return this.submission;
		}

		public void writeBuffer(int index, GpuBufferSlice slice) {
			long buffer = ((VulkanGpuBuffer) slice.buffer()).vkBuffer();
			long offset = slice.offset();
			long range = slice.length();
			if (this.writtenBuffers[index] == buffer
				&& this.writtenBufferOffsets[index] == offset
				&& this.writtenBufferRanges[index] == range) {
				if (this.bufferDirty[index]) {
					this.bufferDirty[index] = false;
					this.pendingBufferCount--;
				}
				return;
			}
			this.pendingBuffers[index] = buffer;
			this.pendingBufferOffsets[index] = offset;
			this.pendingBufferRanges[index] = range;
			if (!this.bufferDirty[index]) {
				this.bufferDirty[index] = true;
				this.pendingBufferCount++;
				if (!this.bufferQueued[index]) {
					this.bufferQueued[index] = true;
					this.dirtyBuffers[this.dirtyBufferCount++] = index;
				}
			}
		}

		public void writeFrameUniforms(GpuBufferSlice slice) {
			long buffer = ((VulkanGpuBuffer) slice.buffer()).vkBuffer();
			long offset = slice.offset();
			long range = slice.length();
			if (this.writtenFrameUboBuffer == buffer
				&& this.writtenFrameUboOffset == offset
				&& this.writtenFrameUboRange == range) {
				this.frameUboDirty = false;
				return;
			}
			this.pendingFrameUboBuffer = buffer;
			this.pendingFrameUboOffset = offset;
			this.pendingFrameUboRange = range;
			this.frameUboDirty = true;
		}

		public void writeImage(int index, long view, int imageLayout) {
			if (this.writtenImageViews[index] == view && this.writtenImageLayouts[index] == imageLayout) {
				if (this.imageDirty[index]) {
					this.imageDirty[index] = false;
					this.pendingImageCount--;
				}
				return;
			}
			this.pendingImageViews[index] = view;
			this.pendingImageLayouts[index] = imageLayout;
			if (!this.imageDirty[index]) {
				this.imageDirty[index] = true;
				this.pendingImageCount++;
				if (!this.imageQueued[index]) {
					this.imageQueued[index] = true;
					this.dirtyImages[this.dirtyImageCount++] = index;
				}
			}
		}

		public void writeSampler(int index, long sampler) {
			if (this.writtenSamplers[index] == sampler) {
				if (this.samplerDirty[index]) {
					this.samplerDirty[index] = false;
					this.pendingSamplerCount--;
				}
				return;
			}
			this.pendingSamplers[index] = sampler;
			if (!this.samplerDirty[index]) {
				this.samplerDirty[index] = true;
				this.pendingSamplerCount++;
				if (!this.samplerQueued[index]) {
					this.samplerQueued[index] = true;
					this.dirtySamplers[this.dirtySamplerCount++] = index;
				}
			}
		}

		public void writeStorageImage(int index, long view) {
			if (this.writtenStorageImages[index] == view) {
				if (this.storageImageDirty[index]) {
					this.storageImageDirty[index] = false;
					this.pendingStorageImageCount--;
				}
				return;
			}
			this.pendingStorageImages[index] = view;
			if (!this.storageImageDirty[index]) {
				this.storageImageDirty[index] = true;
				this.pendingStorageImageCount++;
				if (!this.storageImageQueued[index]) {
					this.storageImageQueued[index] = true;
					this.dirtyStorageImages[this.dirtyStorageImageCount++] = index;
				}
			}
		}

		public void flushDescriptors() {
			int imageCount = this.pendingImageCount + this.pendingSamplerCount + this.pendingStorageImageCount;
			int bufferCount = this.pendingBufferCount + (this.frameUboDirty ? 1 : 0);
			int count = imageCount + bufferCount;
			if (count == 0) {
				if (this.dirtyImageCount != 0) this.clearDirtyImages();
				if (this.dirtySamplerCount != 0) this.clearDirtySamplers();
				if (this.dirtyBufferCount != 0) this.clearDirtyBuffers();
				if (this.dirtyStorageImageCount != 0) this.clearDirtyStorageImages();
				return;
			}
			int writeBytes = count * VkWriteDescriptorSet.SIZEOF;
			int imageBytes = imageCount * VkDescriptorImageInfo.SIZEOF;
			int totalBytes = writeBytes + imageBytes + bufferCount * VkDescriptorBufferInfo.SIZEOF;
			if (count <= STACK_FLUSH_THRESHOLD) {
				try (var stack = MemoryStack.stackPush()) {
					var allocation = stack.calloc(totalBytes);
					this.flushInto(MemoryUtil.memAddress(allocation), count, imageCount, bufferCount, writeBytes, imageBytes);
				}
			} else {
				var allocation = MemoryUtil.memCalloc(totalBytes);
				try {
					this.flushInto(MemoryUtil.memAddress(allocation), count, imageCount, bufferCount, writeBytes, imageBytes);
				} finally {
					MemoryUtil.memFree(allocation);
				}
			}
		}

		private void flushInto(long address, int count, int imageCount, int bufferCount, int writeBytes, int imageBytes) {
			var writes = VkWriteDescriptorSet.create(address, count);
			var images = imageCount > 0 ? VkDescriptorImageInfo.create(address + writeBytes, imageCount) : null;
			var bufferInfos = bufferCount > 0 ? VkDescriptorBufferInfo.create(address + writeBytes + imageBytes, bufferCount) : null;
			int i = 0;
			int imageIndex = 0;
			int bufferIndex = 0;

			for (int k = 0; k < this.dirtySamplerCount; k++) {
				int idx = this.dirtySamplers[k];
				if (!this.samplerDirty[idx]) continue;
				var write = writes.get(i++).sType$Default().dstSet(this.set).dstBinding(VulkanHeapLayout.SAMPLERS_BINDING)
					.dstArrayElement(idx).descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLER).descriptorCount(1);
				images.get(imageIndex).imageView(0L).sampler(this.pendingSamplers[idx]).imageLayout(0);
				images.position(imageIndex).limit(imageIndex + 1);
				write.pImageInfo(images);
				images.position(0).limit(imageCount);
				imageIndex++;
			}

			for (int k = 0; k < this.dirtyImageCount; k++) {
				int idx = this.dirtyImages[k];
				if (!this.imageDirty[idx]) continue;
				var write = writes.get(i++).sType$Default().dstSet(this.set).dstBinding(VulkanHeapLayout.IMAGES_BINDING)
					.dstArrayElement(idx).descriptorType(VK10.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE).descriptorCount(1);
				images.get(imageIndex).imageView(this.pendingImageViews[idx]).sampler(0L).imageLayout(this.pendingImageLayouts[idx]);
				images.position(imageIndex).limit(imageIndex + 1);
				write.pImageInfo(images);
				images.position(0).limit(imageCount);
				imageIndex++;
			}

			for (int k = 0; k < this.dirtyStorageImageCount; k++) {
				int idx = this.dirtyStorageImages[k];
				if (!this.storageImageDirty[idx]) continue;
				var write = writes.get(i++).sType$Default().dstSet(this.set)
					.dstBinding(VulkanHeapLayout.STORAGE_IMAGES_BINDING + idx)
					.dstArrayElement(0).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1);
				images.get(imageIndex).imageView(this.pendingStorageImages[idx]).sampler(0L).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
				images.position(imageIndex).limit(imageIndex + 1);
				write.pImageInfo(images);
				images.position(0).limit(imageCount);
				imageIndex++;
			}

			for (int k = 0; k < this.dirtyBufferCount; k++) {
				int idx = this.dirtyBuffers[k];
				if (!this.bufferDirty[idx]) continue;
				var write = writes.get(i++).sType$Default().dstSet(this.set).dstBinding(VulkanHeapLayout.BUFFERS_BINDING)
					.dstArrayElement(idx).descriptorType(VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
				bufferInfos.get(bufferIndex).buffer(this.pendingBuffers[idx])
					.offset(this.pendingBufferOffsets[idx]).range(this.pendingBufferRanges[idx]);
				bufferInfos.position(bufferIndex).limit(bufferIndex + 1);
				write.pBufferInfo(bufferInfos);
				bufferInfos.position(0).limit(bufferCount);
				bufferIndex++;
			}

			if (this.frameUboDirty) {
				var write = writes.get(i++).sType$Default().dstSet(this.set).dstBinding(VulkanHeapLayout.FRAME_UNIFORMS_BINDING)
					.dstArrayElement(0).descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1);
				bufferInfos.get(bufferIndex).buffer(this.pendingFrameUboBuffer)
					.offset(this.pendingFrameUboOffset).range(this.pendingFrameUboRange);
				bufferInfos.position(bufferIndex).limit(bufferIndex + 1);
				write.pBufferInfo(bufferInfos);
				bufferInfos.position(0).limit(bufferCount);
				bufferIndex++;
			}

			VK10.vkUpdateDescriptorSets(device, writes, null);
			if (IrisBench.ENABLED) {
				IrisBench.inc(IrisBench.C_VK_UPDATE_SET0);
			}

			for (int k = 0; k < this.dirtySamplerCount; k++) {
				int idx = this.dirtySamplers[k];
				if (this.samplerDirty[idx]) {
					this.writtenSamplers[idx] = this.pendingSamplers[idx];
					this.samplerDirty[idx] = false;
				}
				this.samplerQueued[idx] = false;
			}
			this.dirtySamplerCount = 0;
			this.pendingSamplerCount = 0;

			for (int k = 0; k < this.dirtyImageCount; k++) {
				int idx = this.dirtyImages[k];
				if (this.imageDirty[idx]) {
					this.writtenImageViews[idx] = this.pendingImageViews[idx];
					this.writtenImageLayouts[idx] = this.pendingImageLayouts[idx];
					this.imageDirty[idx] = false;
				}
				this.imageQueued[idx] = false;
			}
			this.dirtyImageCount = 0;
			this.pendingImageCount = 0;

			for (int k = 0; k < this.dirtyBufferCount; k++) {
				int idx = this.dirtyBuffers[k];
				if (this.bufferDirty[idx]) {
					this.writtenBuffers[idx] = this.pendingBuffers[idx];
					this.writtenBufferOffsets[idx] = this.pendingBufferOffsets[idx];
					this.writtenBufferRanges[idx] = this.pendingBufferRanges[idx];
					this.bufferDirty[idx] = false;
				}
				this.bufferQueued[idx] = false;
			}
			this.dirtyBufferCount = 0;
			this.pendingBufferCount = 0;

			if (this.pendingStorageImageCount > 0) {
				for (int k = 0; k < this.dirtyStorageImageCount; k++) {
					int idx = this.dirtyStorageImages[k];
					if (this.storageImageDirty[idx]) {
						this.writtenStorageImages[idx] = this.pendingStorageImages[idx];
						this.storageImageDirty[idx] = false;
					}
					this.storageImageQueued[idx] = false;
				}
				this.dirtyStorageImageCount = 0;
				this.pendingStorageImageCount = 0;
				this.nonUpdateAfterBindEpoch++;
			} else if (this.dirtyStorageImageCount != 0) {
				this.clearDirtyStorageImages();
			}

			if (this.frameUboDirty) {
				this.writtenFrameUboBuffer = this.pendingFrameUboBuffer;
				this.writtenFrameUboOffset = this.pendingFrameUboOffset;
				this.writtenFrameUboRange = this.pendingFrameUboRange;
				this.frameUboDirty = false;
				this.nonUpdateAfterBindEpoch++;
			}
		}

	}
}
