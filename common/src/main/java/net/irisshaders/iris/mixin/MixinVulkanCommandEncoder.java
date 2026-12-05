package net.irisshaders.iris.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import com.mojang.renderpearl.backend.vulkan.checkpoints.CheckpointExtension.CheckpointStorage;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.bench.IrisBench;
import net.irisshaders.iris.mixinterface.VulkanQueryPoolAccess;
import net.irisshaders.iris.mixinterface.VulkanWorldPassAccess;
import net.irisshaders.iris.vulkan.VulkanRenderBackend;
import net.irisshaders.iris.vulkan.VulkanSamplerHeap;
import net.irisshaders.iris.vulkan.VulkanSynchronization;
import net.irisshaders.iris.vulkan.VulkanTextureState;
import net.irisshaders.iris.vulkan.VulkanWorldCommands;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkSubpassEndInfo;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;


import static org.lwjgl.vulkan.KHRSynchronization2.*;

// Minecraft owns command and pass lifetime; Iris only substitutes native begin/end for its own passes.
@Mixin(VulkanCommandEncoder.class)
public abstract class MixinVulkanCommandEncoder implements VulkanWorldPassAccess {
	@Shadow
	@Final
	private VulkanDevice device;
	@Shadow
	@Final
	private CheckpointStorage checkpointStorage;

	@Unique
	private VulkanWorldCommands iris$worldPass;

	@Unique
	private RenderPassDescriptor iris$creatingPass;
	@Unique
	private boolean iris$preSyncedPass;
	@Unique
	private VulkanTextureState iris$textures;
	@Unique
	private long iris$submitStartNs;
	@Unique
	private long iris$awaitStartNs;

	@Override
	public void iris$setTextureState(VulkanTextureState textures) {
		this.iris$textures = textures;
	}

	@Override
	public RenderPassBackend iris$createRenderPass(RenderPassDescriptor descriptor) {
		this.iris$creatingPass = descriptor;
		this.iris$preSyncedPass = false;
		try {
			return ((VulkanCommandEncoder) (Object) this).createRenderPass(descriptor);
		} finally {
			this.iris$creatingPass = null;
		}
	}

	@Override
	public RenderPassBackend iris$createPreSyncedRenderPass(RenderPassDescriptor descriptor) {
		this.iris$creatingPass = descriptor;
		this.iris$preSyncedPass = true;
		try {
			return ((VulkanCommandEncoder) (Object) this).createRenderPass(descriptor);
		} finally {
			this.iris$creatingPass = null;
			this.iris$preSyncedPass = false;
		}
	}

	@Inject(method = "createRenderPass", at = @At(value = "INVOKE",
		target = "Lorg/lwjgl/system/MemoryStack;stackPush()Lorg/lwjgl/system/MemoryStack;"), cancellable = true)
	private void iris$beginRenderPass(RenderPassDescriptor descriptor, CallbackInfoReturnable<RenderPassBackend> cir) {
		if (this.iris$creatingPass != descriptor) {
			return;
		}

		var encoder = (VulkanCommandEncoder) (Object) this;
		var command = encoder.commandBuffer();
		var view = descriptor.attachments().getFirst().textureView();
		try (var stack = MemoryStack.stackPush()) {
			((VulkanRenderBackend) Iris.getRenderBackend()).getRenderPassCache().begin(command, stack, descriptor);
		}

		var pass = new VulkanRenderPass(this.device, encoder, command, this.checkpointStorage, descriptor.renderArea(),
			view.getWidth(0), view.getHeight(0), descriptor.label());
		encoder.currentRenderPass = pass;
		cir.setReturnValue(pass);
	}

	@Inject(method = "createRenderPass", at = @At("HEAD"))
	private void iris$prepareRenderPass(RenderPassDescriptor descriptor, CallbackInfoReturnable<RenderPassBackend> cir) {
		if (IrisBench.ENABLED) {
			IrisBench.inc(IrisBench.C_RP_CREATE_RENDER_PASS);
		}
		if (this.iris$textures == null || this.iris$preSyncedPass) {
			return;
		}
		this.iris$textures.flush();
		Iris.getRenderBackend().sync(VulkanSynchronization.GRAPHICS, VulkanSynchronization.GRAPHICS_READS,
			VulkanSynchronization.GRAPHICS_WRITES);
	}

	@Inject(method = "memoryBarrier(Lorg/lwjgl/system/MemoryStack;)V", at = @At("HEAD"), cancellable = true)
	private void iris$countMemoryBarrier(MemoryStack stack, CallbackInfo ci) {
		if (this.iris$textures != null) {
			// All VulkanCommandEncoder operations are synchronized by Iris's VulkanSynchronization tracker.
			ci.cancel();
			return;
		}
		if (IrisBench.ENABLED) {
			IrisBench.inc(IrisBench.C_RP_MEMORY_BARRIERS);
		}
	}

