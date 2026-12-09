package net.irisshaders.iris.vulkan;

import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import net.irisshaders.iris.bench.IrisBench;
import net.irisshaders.iris.gl.buffer.ShaderStorageBuffer;
import net.irisshaders.iris.gl.sampler.SamplerHolder.TextureBinding;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.samplers.SamplerHeapLayout;
import net.irisshaders.iris.samplers.VulkanHeapLayout;
import net.irisshaders.iris.shaderpack.FilledIndirectPointer;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import org.joml.Vector4fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

import static org.lwjgl.vulkan.KHRSynchronization2.*;

public class VulkanShaderBindings {
	private final VulkanPackResources pack;
	private final VulkanSamplerHeap heap;
	private final PackSamplerEntry[] packSamplers;
	private final DrawSamplerEntry[] drawSamplers;
	private final DrawResourceEntry[] drawResources;
	private final int[] storageImages;
	private final ShaderStorageBuffer[] packStorageBuffers;
	private final boolean[] packStorageBufferWrites;
	private final long sampledStages;
	private final long storageImageStages;
	private final long storageBufferStages;
	private final long uniformStages;
	private final int totalDrawWrites;
	private final int totalDrawImageInfos;
	private final int drawTexelCount;
	private final boolean hasDrawBuffers;
	private final long drawLayout;
	private long lastValidatedSubmission = Long.MIN_VALUE;
	// Reusable scratch array for Set 1 push descriptor deduplication (render-thread only).
	private long[] resolvedDrawValues;

