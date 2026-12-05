package net.irisshaders.iris.vulkan;

import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import org.joml.Vector4fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkAttachmentDescription;
import org.lwjgl.vulkan.VkAttachmentReference;
import org.lwjgl.vulkan.VkClearValue;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFramebufferCreateInfo;
import org.lwjgl.vulkan.VkRenderPassBeginInfo;
import org.lwjgl.vulkan.VkRenderPassCreateInfo;
import org.lwjgl.vulkan.VkSubpassDescription;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import static net.irisshaders.iris.vulkan.VulkanChecks.check;

public class VulkanRenderPassCache {
	private static final int[] ZERO_LOADS = new int[16];
	private final VkDevice device;
	private final ConcurrentHashMap<RenderPassKey, Long> renderPasses = new ConcurrentHashMap<>();
	private final Object2LongMap<FramebufferKey> framebuffers = new Object2LongOpenHashMap<>();
	private final RenderPassKey renderPassProbe = new RenderPassKey();
	private final FramebufferKey framebufferProbe = new FramebufferKey();
	private int[] scratchFormats = new int[16];
	private int[] scratchLoads = new int[16];
	private long[] scratchViews = new long[17];
	private volatile boolean closed;

	public VulkanRenderPassCache(VkDevice device) {
		this.device = device;
		this.framebuffers.defaultReturnValue(0L);
	}