	@Inject(method = "submit", at = @At("HEAD"))
	private void iris$benchSubmitStart(CallbackInfo ci) {
		if (IrisBench.ENABLED) {
			IrisBench.inc(IrisBench.C_RP_SUBMIT);
			this.iris$submitStartNs = IrisBench.isRecording() ? System.nanoTime() : 0L;
		}
	}

	@Inject(method = "submit", at = @At("RETURN"))
	private void iris$benchSubmitEnd(CallbackInfo ci) {
		if (IrisBench.ENABLED && this.iris$submitStartNs != 0L) {
			IrisBench.addTime(IrisBench.T_SUBMIT, System.nanoTime() - this.iris$submitStartNs);
			this.iris$submitStartNs = 0L;
		}
	}

	@Inject(method = "awaitSubmitCompletion", at = @At("HEAD"))
	private void iris$benchAwaitStart(long index, long timeout, CallbackInfoReturnable<Boolean> cir) {
		if (IrisBench.ENABLED) {
			this.iris$awaitStartNs = IrisBench.isRecording() ? System.nanoTime() : 0L;
		}
	}

	@Inject(method = "awaitSubmitCompletion", at = @At("RETURN"))
	private void iris$benchAwaitEnd(long index, long timeout, CallbackInfoReturnable<Boolean> cir) {
		if (IrisBench.ENABLED && this.iris$awaitStartNs != 0L) {
			IrisBench.addTime(IrisBench.T_AWAIT_SUBMIT, System.nanoTime() - this.iris$awaitStartNs);
			this.iris$awaitStartNs = 0L;
		}
	}

	@Inject(method = {"submit", "destroy", "waitSemaphore", "signalSemaphore"}, at = @At("HEAD"))
	private void iris$flushCommands(CallbackInfo ci) {
		VulkanSamplerHeap.invalidateAllBoundSets();
		if (this.iris$textures != null) {
			this.iris$textures.flush();
		}
	}

	@Inject(method = "endCommandBuffer", at = @At("HEAD"))
	private void iris$invalidateSetsOnEndCb(CallbackInfo ci) {
		VulkanSamplerHeap.invalidateAllBoundSets();
	}