	public VulkanShaderBindings(ProgramSamplers resources, net.irisshaders.iris.pipeline.transform.PatchedShader shader) {
		this.pack = (VulkanPackResources) resources.getPackSamplers().getResources();
		this.heap = this.pack.getSamplerHeap();
		this.storageImages = shader.layout().descriptors().stream().filter(d -> d.kind() == ShaderResourceLayout.Kind.IMAGE)
			.mapToInt(d -> d.binding() - VulkanHeapLayout.STORAGE_IMAGES_BINDING).distinct().toArray();
		if (shader.layout().uniformBufferSize() > 0) {
			try (var stack = MemoryStack.stackPush()) {
				var properties = VkPhysicalDeviceProperties.calloc(stack);
				VK10.vkGetPhysicalDeviceProperties(VulkanCommandBridge.getDevice().vkDevice().getPhysicalDevice(), properties);
				if (shader.layout().uniformBufferSize() > Integer.toUnsignedLong(properties.limits().maxUniformBufferRange())) {
					throw new IllegalArgumentException("uniform block exceeds maxUniformBufferRange");
				}
			}
		}
		var types = shader.layout().descriptors().stream().filter(d -> d.set() == SamplerHeapLayout.DRAW_DESCRIPTOR_SET
			&& d.kind() == ShaderResourceLayout.Kind.SAMPLER)
			.map(d -> SamplerHeapLayout.Type.valueOf(d.type())).collect(java.util.stream.Collectors.toSet());
		var drawResourceDescriptors = shader.layout().descriptors().stream().filter(d -> d.set() == SamplerHeapLayout.DRAW_DESCRIPTOR_SET
			&& d.kind() != ShaderResourceLayout.Kind.SAMPLER).toList();

		var slotBindings = new LinkedHashMap<SamplerHeapLayout.Slot, ProgramSamplers.SamplerBinding>();
		for (var sampler : resources.getSamplers().values()) {
			slotBindings.putIfAbsent(this.pack.getSlot(sampler.reference()), sampler);
		}

		var packList = new ArrayList<PackSamplerEntry>();
		for (var entry : slotBindings.entrySet()) {
			var slot = entry.getKey();
			if (this.pack.getLayout().isDraw(slot)) {
				continue;
			}
			var indices = Objects.requireNonNull(this.pack.descriptorIndices(slot), "unassigned sampler descriptor: " + slot);
			var texture = Objects.requireNonNull(entry.getValue().texture(), "missing pack texture binding: " + slot);
			packList.add(new PackSamplerEntry(indices.image(), indices.sampler(), texture, slot.type().glsl.endsWith("Shadow")));
		}
		this.packSamplers = packList.toArray(PackSamplerEntry[]::new);

		var plan = resources.getBindingPlan();
		var drawSlots = plan.slots().stream().filter(slot -> plan.heap().isDraw(slot) && types.contains(slot.type())).toList();
		var drawSamplerList = new ArrayList<DrawSamplerEntry>(drawSlots.size());
		int imageSamplers = 0;
		int texels = 0;
		int element = 0;
		SamplerHeapLayout.Type previous = null;
		for (var slot : drawSlots) {
			if (slot.type() != previous) {
				previous = slot.type();
				element = 0;
			}
			var binding = Objects.requireNonNull(slotBindings.get(slot), "missing draw sampler binding: " + slot);
			if (binding.texture() != null) {
				imageSamplers++;
			} else {
				texels++;
			}
			drawSamplerList.add(new DrawSamplerEntry(slot.type().binding(), element++, binding.texture(),
				binding.texelBuffer(), slot.type().glsl.endsWith("Shadow")));
		}
		this.drawSamplers = drawSamplerList.toArray(DrawSamplerEntry[]::new);

		var drawResourceList = new ArrayList<DrawResourceEntry>(drawResourceDescriptors.size());
		int storageImages = 0;
		boolean buffers = false;
		var images = resources.getImages();
		for (var descriptor : drawResourceDescriptors) {
			boolean isImage = descriptor.kind() == ShaderResourceLayout.Kind.IMAGE;
			ProgramSamplers.ImageBinding imageBinding = isImage ? images.get(descriptor.name()) : null;
			if (isImage) {
				storageImages++;
			} else {
				buffers = true;
			}
			drawResourceList.add(new DrawResourceEntry(descriptor.binding(), descriptorType(descriptor), isImage,
				imageBinding, descriptor.name(), descriptor.access().writes()));
		}
		this.drawResources = drawResourceList.toArray(DrawResourceEntry[]::new);
		long sSampled = 0L;
		long sStorageImg = 0L;
		long sStorageBuf = 0L;
		long sUniform = 0L;
		var ssboMap = new LinkedHashMap<Integer, ShaderStorageBuffer>();
		var ssboWriteMap = new LinkedHashMap<Integer, Boolean>();
		for (var descriptor : shader.layout().descriptors()) {
			long stages = pipelineStageMask(descriptor);
			switch (descriptor.kind()) {
				case SAMPLER -> sSampled |= stages;
				case IMAGE -> sStorageImg |= stages;
				case STORAGE_BUFFER -> {
					sStorageBuf |= stages;
					int first = descriptor.originalBinding() == null ? 0 : descriptor.originalBinding();
					boolean writes = descriptor.access().writes();
					for (int i = 0; i < descriptor.count(); i++) {
						int binding = Math.addExact(first, i);
						ssboMap.putIfAbsent(binding, this.pack.storageBuffer(binding));
						ssboWriteMap.merge(binding, writes, Boolean::logicalOr);
					}
				}
				case UNIFORM_BUFFER -> sUniform |= stages;
			}
		}
		this.packStorageBuffers = ssboMap.values().toArray(ShaderStorageBuffer[]::new);
		this.packStorageBufferWrites = new boolean[this.packStorageBuffers.length];
		int sbIdx = 0;
		for (var entry : ssboMap.entrySet()) {
			this.packStorageBufferWrites[sbIdx++] = Boolean.TRUE.equals(ssboWriteMap.get(entry.getKey()));
		}
		this.sampledStages = sSampled;
		this.storageImageStages = sStorageImg;
		this.storageBufferStages = sStorageBuf;
		this.uniformStages = sUniform;
		this.totalDrawWrites = this.drawSamplers.length + this.drawResources.length;
		this.totalDrawImageInfos = imageSamplers + storageImages;
		this.drawTexelCount = texels;
		this.hasDrawBuffers = buffers;
		this.drawLayout = this.heap.drawLayout(shader.layout().descriptors());
		this.resolvedDrawValues = new long[Math.max(16, this.totalDrawWrites * 3 + 4)];
	}

