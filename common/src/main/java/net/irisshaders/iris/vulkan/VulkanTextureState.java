package net.irisshaders.iris.vulkan;

import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import org.joml.Vector4f;
import org.joml.Vector4fc;

import java.util.ArrayList;
import java.util.List;

// this system batches clears into the first render pass. Somehow a performance win that is actually notable, even though I was sure it wasn't...
public class VulkanTextureState {
	private final Long2ObjectLinkedOpenHashMap<Clear> clears = new Long2ObjectLinkedOpenHashMap<>();

	public void clear(List<GpuTextureView> views, Vector4f color) {
		if (views.isEmpty()) {
			return;
		}

		var value = new Vector4f(color);

		for (var view : views) {
			if (view.baseMipLevel() == 0 && view.mipLevels() == 1 && view.texture().getDepthOrLayers() == 1 && (view.texture()
				.usage() & GpuTexture.USAGE_RENDER_ATTACHMENT) != 0) {
				this.clears.put(((VulkanGpuTexture) view.texture()).vkImage(), new Clear(view, value));
			} else {
				this.flush();
				VulkanTextureOps.clearColors(List.of(view), color);
			}
		}
	}

	public RenderPassDescriptor takeClears(RenderPassDescriptor descriptor) {
		if (this.clears.isEmpty()) {
			return descriptor;
		}
		var area = descriptor.renderArea();
		for (var attachment : descriptor.attachments()) {
			var view = attachment.textureView();
			if (!view.texture().getFormat().hasColorAspect()) {
				continue;
			}
			if (this.clears.containsKey(((VulkanGpuTexture) view.texture()).vkImage()) && (view.baseMipLevel() != 0 || view.mipLevels() != 1 || area.x() != 0 || area.y() != 0 || area.width() != view.getWidth(0) || area.height() != view.getHeight(0))) {
				this.flush();
				return descriptor;
			}
		}
		var attachments = new ArrayList<RenderPassDescriptor.Attachment>(descriptor.attachments().size());
		boolean changed = false;
		for (var attachment : descriptor.attachments()) {
			var view = attachment.textureView();
			if (!view.texture().getFormat().hasColorAspect()) {
				attachments.add(attachment);
				continue;
			}

			if (view.baseMipLevel() == 0 && view.mipLevels() == 1 && area.x() == 0 && area.y() == 0 && area.width() == view.getWidth(
				0) && area.height() == view.getHeight(0)) {
				var clear = this.clears.remove(((VulkanGpuTexture) view.texture()).vkImage());
				if (clear != null && attachment.clearValue() == null) {
					attachment = new RenderPassDescriptor.Attachment(view, attachment.load(), attachment.store(),
						new RenderPassDescriptor.Attachment.ClearValue(clear.color(), 0.0f, (byte) 0));
					changed = true;
				}
			}
			attachments.add(attachment);
		}

		return changed ? new RenderPassDescriptor(descriptor.label(), descriptor.layout(), attachments,
			descriptor.renderArea()) : descriptor;
	}

	/**
	 * Zero-allocation clear consumption for direct Vulkan composite passes.
	 * Populates outClears[i] with the pending clear color for colors.get(i), or null when LOAD_OP_LOAD should be used.
	 */
	public boolean takeClearsDirect(List<GpuTextureView> colors, int width, int height, Vector4fc[] outClears) {
		int count = colors.size();
		if (this.clears.isEmpty()) {
			for (int i = 0; i < count; i++) {
				outClears[i] = null;
			}
			return false;
		}
		for (int i = 0; i < count; i++) {
			var view = colors.get(i);
			if (view == null) continue;
			long img = ((VulkanGpuTexture) view.texture()).vkImage();
			if (this.clears.containsKey(img) && (view.baseMipLevel() != 0 || view.mipLevels() != 1
				|| width != view.getWidth(0) || height != view.getHeight(0))) {
				this.flush();
				for (int j = 0; j < count; j++) {
					outClears[j] = null;
				}
				return false;
			}
		}
		boolean any = false;
		for (int i = 0; i < count; i++) {
			var view = colors.get(i);
			if (view == null) {
				outClears[i] = null;
				continue;
			}
			if (view.baseMipLevel() == 0 && view.mipLevels() == 1
				&& width == view.getWidth(0) && height == view.getHeight(0)) {
				var clear = this.clears.remove(((VulkanGpuTexture) view.texture()).vkImage());
				if (clear != null) {
					outClears[i] = clear.color();
					any = true;
					continue;
				}
			}
			outClears[i] = null;
		}
		return any;
	}

	public void beforeAccess(GpuTexture texture) {
		if (!this.clears.isEmpty() && this.clears.containsKey(((VulkanGpuTexture) texture).vkImage())) {
			this.flush();
		}
	}

	public void beforeAccess(long vkImage) {
		if (!this.clears.isEmpty() && this.clears.containsKey(vkImage)) {
			this.flush();
		}
	}

	public void release(GpuTexture texture) {
		long image = ((VulkanGpuTexture) texture).vkImage();
		this.clears.remove(image);
	}

	public void flush() {
		if (this.clears.isEmpty()) {
			return;
		}

		var pending = new ArrayList<>(this.clears.values());
		this.clears.clear();

		VulkanTextureOps.clearBatch(pending);
	}

	public record Clear(GpuTextureView view, Vector4fc color) {
	}
}
