package net.irisshaders.iris.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.irisshaders.iris.bench.IrisBench;
import net.irisshaders.iris.shadows.ShadowRenderingState;
import net.minecraft.client.renderer.feature.BlockModelFeatureRenderer;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.ItemFeatureRenderer;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;

import java.util.List;

@Mixin(RenderTypeFeatureRenderer.class)
public class MixinRenderTypeFeatureRenderer {
	@WrapMethod(method = "prepareGroup")
	private void iris$benchPrepareGroup(FeatureFrameContext context, List<?> submits, boolean strictlyOrdered, Operation<Void> original) {
		if (!IrisBench.isRecording()) {
			original.call(context, submits, strictlyOrdered);
			return;
		}
		boolean shadow = ShadowRenderingState.areShadowsCurrentlyBeingRendered();
		long start = System.nanoTime();
		original.call(context, submits, strictlyOrdered);
		long elapsed = System.nanoTime() - start;
		if (shadow) {
			IrisBench.inc(IrisBench.C_SHADOW_FEAT_GROUPS);
			IrisBench.addCount(IrisBench.C_SHADOW_FEAT_SUBMITS, submits.size());
			Object self = this;
			if (self instanceof ModelFeatureRenderer) {
				IrisBench.addTime(IrisBench.T_SHADOW_FEAT_MODEL, elapsed);
			} else if (self instanceof ItemFeatureRenderer) {
				IrisBench.addTime(IrisBench.T_SHADOW_FEAT_ITEM, elapsed);
			} else if (self instanceof BlockModelFeatureRenderer) {
				IrisBench.addTime(IrisBench.T_SHADOW_FEAT_BLOCK, elapsed);
			} else {
				IrisBench.addTime(IrisBench.T_SHADOW_FEAT_OTHER, elapsed);
			}
		} else {
			IrisBench.inc(IrisBench.C_MAIN_FEAT_GROUPS);
			IrisBench.addCount(IrisBench.C_MAIN_FEAT_SUBMITS, submits.size());
			IrisBench.addTime(IrisBench.T_MAIN_FEAT_BUILD, elapsed);
		}
	}
}
