package net.irisshaders.iris.vulkan;

import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import net.irisshaders.iris.gl.sampler.SamplerHolder.TextureBinding;
import net.irisshaders.iris.pipeline.transform.ShaderResourceLayout;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.samplers.SamplerHeapLayout;
import net.irisshaders.iris.samplers.VulkanHeapLayout;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

public class VulkanShaderBindings {
	private final VulkanPackResources pack;
	private final VulkanSamplerHeap heap;
	private final PackSamplerEntry[] packSamplers;
	private final DrawSamplerEntry[] drawSamplers;
	private final DrawResourceEntry[] drawResources;
	private final int[] storageImages;
	private final int totalDrawWrites;
	private final int totalDrawImageInfos;
	private final int drawTexelCount;
	private final boolean hasDrawBuffers;
	private final long drawLayout;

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
				imageBinding, descriptor.name()));
		}
		this.drawResources = drawResourceList.toArray(DrawResourceEntry[]::new);
		this.totalDrawWrites = this.drawSamplers.length + this.drawResources.length;
		this.totalDrawImageInfos = imageSamplers + storageImages;
		this.drawTexelCount = texels;
		this.hasDrawBuffers = buffers;
		this.drawLayout = this.heap.drawLayout(shader.layout().descriptors());
	}

	public long drawLayout() { return this.drawLayout; }

	public void bind(VkCommandBuffer command, long layout, int bindPoint, DrawUniforms uniforms) {
		this.bind(command, layout, bindPoint, uniforms, null);
	}

	public void bind(VkCommandBuffer command, long layout, int bindPoint, DrawUniforms uniforms, VulkanBindingState state) {
		var frame = this.heap.frame();
		for (int i = 0; i < this.packSamplers.length; i++) {
			var entry = this.packSamplers[i];
			this.pack.updatePackSampler(this.heap, frame, entry.imageIndex(), entry.samplerIndex(), entry.binding(), entry.comparison());
		}
		this.heap.updateStorageImages(this.storageImages);
		this.heap.bind(frame, command, bindPoint, state);
		if (this.totalDrawWrites == 0) return;
		try (var stack = MemoryStack.stackPush()) {
			var writes = VkWriteDescriptorSet.calloc(this.totalDrawWrites, stack);
			var imageInfos = this.totalDrawImageInfos > 0 ? VkDescriptorImageInfo.calloc(this.totalDrawImageInfos, stack) : null;
			var texelViews = this.drawTexelCount > 0 ? stack.mallocLong(this.drawTexelCount) : null;
			int imageInfoIndex = 0;
			int texelIndex = 0;
			for (int i = 0; i < this.drawSamplers.length; i++) {
				var entry = this.drawSamplers[i];
				var write = writes.get(i).sType$Default().dstBinding(entry.dstBinding()).dstArrayElement(entry.dstArrayElement()).descriptorCount(1);
				if (entry.texture() != null) {
					long view = VulkanPackResources.resolveImageView(entry.texture(), entry.comparison());
					long sampler = VulkanPackResources.resolveSampler(this.heap, entry.texture(), entry.comparison());
					imageInfos.get(imageInfoIndex).imageView(view).sampler(sampler).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
					imageInfos.position(imageInfoIndex).limit(imageInfoIndex + 1);
					write.descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(imageInfos);
					imageInfos.position(0).limit(this.totalDrawImageInfos);
					imageInfoIndex++;
				} else {
					texelViews.put(texelIndex, entry.texelBuffer().getAsLong());
					texelViews.position(texelIndex).limit(texelIndex + 1);
					write.descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER)
						.pTexelBufferView(texelViews);
					texelViews.position(0).limit(this.drawTexelCount);
					texelIndex++;
				}
			}
			var uniformBuffers = this.hasDrawBuffers ? uniforms.uniformBuffers() : null;
			int totalBufferSlices = 0;
			if (this.hasDrawBuffers) {
				for (int i = 0; i < this.drawResources.length; i++) {
					var res = this.drawResources[i];
					if (!res.isImage()) {
						totalBufferSlices += uniformBuffers.get(res.name()).size();
					}
				}
			}
			var bufferInfos = totalBufferSlices > 0 ? VkDescriptorBufferInfo.calloc(totalBufferSlices, stack) : null;
			int bufferInfoIndex = 0;
			int base = this.drawSamplers.length;
			for (int i = 0; i < this.drawResources.length; i++) {
				var res = this.drawResources[i];
				var write = writes.get(base + i).sType$Default().dstBinding(res.dstBinding()).descriptorType(res.descriptorType());
				if (res.isImage()) {
					var image = res.imageBinding();
					long view = image.image() == null ? ((VulkanGpuTextureView) image.texture().get()).vkImageView() : image.image().get().getView();
					imageInfos.get(imageInfoIndex).imageView(view).sampler(0L).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
					imageInfos.position(imageInfoIndex).limit(imageInfoIndex + 1);
					write.descriptorCount(1).pImageInfo(imageInfos);
					imageInfos.position(0).limit(this.totalDrawImageInfos);
					imageInfoIndex++;
					continue;
				}
				var slices = uniformBuffers.get(res.name());
				int sliceCount = slices.size();
				for (int j = 0; j < sliceCount; j++) {
					var slice = slices.get(j);
					bufferInfos.get(bufferInfoIndex + j)
						.buffer(((VulkanGpuBuffer) slice.buffer()).vkBuffer())
						.offset(slice.offset())
						.range(slice.length());
				}
				bufferInfos.position(bufferInfoIndex).limit(bufferInfoIndex + sliceCount);
				write.descriptorCount(sliceCount).pBufferInfo(bufferInfos);
				bufferInfos.position(0).limit(totalBufferSlices);
				bufferInfoIndex += sliceCount;
			}
			VulkanCommandBridge.bindDrawDescriptors(command, bindPoint, layout, this.drawLayout, writes, stack);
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

	private record DrawResourceEntry(int dstBinding, int descriptorType, boolean isImage, ProgramSamplers.ImageBinding imageBinding, String name) {
	}

}
