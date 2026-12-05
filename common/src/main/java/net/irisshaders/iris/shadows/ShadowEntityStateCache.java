package net.irisshaders.iris.shadows;

import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.world.entity.Entity;
import org.jetbrains.annotations.Nullable;

import java.util.IdentityHashMap;

/**
 * Per-frame cache of EntityRenderState instances extracted by LevelExtractor for the main camera,
 * reused by ShadowRenderer to avoid duplicate EntityRenderDispatcher.extractEntity() work.
 * Always cleared at frame start and end so no Entity or EntityRenderState references persist.
 */
public final class ShadowEntityStateCache {
	private static final IdentityHashMap<Entity, EntityRenderState> STATES = new IdentityHashMap<>(128);

	private ShadowEntityStateCache() {
	}

	public static void clear() {
		if (!STATES.isEmpty()) {
			STATES.clear();
		}
	}

	public static void put(Entity entity, EntityRenderState state) {
		STATES.put(entity, state);
	}

	@Nullable
	public static EntityRenderState get(Entity entity) {
		return STATES.get(entity);
	}
}