	public long drawLayout() { return this.drawLayout; }

	private static long pipelineStageMask(ShaderResourceLayout.Descriptor descriptor) {
		long mask = 0L;
		for (var stage : descriptor.stages()) {
			mask |= switch (stage) {
				case VERTEX -> VK_PIPELINE_STAGE_2_VERTEX_SHADER_BIT_KHR;
				case GEOMETRY -> VK_PIPELINE_STAGE_2_GEOMETRY_SHADER_BIT_KHR;
				case TESS_CONTROL -> VK_PIPELINE_STAGE_2_TESSELLATION_CONTROL_SHADER_BIT_KHR;
				case TESS_EVAL -> VK_PIPELINE_STAGE_2_TESSELLATION_EVALUATION_SHADER_BIT_KHR;
				case FRAGMENT -> VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT_KHR;
				case COMPUTE -> VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR;
			};
		}
		return mask;
	}

	private static long resolveImageHandle(TextureBinding binding, VulkanTextureState textures) {
		if (binding.image() != null) {
			var custom = binding.image().get();
			return custom instanceof VulkanImage vkImage ? vkImage.getImage() : 0L;
		}
		var view = binding.texture().get();
		if (view == null) {
			return 0L;
		}
		var tex = view.texture();
		if (textures != null) {
			textures.beforeAccess(tex);
		}
		return ((VulkanGpuTexture) tex).vkImage();
	}

	public void syncForGraphicsPass(VulkanSynchronization sync, VulkanTextureState textures,
		RenderPassDescriptor descriptor, boolean anyBlend) {
		if (this.drawTexelCount > 0 || this.hasDrawBuffers) {
			textures.flush();
			sync.sync(VulkanSynchronization.GRAPHICS, VulkanSynchronization.GRAPHICS_READS, VulkanSynchronization.GRAPHICS_WRITES);
			return;
		}
		this.syncCompositeShared(sync, textures);
		var subpass = descriptor.layout().subpass(0);
		var colors = subpass.colorAttachments();
		for (int i = 0; i < colors.size(); i++) {
			int attachmentIndex = colors.getByte(i);
			if (attachmentIndex < 0) continue;
			var att = descriptor.attachments().get(attachmentIndex);
			long img = ((VulkanGpuTexture) att.textureView().texture()).vkImage();
			long attReads = (anyBlend || att.clearValue() == null) ? VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT_KHR : 0L;
			sync.writeImage(img, VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT_KHR, attReads, VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT_KHR);
		}
		sync.commitBatch(IrisBench.C_BARRIER_COMPOSITE);
	}

	public void syncForCompositePass(VulkanSynchronization sync, VulkanTextureState textures,
		List<GpuTextureView> colors, Vector4fc[] clearColors, boolean anyBlend) {
		if (this.drawTexelCount > 0 || this.hasDrawBuffers) {
			textures.flush();
			sync.sync(VulkanSynchronization.GRAPHICS, VulkanSynchronization.GRAPHICS_READS, VulkanSynchronization.GRAPHICS_WRITES);
			return;
		}
		this.syncCompositeShared(sync, textures);
		for (int i = 0; i < colors.size(); i++) {
			var view = colors.get(i);
			if (view == null) continue;
			long img = ((VulkanGpuTexture) view.texture()).vkImage();
			boolean cleared = clearColors != null && clearColors[i] != null;
			long attReads = (anyBlend || !cleared) ? VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT_KHR : 0L;
			sync.writeImage(img, VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT_KHR, attReads, VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT_KHR);
		}
		sync.commitBatch(IrisBench.C_BARRIER_COMPOSITE);
	}

