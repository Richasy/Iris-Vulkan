package net.irisshaders.iris.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import net.irisshaders.iris.mixinterface.VulkanPipelineCacheAccess;
import net.irisshaders.iris.vulkan.VulkanDiskCache;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VulkanDevice.class)
public abstract class MixinVulkanDevice implements VulkanPipelineCacheAccess {
	@Unique
	private long iris$pipelineCache;

	@Shadow
	public abstract VkDevice vkDevice();

	@Inject(method = "<init>", at = @At("TAIL"))
	private void iris$createPipelineCache(CallbackInfo ci) {
		this.iris$pipelineCache = VulkanDiskCache.createPipelineCache(this.vkDevice());
	}

	@Override
	public long iris$getPipelineCache() {
		return this.iris$pipelineCache;
	}

	@Override
	public void iris$savePipelineCache(boolean async) {
		if (this.iris$pipelineCache != 0L) {
			VulkanDiskCache.savePipelineCache(this.vkDevice(), this.iris$pipelineCache, async);
		}
	}

	@Inject(method = "close", at = @At(value = "INVOKE",
		target = "Lorg/lwjgl/vulkan/VK12;vkDestroyDevice(Lorg/lwjgl/vulkan/VkDevice;Lorg/lwjgl/vulkan/VkAllocationCallbacks;)V"))
	private void iris$destroyPipelineCache(CallbackInfo ci) {
		if (this.iris$pipelineCache != 0L) {
			VulkanDiskCache.savePipelineCache(this.vkDevice(), this.iris$pipelineCache, false);
			VK10.vkDestroyPipelineCache(this.vkDevice(), this.iris$pipelineCache, null);
			this.iris$pipelineCache = 0L;
		}
	}
}
