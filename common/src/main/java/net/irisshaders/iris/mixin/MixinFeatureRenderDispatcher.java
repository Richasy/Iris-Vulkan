package net.irisshaders.iris.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.irisshaders.iris.bench.IrisBench;
import net.irisshaders.iris.shadows.ShadowRenderingState;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.feature.phase.FeatureRenderPhase;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.Consumer;

@Mixin(FeatureRenderDispatcher.class)
public class MixinFeatureRenderDispatcher {
	@Unique
	private long iris$mainPrepStartNs;

	@Inject(method = "prepareFrame", at = @At("HEAD"))
	private void iris$benchMainPrepStart(SubmitNodeStorage storage, CallbackInfoReturnable<FeatureRenderDispatcher.PreparedFrame> cir) {
		if (IrisBench.isRecording() && !ShadowRenderingState.areShadowsCurrentlyBeingRendered()) {
			this.iris$mainPrepStartNs = System.nanoTime();
		} else {
			this.iris$mainPrepStartNs = 0L;
		}
	}

	@Inject(method = "prepareFrame", at = @At("RETURN"))
	private void iris$benchMainPrepEnd(SubmitNodeStorage storage, CallbackInfoReturnable<FeatureRenderDispatcher.PreparedFrame> cir) {
		if (this.iris$mainPrepStartNs != 0L) {
			IrisBench.addTime(IrisBench.T_MAIN_FEAT_PREP, System.nanoTime() - this.iris$mainPrepStartNs);
			this.iris$mainPrepStartNs = 0L;
		}
	}

	@WrapOperation(method = "prepareFrameWithContext", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/SubmitNodeStorage;drainPhases(Ljava/util/function/Consumer;)V"))
	private void iris$benchDrainPhases(SubmitNodeStorage instance, Consumer<FeatureRenderPhase<?>> consumer, Operation<Void> original) {
		if (!IrisBench.isRecording()) {
			original.call(instance, consumer);
			return;
		}
		long start = System.nanoTime();
		original.call(instance, consumer);
		IrisBench.addTime(ShadowRenderingState.areShadowsCurrentlyBeingRendered() ? IrisBench.T_SHADOW_FEAT_SORT : IrisBench.T_MAIN_FEAT_SORT,
			System.nanoTime() - start);
	}

	@WrapOperation(method = "prepareFrameWithContext", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/StagedVertexBuffer;upload()V"))
	private void iris$benchUpload(StagedVertexBuffer instance, Operation<Void> original) {
		if (!IrisBench.isRecording()) {
			original.call(instance);
			return;
		}
		long start = System.nanoTime();
		original.call(instance);
		IrisBench.addTime(ShadowRenderingState.areShadowsCurrentlyBeingRendered() ? IrisBench.T_SHADOW_FEAT_UPLOAD : IrisBench.T_MAIN_FEAT_UPLOAD,
			System.nanoTime() - start);
	}
}