	private void syncCompositeShared(VulkanSynchronization sync, VulkanTextureState textures) {
		long readStage = this.sampledStages != 0L ? this.sampledStages : VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT_KHR;
		long imgStorageStage = this.storageImageStages != 0L ? this.storageImageStages : VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT_KHR;
		long bufStorageStage = this.storageBufferStages != 0L ? this.storageBufferStages : VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT_KHR;

		for (int i = 0; i < this.packSamplers.length; i++) {
			resolveImageHandle(this.packSamplers[i].binding(), textures);
		}
		for (int i = 0; i < this.drawSamplers.length; i++) {
			var entry = this.drawSamplers[i];
			if (entry.texture() != null) {
				resolveImageHandle(entry.texture(), textures);
			}
		}
		for (int i = 0; i < this.drawResources.length; i++) {
			var res = this.drawResources[i];
			if (res.isImage() && res.imageBinding().image() == null) {
				textures.beforeAccess(res.imageBinding().texture().get().texture());
			}
		}

		sync.beginBatch();
		for (int i = 0; i < this.packSamplers.length; i++) {
			long img = resolveImageHandle(this.packSamplers[i].binding(), null);
			if (img != 0L) {
				sync.readImage(img, readStage, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT_KHR);
			}
		}
		for (int i = 0; i < this.drawSamplers.length; i++) {
			var entry = this.drawSamplers[i];
			if (entry.texture() != null) {
				long img = resolveImageHandle(entry.texture(), null);
				if (img != 0L) {
					sync.readImage(img, readStage, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT_KHR);
				}
			}
		}
		for (int i = 0; i < this.drawResources.length; i++) {
			var res = this.drawResources[i];
			if (res.isImage()) {
				var ib = res.imageBinding();
				long img = ib.image() != null
					? ((VulkanImage) ib.image().get()).getImage()
					: ((VulkanGpuTexture) ib.texture().get().texture()).vkImage();
				if (img != 0L) {
					if (res.writes()) {
						sync.writeImage(img, imgStorageStage, VK_ACCESS_2_SHADER_STORAGE_READ_BIT_KHR, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT_KHR);
					} else {
						sync.readImage(img, imgStorageStage, VK_ACCESS_2_SHADER_STORAGE_READ_BIT_KHR);
					}
				}
			}
		}
		for (int i = 0; i < this.packStorageBuffers.length; i++) {
			long buf = ((VulkanGpuBuffer) this.packStorageBuffers[i].buffer()).vkBuffer();
			if (this.packStorageBufferWrites[i]) {
				sync.writeBuffer(buf, bufStorageStage, VK_ACCESS_2_SHADER_STORAGE_READ_BIT_KHR, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT_KHR);
			} else {
				sync.readBuffer(buf, bufStorageStage, VK_ACCESS_2_SHADER_STORAGE_READ_BIT_KHR);
			}
		}
		if (this.uniformStages != 0L) {
			long frameUbo = this.heap.frameUniformsBuffer();
			if (frameUbo != 0L) {
				sync.readBuffer(frameUbo, this.uniformStages, VK_ACCESS_2_UNIFORM_READ_BIT_KHR);
			}
		}
	}