	@WrapOperation(method = "writeTimestamp", at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VK12;vkResetQueryPool(Lorg/lwjgl/vulkan/VkDevice;JII)V"))
	private void iris$resetTimestampOnQueue(VkDevice device, long pool, int first, int count, Operation<Void> original,
		@Local(argsOnly = true) GpuQueryPool queries) {
		var encoder = (VulkanCommandEncoder) (Object) this;
		// not allowed in render pass?
		VK10.vkCmdResetQueryPool(((VulkanCommandEncoderAccessor) encoder).iris$objectInitCommandBuffer(), pool, first, count);
		((VulkanQueryPoolAccess) queries).iris$markWrite(first, ((VulkanCommandEncoderAccessor) encoder).iris$getCurrentSubmitIndex());
	}

	@Inject(method = {"clearColorTextureUnsynced", "clearDepthTextureUnsynced"}, at = @At("HEAD"))
	private void iris$syncClear(CallbackInfo ci, @Local(argsOnly = true) GpuTexture texture) {
		if (IrisBench.ENABLED) {
			IrisBench.inc(IrisBench.C_RP_CLEARS);
		}
		if (this.iris$textures != null) {
			this.iris$textures.beforeAccess(texture);
			((VulkanRenderBackend) Iris.getRenderBackend()).synchronization()
				.syncImageClear(((VulkanGpuTexture) texture).vkImage());
		}
	}

	@Inject(method = "writeToBuffer", at = @At("HEAD"))
	private void iris$syncWriteToBuffer(GpuBufferSlice target, java.nio.ByteBuffer data, CallbackInfo ci) {
		if (IrisBench.ENABLED) {
			IrisBench.inc(IrisBench.C_RP_WRITE_TO_BUFFER);
		}
		if (this.iris$textures != null) {
			((VulkanRenderBackend) Iris.getRenderBackend()).synchronization()
				.syncBufferTransfer(0L, ((VulkanGpuBuffer) target.buffer()).vkBuffer());
		}
	}

	@Inject(method = "copyToBuffer", at = @At("HEAD"))
	private void iris$syncCopyToBuffer(GpuBufferSlice source, GpuBufferSlice destination, CallbackInfo ci) {
		if (IrisBench.ENABLED) {
			IrisBench.inc(IrisBench.C_RP_COPY_TO_BUFFER);
		}
		if (this.iris$textures != null) {
			((VulkanRenderBackend) Iris.getRenderBackend()).synchronization()
				.syncBufferTransfer(((VulkanGpuBuffer) source.buffer()).vkBuffer(),
					((VulkanGpuBuffer) destination.buffer()).vkBuffer());
		}
	}

	@Inject(method = "writeToTexture", at = @At("HEAD"))
	private void iris$syncWriteToTexture(CallbackInfo ci, @Local(argsOnly = true) GpuTexture texture) {
		if (IrisBench.ENABLED) {
			IrisBench.inc(IrisBench.C_RP_WRITE_TO_TEXTURE);
		}
		if (this.iris$textures != null) {
			this.iris$textures.beforeAccess(texture);
			((VulkanRenderBackend) Iris.getRenderBackend()).synchronization()
				.syncBufferToImage(0L, ((VulkanGpuTexture) texture).vkImage());
		}
	}

	@Inject(method = "copyBufferToTexture", at = @At("HEAD"))
	private void iris$syncCopyBufferToTexture(CallbackInfo ci, @Local(argsOnly = true) GpuBufferSlice source,
		@Local(argsOnly = true) GpuTexture texture) {
		if (IrisBench.ENABLED) {
			IrisBench.inc(IrisBench.C_RP_WRITE_TO_TEXTURE);
		}
		if (this.iris$textures != null) {
			this.iris$textures.beforeAccess(texture);
			((VulkanRenderBackend) Iris.getRenderBackend()).synchronization()
				.syncBufferToImage(((VulkanGpuBuffer) source.buffer()).vkBuffer(), ((VulkanGpuTexture) texture).vkImage());
		}
	}

	@Inject(method = "copyTextureToBuffer(Lcom/mojang/renderpearl/api/textures/GpuTexture;Lcom/mojang/renderpearl/api/buffers/GpuBuffer;JIIIII)V",
		at = @At("HEAD"))
	private void iris$syncCopyTextureToBuffer(CallbackInfo ci, @Local(argsOnly = true) GpuTexture texture,
		@Local(argsOnly = true) GpuBuffer destination) {
		if (IrisBench.ENABLED) {
			IrisBench.inc(IrisBench.C_RP_WRITE_TO_TEXTURE);
		}
		if (this.iris$textures != null) {
			this.iris$textures.beforeAccess(texture);
			((VulkanRenderBackend) Iris.getRenderBackend()).synchronization()
				.syncImageToBuffer(((VulkanGpuTexture) texture).vkImage(), ((VulkanGpuBuffer) destination).vkBuffer());
		}
	}

	@Inject(method = "copyTextureToTexture", at = @At("HEAD"))
	private void iris$syncImageCopy(CallbackInfo ci, @Local(argsOnly = true, ordinal = 0) GpuTexture source,
		@Local(argsOnly = true, ordinal = 1) GpuTexture destination) {
		if (IrisBench.ENABLED) {
			IrisBench.inc(IrisBench.C_RP_COPY_TEX_TO_TEX);
		}
		if (this.iris$textures != null) {
			this.iris$textures.beforeAccess(source);
			this.iris$textures.beforeAccess(destination);
			((VulkanRenderBackend) Iris.getRenderBackend()).synchronization()
				.syncImageCopy(((VulkanGpuTexture) source).vkImage(), ((VulkanGpuTexture) destination).vkImage());
		}
	}

	@Inject(method = "execute", at = @At("HEAD"))
	private void iris$syncExternalCommands(CallbackInfo ci) {
		if (this.iris$textures != null) {
			this.iris$textures.flush();
			Iris.getRenderBackend().sync(VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR, VK_ACCESS_2_MEMORY_READ_BIT_KHR,
				VK_ACCESS_2_MEMORY_WRITE_BIT_KHR);
		}
	}

	@Override
	public void iris$setWorldPass(VulkanWorldCommands pass) {
		this.iris$worldPass = pass;
	}

	@WrapOperation(method = "submitRenderPass", at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VK12;vkCmdEndRenderPass2(Lorg/lwjgl/vulkan/VkCommandBuffer;Lorg/lwjgl/vulkan/VkSubpassEndInfo;)V"))
	private void iris$endRenderPass(VkCommandBuffer command, VkSubpassEndInfo endInfo, Operation<Void> original) {
		if (this.iris$worldPass != null && this.iris$worldPass.isOwned()) {
			VK10.vkCmdEndRenderPass(command);
		} else {
			original.call(command, endInfo);
		}
	}

	@WrapOperation(method = "submitRenderPass", at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;memoryBarrier(Lorg/lwjgl/system/MemoryStack;)V"))
	private void iris$finishWorldPass(VulkanCommandEncoder encoder, MemoryStack stack, Operation<Void> original) {
		var pass = this.iris$worldPass;
		this.iris$worldPass = null;

		if (pass == null) {
			original.call(encoder, stack);
		}
	}
}
