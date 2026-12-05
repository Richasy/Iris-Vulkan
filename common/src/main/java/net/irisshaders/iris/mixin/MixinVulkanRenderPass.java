package net.irisshaders.iris.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import net.irisshaders.iris.vulkan.VulkanSamplerHeap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VulkanRenderPass.class)
public abstract class MixinVulkanRenderPass {
	@Inject(method = "pushDescriptors", at = @At("HEAD"))
	private void iris$invalidateGraphicsSet0(CallbackInfo ci) {
		// Vanilla VulkanRenderPass pushes descriptors to set 0, invalidating Iris's command-buffer-level set 0 cache.
		VulkanSamplerHeap.invalidateGraphicsSet();
	}
}