	public void syncForComputePass(VulkanSynchronization sync, VulkanTextureState textures, FilledIndirectPointer indirect) {
		if (this.drawTexelCount > 0 || this.hasDrawBuffers) {
			textures.flush();
			sync.sync(VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR
					| (indirect == null ? 0 : VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT_KHR),
				VK_ACCESS_2_SHADER_READ_BIT_KHR | VK_ACCESS_2_UNIFORM_READ_BIT_KHR
					| (indirect == null ? 0 : VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT_KHR), VK_ACCESS_2_SHADER_WRITE_BIT_KHR);
			return;
		}
		for (int i = 0; i < this.packSamplers.length; i++) {
			resolveImageHandle(this.packSamplers[i].binding(), textures);
		}
		for (int i = 0; i < this.drawSamplers.length; i++) {
			var entry = this.drawSamplers[i];
			if (entry.texture() != null) {
				resolveImageHandle(entry.texture(), textures);
			}
		}
		for (int i = 0; i < this.drawResources.length; i++) {
			var res = this.drawResources[i];
			if (res.isImage() && res.imageBinding().image() == null) {
				textures.beforeAccess(res.imageBinding().texture().get().texture());
			}
		}

		sync.beginBatch();
		for (int i = 0; i < this.packSamplers.length; i++) {
			long img = resolveImageHandle(this.packSamplers[i].binding(), null);
			if (img != 0L) {
				sync.readImage(img, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT_KHR);
			}
		}
		for (int i = 0; i < this.drawSamplers.length; i++) {
			var entry = this.drawSamplers[i];
			if (entry.texture() != null) {
				long img = resolveImageHandle(entry.texture(), null);
				if (img != 0L) {
					sync.readImage(img, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT_KHR);
				}
			}
		}
		for (int i = 0; i < this.drawResources.length; i++) {
			var res = this.drawResources[i];
			if (res.isImage()) {
				var ib = res.imageBinding();
				long img = ib.image() != null
					? ((VulkanImage) ib.image().get()).getImage()
					: ((VulkanGpuTexture) ib.texture().get().texture()).vkImage();
				if (img != 0L) {
					if (res.writes()) {
						sync.writeImage(img, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
							VK_ACCESS_2_SHADER_STORAGE_READ_BIT_KHR, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT_KHR);
					} else {
						sync.readImage(img, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR, VK_ACCESS_2_SHADER_STORAGE_READ_BIT_KHR);
					}
				}
			}
		}
		for (int i = 0; i < this.packStorageBuffers.length; i++) {
			long buf = ((VulkanGpuBuffer) this.packStorageBuffers[i].buffer()).vkBuffer();
			if (this.packStorageBufferWrites[i]) {
				sync.writeBuffer(buf, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
					VK_ACCESS_2_SHADER_STORAGE_READ_BIT_KHR, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT_KHR);
			} else {
				sync.readBuffer(buf, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR, VK_ACCESS_2_SHADER_STORAGE_READ_BIT_KHR);
			}
		}
		if (this.uniformStages != 0L) {
			long frameUbo = this.heap.frameUniformsBuffer();
			if (frameUbo != 0L) {
				sync.readBuffer(frameUbo, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR, VK_ACCESS_2_UNIFORM_READ_BIT_KHR);
			}
		}
		if (indirect != null) {
			sync.readBuffer(((VulkanGpuBuffer) indirect.buffer()).vkBuffer(),
				VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT_KHR, VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT_KHR);
		}
		sync.commitBatch(IrisBench.C_BARRIER_COMPUTE);
	}

	public void bind(VkCommandBuffer command, long layout, int bindPoint, DrawUniforms uniforms) {
		this.bind(command, layout, bindPoint, uniforms, null);
	}

	private void ensureDrawScratch(int needed) {
		if (this.resolvedDrawValues.length < needed) {
			this.resolvedDrawValues = Arrays.copyOf(this.resolvedDrawValues, Math.max(needed, this.resolvedDrawValues.length * 2));
		}
	}