	private static void describe(VkAttachmentDescription target, int format, int load, int layout) {
		target.format(format).samples(VK10.VK_SAMPLE_COUNT_1_BIT).loadOp(load)
			.storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE).stencilLoadOp(VK10.VK_ATTACHMENT_LOAD_OP_DONT_CARE)
			.stencilStoreOp(VK10.VK_ATTACHMENT_STORE_OP_DONT_CARE).initialLayout(layout).finalLayout(layout);
	}

	private static int[] zeroLoads(int count) {
		return count <= ZERO_LOADS.length ? ZERO_LOADS : new int[count];
	}

	public long get(int[] colors, int depth) {
		// May be invoked from background shader compilation threads, so avoid render-thread scratch state.
		var probe = new RenderPassKey();
		probe.set(colors, zeroLoads(colors.length), colors.length, depth, VK10.VK_ATTACHMENT_LOAD_OP_LOAD, VK10.VK_IMAGE_LAYOUT_GENERAL);
		Long existing = this.renderPasses.get(probe);
		if (existing != null) {
			return existing;
		}
		return this.renderPasses.computeIfAbsent(probe.copy(), this::create);
	}

	private long getRenderThread(int[] colors, int colorCount, int depth, int[] loads, int depthLoad, int colorLayout) {
		this.renderPassProbe.set(colors, loads, colorCount, depth, depthLoad, colorLayout);
		Long existing = this.renderPasses.get(this.renderPassProbe);
		if (existing != null) {
			return existing;
		}
		return this.renderPasses.computeIfAbsent(this.renderPassProbe.copy(), this::create);
	}

	private long create(RenderPassKey key) {
		try (var stack = MemoryStack.stackPush()) {
			int colorCount = key.colorCount;
			int count = key.depthFormat == VK10.VK_FORMAT_UNDEFINED ? 0 : 1;
			for (int i = 0; i < colorCount; i++) {
				if (key.formats[i] != VK10.VK_FORMAT_UNDEFINED) {
					count++;
				}
			}
			var attachments = VkAttachmentDescription.calloc(count, stack);
			var colors = VkAttachmentReference.calloc(colorCount, stack);
			int index = 0;

			for (int i = 0; i < colorCount; i++) {
				int format = key.formats[i];
				if (format == VK10.VK_FORMAT_UNDEFINED) {
					colors.get(i).attachment(VK10.VK_ATTACHMENT_UNUSED).layout(VK10.VK_IMAGE_LAYOUT_UNDEFINED);
				} else {
					describe(attachments.get(index), format, key.loads[i], key.colorLayout);
					colors.get(i).attachment(index++).layout(key.colorLayout);
				}
			}

			var subpass = VkSubpassDescription.calloc(1, stack).pipelineBindPoint(VK10.VK_PIPELINE_BIND_POINT_GRAPHICS)
				.colorAttachmentCount(colorCount).pColorAttachments(colors);
			if (key.depthFormat != VK10.VK_FORMAT_UNDEFINED) {
				describe(attachments.get(index), key.depthFormat, key.depthLoad, VK10.VK_IMAGE_LAYOUT_GENERAL);
				subpass.pDepthStencilAttachment(VkAttachmentReference.calloc(stack).attachment(index).layout(VK10.VK_IMAGE_LAYOUT_GENERAL));
			}

			var result = stack.mallocLong(1);
			check(VK10.vkCreateRenderPass(this.device,
				VkRenderPassCreateInfo.calloc(stack).sType$Default().pAttachments(attachments).pSubpasses(subpass), null, result),
				"create render pass");

			return result.get(0);
		}
	}

	public void begin(VkCommandBuffer command, MemoryStack stack, RenderPassDescriptor descriptor) {
		var subpass = descriptor.layout().subpass(0);
		var colorAttachments = subpass.colorAttachments();
		int colorCount = colorAttachments.size();
		int depthAttachment = subpass.depthStencilAttachment();
		if (this.scratchFormats.length < colorCount) {
			this.scratchFormats = new int[colorCount];
			this.scratchLoads = new int[colorCount];
		}
		int maxViews = colorCount + (depthAttachment >= 0 ? 1 : 0);
		if (this.scratchViews.length < maxViews) {
			this.scratchViews = new long[maxViews];
		}
		int[] formats = this.scratchFormats;
		int[] loads = this.scratchLoads;
		long[] views = this.scratchViews;
		int viewCount = 0;
		VkClearValue.Buffer clearValues = null;
		boolean anyNonDefaultLoad = false;
		int width = Integer.MAX_VALUE;
		int height = Integer.MAX_VALUE;

		for (int i = 0; i < colorCount; i++) {
			int attachmentIndex = colorAttachments.getByte(i);
			if (attachmentIndex < 0) {
				formats[i] = VK10.VK_FORMAT_UNDEFINED;
				loads[i] = VK10.VK_ATTACHMENT_LOAD_OP_LOAD;
				continue;
			}

			var attachment = descriptor.attachments().get(attachmentIndex);
			var view = (VulkanGpuTextureView) attachment.textureView();
			formats[i] = VulkanConst.toVk(view.texture().getFormat());
			loads[i] = loadOp(attachment);
			if (loads[i] != VK10.VK_ATTACHMENT_LOAD_OP_LOAD) {
				anyNonDefaultLoad = true;
			}
			if (attachment.clearValue() != null) {
				if (clearValues == null) {
					clearValues = VkClearValue.calloc(maxViews, stack);
				}
				VulkanTextureOps.clearValue(clearValues.get(viewCount).color(), view.texture().getFormat(), attachment.clearValue().color());
			}
			views[viewCount++] = view.vkImageView();
			width = Math.clamp(view.getWidth(0), 1, width);
			height = Math.clamp(view.getHeight(0), 1, height);
		}

		int depthFormat = VK10.VK_FORMAT_UNDEFINED;
		int depthLoad = VK10.VK_ATTACHMENT_LOAD_OP_LOAD;
		if (depthAttachment >= 0) {
			var attachment = descriptor.attachments().get(depthAttachment);
			var depth = (VulkanGpuTextureView) attachment.textureView();
			depthFormat = VulkanConst.toVk(depth.texture().getFormat());
			depthLoad = loadOp(attachment);
			if (depthLoad != VK10.VK_ATTACHMENT_LOAD_OP_LOAD) {
				anyNonDefaultLoad = true;
			}
			if (attachment.clearValue() != null) {
				if (clearValues == null) {
					clearValues = VkClearValue.calloc(maxViews, stack);
				}
				clearValues.get(viewCount).depthStencil().depth(attachment.clearValue().depth());
			}
			views[viewCount++] = depth.vkImageView();
			width = Math.clamp(depth.getWidth(0), 1, width);
			height = Math.clamp(depth.getHeight(0), 1, height);
		}

		if (clearValues != null) {
			clearValues.limit(viewCount);
		}
		long renderPass = this.getRenderThread(formats, colorCount, depthFormat, loads, depthLoad, VK10.VK_IMAGE_LAYOUT_GENERAL);
		long compatiblePass = anyNonDefaultLoad
			? this.getRenderThread(formats, colorCount, depthFormat, zeroLoads(colorCount), VK10.VK_ATTACHMENT_LOAD_OP_LOAD, VK10.VK_IMAGE_LAYOUT_GENERAL)
			: renderPass;
		var area = descriptor.renderArea();
		this.begin(command, stack, renderPass, compatiblePass, views, viewCount, width, height,
			area.x(), area.y(), area.width(), area.height(), clearValues);
	}

	private static int loadOp(RenderPassDescriptor.Attachment attachment) {
		if (attachment.clearValue() != null) {
			return VK10.VK_ATTACHMENT_LOAD_OP_CLEAR;
		}
		return attachment.load() ? VK10.VK_ATTACHMENT_LOAD_OP_LOAD : VK10.VK_ATTACHMENT_LOAD_OP_DONT_CARE;
	}

	public void beginComposite(VkCommandBuffer command, MemoryStack stack, List<GpuTextureView> colors,
		Vector4fc[] clearColors, int areaWidth, int areaHeight) {
		int colorCount = colors.size();
		if (this.scratchFormats.length < colorCount) {
			this.scratchFormats = new int[colorCount];
			this.scratchLoads = new int[colorCount];
		}
		if (this.scratchViews.length < colorCount) {
			this.scratchViews = new long[colorCount];
		}
		int[] formats = this.scratchFormats;
		int[] loads = this.scratchLoads;
		long[] views = this.scratchViews;
		int viewCount = 0;
		VkClearValue.Buffer clearValues = null;
		boolean anyNonDefaultLoad = false;
		int width = Integer.MAX_VALUE;
		int height = Integer.MAX_VALUE;

		for (int i = 0; i < colorCount; i++) {
			var rawView = colors.get(i);
			if (rawView == null) {
				formats[i] = VK10.VK_FORMAT_UNDEFINED;
				loads[i] = VK10.VK_ATTACHMENT_LOAD_OP_LOAD;
				continue;
			}
			var view = (VulkanGpuTextureView) rawView;
			formats[i] = VulkanConst.toVk(view.texture().getFormat());
			var clear = clearColors != null ? clearColors[i] : null;
			if (clear != null) {
				loads[i] = VK10.VK_ATTACHMENT_LOAD_OP_CLEAR;
				anyNonDefaultLoad = true;
				if (clearValues == null) {
					clearValues = VkClearValue.calloc(colorCount, stack);
				}
				VulkanTextureOps.clearValue(clearValues.get(viewCount).color(), view.texture().getFormat(), clear);
			} else {
				loads[i] = VK10.VK_ATTACHMENT_LOAD_OP_LOAD;
			}
			views[viewCount++] = view.vkImageView();
			width = Math.clamp(view.getWidth(0), 1, width);
			height = Math.clamp(view.getHeight(0), 1, height);
		}

		if (clearValues != null) {
			clearValues.limit(viewCount);
		}
		long renderPass = this.getRenderThread(formats, colorCount, VK10.VK_FORMAT_UNDEFINED, loads,
			VK10.VK_ATTACHMENT_LOAD_OP_LOAD, VK10.VK_IMAGE_LAYOUT_GENERAL);
		long compatiblePass = anyNonDefaultLoad
			? this.getRenderThread(formats, colorCount, VK10.VK_FORMAT_UNDEFINED, zeroLoads(colorCount),
				VK10.VK_ATTACHMENT_LOAD_OP_LOAD, VK10.VK_IMAGE_LAYOUT_GENERAL)
			: renderPass;
		this.begin(command, stack, renderPass, compatiblePass, views, viewCount, width, height,
			0, 0, areaWidth, areaHeight, clearValues);
	}

	public void begin(VkCommandBuffer command, MemoryStack stack, int[] colors, int depth, long[] views, int width, int height,
		int colorLayout, int depthLoad) {
		int[] zero = zeroLoads(colors.length);
		long renderPass = this.getRenderThread(colors, colors.length, depth, zero, depthLoad, colorLayout);
		boolean sameAsCompatible = colorLayout == VK10.VK_IMAGE_LAYOUT_GENERAL
			&& (depth == VK10.VK_FORMAT_UNDEFINED || depthLoad == VK10.VK_ATTACHMENT_LOAD_OP_LOAD);
		long compatiblePass = sameAsCompatible ? renderPass
			: this.getRenderThread(colors, colors.length, depth, zero, VK10.VK_ATTACHMENT_LOAD_OP_LOAD, VK10.VK_IMAGE_LAYOUT_GENERAL);
		this.begin(command, stack, renderPass, compatiblePass, views, views.length, width, height, 0, 0, width, height, null);
	}

	private void begin(VkCommandBuffer command, MemoryStack stack, long renderPass, long compatiblePass, long[] views, int viewCount,
		int width, int height, int areaX, int areaY, int areaWidth, int areaHeight, VkClearValue.Buffer clearValues) {
		var info = VkRenderPassBeginInfo.calloc(stack).sType$Default().renderPass(renderPass)
			.framebuffer(this.framebuffer(compatiblePass, views, viewCount, width, height)).pClearValues(clearValues);
		info.renderArea().offset().set(areaX, areaY);
		info.renderArea().extent().set(areaWidth, areaHeight);
		VK10.vkCmdBeginRenderPass(command, info, VK10.VK_SUBPASS_CONTENTS_INLINE);
	}

	private long framebuffer(long renderPass, long[] views, int viewCount, int width, int height) {
		this.framebufferProbe.set(renderPass, views, viewCount, width, height);
		long existing = this.framebuffers.getLong(this.framebufferProbe);
		if (existing != 0L) {
			this.framebufferProbe.views = null;
			return existing;
		}
		try (var stack = MemoryStack.stackPush()) {
			var attachments = stack.mallocLong(viewCount);
			for (int i = 0; i < viewCount; i++) {
				attachments.put(i, views[i]);
			}
			var result = stack.mallocLong(1);
			check(VK10.vkCreateFramebuffer(this.device,
				VkFramebufferCreateInfo.calloc(stack).sType$Default().renderPass(renderPass).pAttachments(attachments)
					.width(width).height(height).layers(1), null, result), "create framebuffer");
			long created = result.get(0);
			this.framebuffers.put(this.framebufferProbe.copy(), created);
			this.framebufferProbe.views = null;
			return created;
		}
	}

	public void destroyFramebuffers(long view) {
		var iterator = this.framebuffers.object2LongEntrySet().iterator();
		while (iterator.hasNext()) {
			var entry = iterator.next();
			if (entry.getKey().containsView(view)) {
				long framebuffer = entry.getLongValue();
				iterator.remove();
				VK10.vkDestroyFramebuffer(this.device, framebuffer, null);
			}
		}
	}

	public void close() {
		if (this.closed) {
			return;
		}

		this.closed = true;
		for (long framebuffer : this.framebuffers.values()) {
			VulkanCommandBridge.deleteWhenDone(() -> VK10.vkDestroyFramebuffer(this.device, framebuffer, null));
		}
		this.framebuffers.clear();
		for (long renderPass : this.renderPasses.values()) {
			VulkanCommandBridge.deleteWhenDone(() -> VK10.vkDestroyRenderPass(this.device, renderPass, null));
		}
		this.renderPasses.clear();
	}

	private static final class FramebufferKey {
		private long renderPass;
		private long[] views;
		private int viewCount;
		private int width;
		private int height;
		private int hash;

		void set(long renderPass, long[] views, int viewCount, int width, int height) {
			this.renderPass = renderPass;
			this.views = views;
			this.viewCount = viewCount;
			this.width = width;
			this.height = height;
			int h = Long.hashCode(renderPass);
			h = 31 * h + viewCount;
			h = 31 * h + width;
			h = 31 * h + height;
			for (int i = 0; i < viewCount; i++) {
				h = 31 * h + Long.hashCode(views[i]);
			}
			this.hash = h;
		}

		FramebufferKey copy() {
			var copy = new FramebufferKey();
			copy.set(this.renderPass, Arrays.copyOf(this.views, this.viewCount), this.viewCount, this.width, this.height);
			return copy;
		}

		boolean containsView(long view) {
			for (int i = 0; i < this.viewCount; i++) {
				if (this.views[i] == view) {
					return true;
				}
			}
			return false;
		}

		@Override
		public int hashCode() {
			return this.hash;
		}

		@Override
		public boolean equals(Object obj) {
			if (this == obj) return true;
			if (!(obj instanceof FramebufferKey other)) return false;
			if (this.hash != other.hash || this.renderPass != other.renderPass
				|| this.viewCount != other.viewCount || this.width != other.width || this.height != other.height) {
				return false;
			}
			for (int i = 0; i < this.viewCount; i++) {
				if (this.views[i] != other.views[i]) {
					return false;
				}
			}
			return true;
		}
	}

	private static final class RenderPassKey {
		private int[] formats;
		private int[] loads;
		private int colorCount;
		private int depthFormat;
		private int depthLoad;
		private int colorLayout;
		private int hash;

		void set(int[] formats, int[] loads, int colorCount, int depthFormat, int depthLoad, int colorLayout) {
			this.formats = formats;
			this.loads = loads;
			this.colorCount = colorCount;
			this.depthFormat = depthFormat;
			this.depthLoad = depthLoad;
			this.colorLayout = colorLayout;
			int h = 1;
			h = 31 * h + colorCount;
			h = 31 * h + depthFormat;
			h = 31 * h + (depthFormat == VK10.VK_FORMAT_UNDEFINED ? 0 : depthLoad);
			h = 31 * h + colorLayout;
			for (int i = 0; i < colorCount; i++) {
				h = 31 * h + formats[i];
				h = 31 * h + loads[i];
			}
			this.hash = h;
		}

		RenderPassKey copy() {
			var copy = new RenderPassKey();
			copy.set(Arrays.copyOf(this.formats, this.colorCount), Arrays.copyOf(this.loads, this.colorCount),
				this.colorCount, this.depthFormat, this.depthLoad, this.colorLayout);
			return copy;
		}

		@Override
		public int hashCode() {
			return this.hash;
		}

		@Override
		public boolean equals(Object obj) {
			if (this == obj) return true;
			if (!(obj instanceof RenderPassKey other)) return false;
			if (this.hash != other.hash || this.colorCount != other.colorCount
				|| this.depthFormat != other.depthFormat || this.colorLayout != other.colorLayout) {
				return false;
			}
			if (this.depthFormat != VK10.VK_FORMAT_UNDEFINED && this.depthLoad != other.depthLoad) {
				return false;
			}
			for (int i = 0; i < this.colorCount; i++) {
				if (this.formats[i] != other.formats[i] || this.loads[i] != other.loads[i]) {
					return false;
				}
			}
			return true;
		}
	}
}
