package net.irisshaders.iris.vulkan;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.RenderBackend;
import org.joml.Vector4fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkClearColorValue;
import org.lwjgl.vulkan.VkFormatProperties;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageSubresourceRange;

import java.util.List;

import static org.lwjgl.vulkan.KHRSynchronization2.*;

public class VulkanTextureOps {
	public static void clearColors(List<GpuTextureView> views, Vector4fc color) {
		if (views.isEmpty()) {
			return;
		}

		var command = VulkanCommandBridge.commandBuffer();
		var sync = ((VulkanRenderBackend) Iris.getRenderBackend()).synchronization();
		sync.beginBatch();
		for (int i = 0; i < views.size(); i++) {
			sync.writeImage(((VulkanGpuTexture) views.get(i).texture()).vkImage(),
				VK_PIPELINE_STAGE_2_CLEAR_BIT_KHR, 0L, VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR);
		}
		sync.commitBatch();

		try (var stack = MemoryStack.stackPush()) {
			var value = VkClearColorValue.calloc(stack);
			var range = VkImageSubresourceRange.calloc(1, stack).aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT);

			for (int i = 0; i < views.size(); i++) {
				var view = views.get(i);
				var texture = (VulkanGpuTexture) view.texture();

				clearValue(value, texture.getFormat(), color);

				range.baseMipLevel(view.baseMipLevel()).levelCount(view.mipLevels()).baseArrayLayer(0)
					.layerCount(texture.getDepthOrLayers());
				VK10.vkCmdClearColorImage(command, texture.vkImage(), VK10.VK_IMAGE_LAYOUT_GENERAL, value, range);
			}

		}
	}

	public static void clearBatch(List<VulkanTextureState.Clear> clears) {
		if (clears.isEmpty()) {
			return;
		}

		var command = VulkanCommandBridge.commandBuffer();
		var sync = ((VulkanRenderBackend) Iris.getRenderBackend()).synchronization();
		sync.beginBatch();
		for (int i = 0; i < clears.size(); i++) {
			sync.writeImage(((VulkanGpuTexture) clears.get(i).view().texture()).vkImage(),
				VK_PIPELINE_STAGE_2_CLEAR_BIT_KHR, 0L, VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR);
		}
		sync.commitBatch();

		try (var stack = MemoryStack.stackPush()) {
			var value = VkClearColorValue.calloc(stack);
			var range = VkImageSubresourceRange.calloc(1, stack).aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT);

			for (int i = 0; i < clears.size(); i++) {
				var clear = clears.get(i);
				var view = clear.view();
				var texture = (VulkanGpuTexture) view.texture();

				clearValue(value, texture.getFormat(), clear.color());

				range.baseMipLevel(view.baseMipLevel()).levelCount(view.mipLevels()).baseArrayLayer(0)
					.layerCount(texture.getDepthOrLayers());
				VK10.vkCmdClearColorImage(command, texture.vkImage(), VK10.VK_IMAGE_LAYOUT_GENERAL, value, range);
			}
		}
	}

	public static void copyTextures(List<RenderBackend.TextureCopy> copies) {
		if (copies.isEmpty()) {
			return;
		}

		var backend = (VulkanRenderBackend) Iris.getRenderBackend();
		for (int i = 0; i < copies.size(); i++) {
			var copy = copies.get(i);
			backend.textures.beforeAccess(copy.source());
			backend.textures.beforeAccess(copy.destination());
		}

		var sync = backend.synchronization();
		sync.beginBatch();
		for (int i = 0; i < copies.size(); i++) {
			var copy = copies.get(i);
			sync.readImage(((VulkanGpuTexture) copy.source()).vkImage(),
				VK_PIPELINE_STAGE_2_COPY_BIT_KHR, VK_ACCESS_2_TRANSFER_READ_BIT_KHR);
			sync.writeImage(((VulkanGpuTexture) copy.destination()).vkImage(),
				VK_PIPELINE_STAGE_2_COPY_BIT_KHR, 0L, VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR);
		}
		sync.commitBatch();

		var command = VulkanCommandBridge.commandBuffer();
		try (var stack = MemoryStack.stackPush()) {
			var region = VkImageCopy.calloc(1, stack);
			region.srcOffset().set(0, 0, 0);
			region.dstOffset().set(0, 0, 0);

			for (int i = 0; i < copies.size(); i++) {
				var copy = copies.get(i);
				var src = (VulkanGpuTexture) copy.source();
				var dst = (VulkanGpuTexture) copy.destination();
				int aspect = VulkanConst.formatAspectMask(src.getFormat());
				region.srcSubresource().aspectMask(aspect).mipLevel(0).baseArrayLayer(0).layerCount(1);
				region.dstSubresource().aspectMask(aspect).mipLevel(0).baseArrayLayer(0).layerCount(1);
				region.extent().set(copy.width(), copy.height(), 1);
				VK10.vkCmdCopyImage(command, src.vkImage(), VK10.VK_IMAGE_LAYOUT_GENERAL,
					dst.vkImage(), VK10.VK_IMAGE_LAYOUT_GENERAL, region);
			}
		}
	}

	public static void clearValue(VkClearColorValue value, GpuFormat format, Vector4fc color) {
		for (int channel = 0; channel < 4; channel++) {
			float component = color.get(channel);

			switch (format.componentType()) {
				case SINT_8, SINT_16, SINT_32 -> value.int32(channel, (int) component);
				case UINT_8, UINT_16, UINT_32 -> value.uint32(channel, (int) (long) Math.clamp(component, 0, 4294967295.0));
				default -> {
					if (format == GpuFormat.RGB10A2_UINT) {
						value.uint32(channel, (int) (long) Math.clamp(component, 0, 4294967295.0));
					} else {
						value.float32(channel, component);
					}
				}
			}
		}
	}

	public static void generateMipmaps(GpuTexture texture, boolean linear) {
		var image = (VulkanGpuTexture) texture;
		if (texture.getMipLevels() == 1) {
			return;
		}


		var command = VulkanCommandBridge.commandBuffer();

		try (var stack = MemoryStack.stackPush()) {
			var properties = VkFormatProperties.calloc(stack);
			VK10.vkGetPhysicalDeviceFormatProperties(command.getDevice().getPhysicalDevice(), VulkanConst.toVk(texture.getFormat()),
				properties);

			int required = VK10.VK_FORMAT_FEATURE_BLIT_SRC_BIT | VK10.VK_FORMAT_FEATURE_BLIT_DST_BIT | (linear ? VK10.VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT : 0);

			if ((properties.optimalTilingFeatures() & required) != required) {
				throw new UnsupportedOperationException("cannot generate mipmaps for " + texture.getFormat());
			}

			var region = VkImageBlit.calloc(1, stack);
			var sync = ((VulkanRenderBackend) Iris.getRenderBackend()).synchronization();

			for (int level = 1; level < texture.getMipLevels(); level++) {
				sync.syncImageBlit(image.vkImage());
				region.srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(level - 1)
					.layerCount(texture.getDepthOrLayers());
				region.dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(level).layerCount(texture.getDepthOrLayers());
				region.srcOffsets(1).set(Math.max(1, texture.getWidth(level - 1)), Math.max(1, texture.getHeight(level - 1)), 1);
				region.dstOffsets(1).set(Math.max(1, texture.getWidth(level)), Math.max(1, texture.getHeight(level)), 1);
				VK10.vkCmdBlitImage(command, image.vkImage(), VK10.VK_IMAGE_LAYOUT_GENERAL, image.vkImage(), VK10.VK_IMAGE_LAYOUT_GENERAL,
					region, linear ? VK10.VK_FILTER_LINEAR : VK10.VK_FILTER_NEAREST);
			}

		}
	}
}