	public void bind(VkCommandBuffer command, long layout, int bindPoint, DrawUniforms uniforms, VulkanBindingState state) {
		long benchStart = IrisBench.isRecording() ? System.nanoTime() : 0L;
		var frame = this.heap.frame();
		long submission = frame.submission();
		if (this.lastValidatedSubmission != submission) {
			this.lastValidatedSubmission = submission;
			for (int i = 0; i < this.packSamplers.length; i++) {
				var entry = this.packSamplers[i];
				this.pack.updatePackSampler(this.heap, frame, entry.imageIndex(), entry.samplerIndex(), entry.binding(), entry.comparison());
			}
		}
		this.heap.updateStorageImages(this.storageImages);
		this.heap.bind(frame, command, bindPoint, state);
		if (this.totalDrawWrites == 0) {
			if (benchStart != 0L) {
				IrisBench.addTime(IrisBench.T_SHADER_BINDINGS, System.nanoTime() - benchStart);
			}
			return;
		}

		// Resolve all Set 1 descriptor values into a flat primitive buffer first so identical consecutive draws skip JNI + stack push.
		int valPos = 0;
		for (int i = 0; i < this.drawSamplers.length; i++) {
			var entry = this.drawSamplers[i];
			if (entry.texture() != null) {
				this.ensureDrawScratch(valPos + 2);
				this.resolvedDrawValues[valPos++] = VulkanPackResources.resolveImageView(entry.texture(), entry.comparison());
				this.resolvedDrawValues[valPos++] = VulkanPackResources.resolveSampler(this.heap, entry.texture(), entry.comparison());
			} else {
				this.ensureDrawScratch(valPos + 1);
				this.resolvedDrawValues[valPos++] = entry.texelBuffer().getAsLong();
			}
		}
		var uniformBuffers = this.hasDrawBuffers ? uniforms.uniformBuffers() : null;
		int totalBufferSlices = 0;
		for (int i = 0; i < this.drawResources.length; i++) {
			var res = this.drawResources[i];
			if (res.isImage()) {
				var image = res.imageBinding();
				long view = image.image() == null ? ((VulkanGpuTextureView) image.texture().get()).vkImageView() : image.image().get().getView();
				this.ensureDrawScratch(valPos + 1);
				this.resolvedDrawValues[valPos++] = view;
			} else {
				var directSlice = uniforms.singleUniformBuffer(res.name());
				if (directSlice != null) {
					this.ensureDrawScratch(valPos + 4);
					this.resolvedDrawValues[valPos++] = 1L;
					this.resolvedDrawValues[valPos++] = ((VulkanGpuBuffer) directSlice.buffer()).vkBuffer();
					this.resolvedDrawValues[valPos++] = directSlice.offset();
					this.resolvedDrawValues[valPos++] = directSlice.length();
					totalBufferSlices += 1;
				} else {
					var slices = uniformBuffers.get(res.name());
					int sliceCount = slices.size();
					this.ensureDrawScratch(valPos + 1 + sliceCount * 3);
					this.resolvedDrawValues[valPos++] = sliceCount;
					for (int j = 0; j < sliceCount; j++) {
						var slice = slices.get(j);
						this.resolvedDrawValues[valPos++] = ((VulkanGpuBuffer) slice.buffer()).vkBuffer();
						this.resolvedDrawValues[valPos++] = slice.offset();
						this.resolvedDrawValues[valPos++] = slice.length();
					}
					totalBufferSlices += sliceCount;
				}
			}
		}

		if (state != null && bindPoint == VK10.VK_PIPELINE_BIND_POINT_GRAPHICS
			&& !state.pushDescriptorsChanged(layout, this.drawLayout, this.resolvedDrawValues, valPos)) {
			if (benchStart != 0L) {
				IrisBench.addTime(IrisBench.T_SHADER_BINDINGS, System.nanoTime() - benchStart);
			}
			return;
		}

		try (var stack = MemoryStack.stackPush()) {
			var writes = VkWriteDescriptorSet.calloc(this.totalDrawWrites, stack);
			var imageInfos = this.totalDrawImageInfos > 0 ? VkDescriptorImageInfo.calloc(this.totalDrawImageInfos, stack) : null;
			var texelViews = this.drawTexelCount > 0 ? stack.mallocLong(this.drawTexelCount) : null;
			var bufferInfos = totalBufferSlices > 0 ? VkDescriptorBufferInfo.calloc(totalBufferSlices, stack) : null;
			int imageInfoIndex = 0;
			int texelIndex = 0;
			int bufferInfoIndex = 0;
			int readPos = 0;
			for (int i = 0; i < this.drawSamplers.length; i++) {
				var entry = this.drawSamplers[i];
				var write = writes.get(i).sType$Default().dstBinding(entry.dstBinding()).dstArrayElement(entry.dstArrayElement()).descriptorCount(1);
				if (entry.texture() != null) {
					long view = this.resolvedDrawValues[readPos++];
					long sampler = this.resolvedDrawValues[readPos++];
					imageInfos.get(imageInfoIndex).imageView(view).sampler(sampler).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
					imageInfos.position(imageInfoIndex).limit(imageInfoIndex + 1);
					write.descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(imageInfos);
					imageInfos.position(0).limit(this.totalDrawImageInfos);
					imageInfoIndex++;
				} else {
					texelViews.put(texelIndex, this.resolvedDrawValues[readPos++]);
					texelViews.position(texelIndex).limit(texelIndex + 1);
					write.descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER)
						.pTexelBufferView(texelViews);
					texelViews.position(0).limit(this.drawTexelCount);
					texelIndex++;
				}
			}
			int base = this.drawSamplers.length;
			for (int i = 0; i < this.drawResources.length; i++) {
				var res = this.drawResources[i];
				var write = writes.get(base + i).sType$Default().dstBinding(res.dstBinding()).descriptorType(res.descriptorType());
				if (res.isImage()) {
					long view = this.resolvedDrawValues[readPos++];
					imageInfos.get(imageInfoIndex).imageView(view).sampler(0L).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
					imageInfos.position(imageInfoIndex).limit(imageInfoIndex + 1);
					write.descriptorCount(1).pImageInfo(imageInfos);
					imageInfos.position(0).limit(this.totalDrawImageInfos);
					imageInfoIndex++;
					continue;
				}
				int sliceCount = (int) this.resolvedDrawValues[readPos++];
				for (int j = 0; j < sliceCount; j++) {
					bufferInfos.get(bufferInfoIndex + j)
						.buffer(this.resolvedDrawValues[readPos++])
						.offset(this.resolvedDrawValues[readPos++])
						.range(this.resolvedDrawValues[readPos++]);
				}
				bufferInfos.position(bufferInfoIndex).limit(bufferInfoIndex + sliceCount);
				write.descriptorCount(sliceCount).pBufferInfo(bufferInfos);
				bufferInfos.position(0).limit(totalBufferSlices);
				bufferInfoIndex += sliceCount;
			}
			VulkanCommandBridge.bindDrawDescriptors(command, bindPoint, layout, this.drawLayout, writes, stack);
			if (IrisBench.ENABLED) {
				IrisBench.inc(IrisBench.C_VK_PUSH_DESCRIPTORS);
			}
		} finally {
			if (benchStart != 0L) {
				IrisBench.addTime(IrisBench.T_SHADER_BINDINGS, System.nanoTime() - benchStart);
			}
		}
	}

	public static int descriptorType(ShaderResourceLayout.Descriptor descriptor) {
		return switch (descriptor.kind()) {
			case UNIFORM_BUFFER -> VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
			case STORAGE_BUFFER -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
			case IMAGE -> VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
			case SAMPLER -> SamplerHeapLayout.Type.valueOf(descriptor.type()).texelBuffer()
				? VK10.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER : VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
		};
	}

	public static int stageFlags(ShaderResourceLayout.Descriptor descriptor) {
		int stages = 0;
		for (var stage : descriptor.stages()) stages |= VulkanShaderCompiler.stageFlag(stage);
		return stages;
	}

	public record LayoutBinding(int binding, int type, int count, int stages) {
	}

	private record PackSamplerEntry(int imageIndex, int samplerIndex, TextureBinding binding, boolean comparison) {
	}

	private record DrawSamplerEntry(int dstBinding, int dstArrayElement, TextureBinding texture, LongSupplier texelBuffer, boolean comparison) {
	}

	private record DrawResourceEntry(int dstBinding, int descriptorType, boolean isImage, ProgramSamplers.ImageBinding imageBinding, String name, boolean writes) {
	}

}
