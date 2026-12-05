package net.irisshaders.iris.vulkan;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;

import static org.lwjgl.vulkan.KHRSynchronization2.*;

// This should be replaced with a render graph: I want to implement https://ipotrick.github.io/site/blogs/practical-efficient-rendergraphs/
public class VulkanSynchronization {
	public static final long GRAPHICS = VK_PIPELINE_STAGE_2_ALL_GRAPHICS_BIT_KHR | VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT_KHR;
	public static final long GRAPHICS_READS = VK_ACCESS_2_SHADER_READ_BIT_KHR | VK_ACCESS_2_UNIFORM_READ_BIT_KHR
		| VK_ACCESS_2_VERTEX_ATTRIBUTE_READ_BIT_KHR | VK_ACCESS_2_INDEX_READ_BIT_KHR | VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT_KHR
		| VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT_KHR | VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT_KHR;
	public static final long GRAPHICS_WRITES = VK_ACCESS_2_SHADER_WRITE_BIT_KHR | VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT_KHR
		| VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT_KHR;

	private long writeStages;
	private long writeAccess;
	private long availableStages;
	private long visibleStage;
	private long visibleAccess;
	private long readerStages;

	public void sync(long stage, long reads, long writes) {
		if ((reads | writes) == 0) return;
		if (stage == 0) throw new IllegalArgumentException("memory accesses require a pipeline stage");

		if (writes != 0) {
			long source = this.writeStages | this.readerStages | (reads != 0 ? this.availableStages : 0L);
			if (source != 0) {
				emitBarrier(source, this.writeAccess, stage, reads | writes);
			}
			this.writeStages = stage;
			this.writeAccess = writes;
			this.availableStages = 0L;
			this.visibleStage = 0L;
			this.visibleAccess = 0L;
			this.readerStages = reads != 0 ? stage : 0L;
			return;
		}

		if (this.writeStages != 0) {
			emitBarrier(this.writeStages | this.availableStages, this.writeAccess, stage, reads);
			this.writeStages = 0L;
			this.writeAccess = 0L;
			this.availableStages = stage;
			this.visibleStage = stage;
			this.visibleAccess = reads;
			this.readerStages |= stage;
			return;
		}

		if (this.availableStages != 0 && (stage != this.visibleStage || (reads & this.visibleAccess) != reads)) {
			emitBarrier(this.availableStages, 0L, stage, reads);
			if (stage == this.visibleStage) {
				this.visibleAccess |= reads;
			} else {
				this.visibleStage = stage;
				this.visibleAccess = reads;
			}
		}
		this.readerStages |= stage;
	}

	private static void emitBarrier(long srcStage, long srcAccess, long dstStage, long dstAccess) {
		try (var stack = MemoryStack.stackPush()) {
			var memory = VkMemoryBarrier2.calloc(1, stack).sType$Default().srcStageMask(srcStage).srcAccessMask(srcAccess)
				.dstStageMask(dstStage).dstAccessMask(dstAccess);
			vkCmdPipelineBarrier2KHR(VulkanCommandBridge.commandBuffer(), VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(memory));
		}
	}
}
