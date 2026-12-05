package net.irisshaders.iris.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.shadows.ShadowEntityStateCache;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelExtractor.class)
public class MixinLevelExtractor {
	@Inject(method = "extractVisibleEntities", at = @At("HEAD"))
	private void iris$clearShadowEntityStateCache(Camera camera, Frustum frustum, DeltaTracker deltaTracker,
		LevelRenderState levelRenderState, CallbackInfo ci) {
		ShadowEntityStateCache.clear();
	}

	@WrapOperation(method = "extractVisibleEntities", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/extract/LevelExtractor;extractEntity(Lnet/minecraft/world/entity/Entity;F)Lnet/minecraft/client/renderer/entity/state/EntityRenderState;"))
	private EntityRenderState iris$cacheMainEntityRenderState(LevelExtractor instance, Entity entity, float partialTicks,
		Operation<EntityRenderState> original) {
		EntityRenderState state = original.call(instance, entity, partialTicks);
		if (Iris.isPackInUseQuick()) {
			ShadowEntityStateCache.put(entity, state);
		}
		return state;
	}
}
