package net.irisshaders.iris.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.device.GpuDevice;
import net.irisshaders.iris.bench.IrisBench;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.Supplier;

@Mixin(targets = "net.minecraft.client.renderer.StagedVertexBuffer$GpuBufferPool")
public class MixinStagedVertexBufferPool {
	@WrapOperation(method = "acquire", at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/device/GpuDevice;createBuffer(Ljava/util/function/Supplier;IJ)Lcom/mojang/renderpearl/api/buffers/GpuBuffer;"))
	private GpuBuffer iris$countBufferCreate(GpuDevice device, Supplier<String> label, int usage, long size, Operation<GpuBuffer> original) {
		if (IrisBench.ENABLED) {
			IrisBench.inc(IrisBench.C_STAGED_VB_CREATES);
		}
		return original.call(device, label, usage, size);
	}
}
