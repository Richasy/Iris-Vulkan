package net.irisshaders.iris.mixin.vertices;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import net.caffeinemc.mods.sodium.api.vertex.format.common.EntityVertex;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.irisshaders.iris.vertices.BlockSensitiveBufferBuilder;
import net.irisshaders.iris.vertices.BufferBuilderPolygonView;
import net.irisshaders.iris.vertices.ExtendedDataHelper;
import net.irisshaders.iris.vertices.ImmediateState;
import net.irisshaders.iris.vertices.IrisVertexFormats;
import net.irisshaders.iris.vertices.MojangBufferAccessor;
import net.irisshaders.iris.vertices.NormI8;
import net.irisshaders.iris.vertices.NormalHelper;
import net.irisshaders.iris.vertices.sodium.EntityToTerrainVertexSerializer;
import net.irisshaders.iris.vertices.sodium.ModelToEntityVertexSerializer;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.spongepowered.asm.mixin.Dynamic;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.ByteOrder;

/**
 * Dynamically and transparently extends the vanilla vertex formats with additional data
 */
@Mixin(value = BufferBuilder.class, priority = 1100)
public abstract class MixinBufferBuilder implements VertexConsumer, BlockSensitiveBufferBuilder {
	@Unique
	private static final int IRIS$UNKNOWN_OFFSET = -1;
	@Unique
	private static final boolean IRIS$LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
	@Unique
	private static final int IRIS$FAST_NONE = 0;
	@Unique
	private static final int IRIS$FAST_ENTITY_QUADS = 1;
	@Unique
	private static final int IRIS$FAST_TERRAIN_QUADS = 2;
	@Unique
	private static final int IRIS$ENTITY_STRIDE = 56;
	@Unique
	private static final int IRIS$TERRAIN_STRIDE = 52;
	@Unique
	private final BufferBuilderPolygonView polygon = new BufferBuilderPolygonView();
	@Unique
	private final Vector3f normal = new Vector3f();
	@Unique
	private final long[] vertexOffsets = new long[4];
	@Unique
	private boolean skipEndVertexOnce;
	@Unique
	private int iris$fastMode;
	@Unique
	private int iris$fastQuadCount;
	@Unique
	private float iris$q0x, iris$q0y, iris$q0z, iris$q0u, iris$q0v;
	@Unique
	private float iris$q1x, iris$q1y, iris$q1z, iris$q1u, iris$q1v;
	@Unique
	private float iris$q2x, iris$q2y, iris$q2z, iris$q2u, iris$q2v;
	@Shadow
	@Final
	private PrimitiveTopology primitiveTopology;
	@Shadow
	@Final
	private VertexFormat format;
	@Shadow
	@Final
	private int vertexSize;
	@Shadow
	@Final
	@Mutable
	private boolean blockFormat;
	@Shadow
	@Final
	@Mutable
	private boolean entityFormat;
	@Shadow
	private long vertexPointer;
	@Shadow
	private int vertices;
	@Shadow
	private int elementsToFill;
	@Shadow
	private boolean building;
	@Unique
	private boolean extending;
	@Unique
	private boolean injectNormalAndUV1;
	@Unique
	private int iris$vertexCount;
	@Unique
	private int currentBlock = -1;
	@Unique
	private byte currentRenderType = -1;
	@Unique
	private byte currentBlockEmission = -1;
	@Unique
	private int currentLocalPosX;
	@Unique
	private int currentLocalPosY;
	@Unique
	private int currentLocalPosZ;
	@Unique
	private int positionOffset = IRIS$UNKNOWN_OFFSET;
	@Unique
	private int uvOffset = IRIS$UNKNOWN_OFFSET;
	@Unique
	private int normalOffset = IRIS$UNKNOWN_OFFSET;
	@Unique
	private int midTexOffset = IRIS$UNKNOWN_OFFSET;
	@Unique
	private int tangentOffset = IRIS$UNKNOWN_OFFSET;
	@Unique
	private int midBlockOffset = IRIS$UNKNOWN_OFFSET;
	@Unique
	private int entityOffset = IRIS$UNKNOWN_OFFSET;
	@Unique
	private int entityIdOffset = IRIS$UNKNOWN_OFFSET;
	@Shadow
	@Final
	private ByteBufferBuilder buffer;

	@Shadow
	public abstract VertexConsumer setNormal(float f, float g, float h);

	@Shadow
	protected abstract void endLastVertex();

	@ModifyVariable(method = "<init>", at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/vertex/VertexFormat;contains(Ljava/lang/String;)Z"), argsOnly = true)
	private VertexFormat iris$extendFormat(VertexFormat format) {
		injectNormalAndUV1 = false;

		if (ImmediateState.skipExtension.get() || !ImmediateState.isRenderingLevel || !Iris.isPackInUseQuick()) {
			return format;
		}

		if (format.equals(DefaultVertexFormat.BLOCK) || format.equals(IrisVertexFormats.TERRAIN)) {
			extending = true;
			return IrisVertexFormats.TERRAIN;
		} else if (format.equals(DefaultVertexFormat.ENTITY) || format.equals(IrisVertexFormats.ENTITY)) {
			extending = true;
			return IrisVertexFormats.ENTITY;
		} else if (format.equals(DefaultVertexFormat.ENTITY_GLINT_SPECIAL) || format.equals(IrisVertexFormats.ENTITY_GLINT_SPECIAL)) {
			extending = true;
			return IrisVertexFormats.ENTITY_GLINT_SPECIAL;
		} else if (format.equals(DefaultVertexFormat.POSITION_TEX_LIGHTMAP_COLOR) || format.equals(IrisVertexFormats.GLYPH)) {
			extending = true;
			injectNormalAndUV1 = true;
			return IrisVertexFormats.GLYPH;
		}

		return format;
	}

	@Inject(method = "<init>", at = @At("TAIL"))
	private void iris$cacheOffsets(ByteBufferBuilder buffer, PrimitiveTopology primitiveTopology, VertexFormat format, CallbackInfo ci) {
		if (!extending) {
			return;
		}

		positionOffset = IrisVertexFormats.getOffset(this.format, DefaultVertexFormat.POSITION_SEMANTIC_NAME);
		uvOffset = IrisVertexFormats.getOffset(this.format, DefaultVertexFormat.UV0_SEMANTIC_NAME);
		normalOffset = IrisVertexFormats.getOffset(this.format, DefaultVertexFormat.NORMAL_SEMANTIC_NAME);
		midTexOffset = IrisVertexFormats.getOffset(this.format, IrisVertexFormats.MID_TEXTURE_ATTRIBUTE);
		tangentOffset = IrisVertexFormats.getOffset(this.format, IrisVertexFormats.TANGENT_ATTRIBUTE);
		midBlockOffset = IrisVertexFormats.getOffset(this.format, IrisVertexFormats.MID_BLOCK_ATTRIBUTE);
		entityOffset = IrisVertexFormats.getOffset(this.format, IrisVertexFormats.ENTITY_ATTRIBUTE);
		entityIdOffset = IrisVertexFormats.getOffset(this.format, IrisVertexFormats.ENTITY_ID_ATTRIBUTE);

		if (this.primitiveTopology == PrimitiveTopology.QUADS) {
			if (this.format == IrisVertexFormats.ENTITY && this.vertexSize == IRIS$ENTITY_STRIDE) {
				this.iris$fastMode = IRIS$FAST_ENTITY_QUADS;
				this.entityFormat = true;
			} else if (this.format == IrisVertexFormats.TERRAIN && this.vertexSize == IRIS$TERRAIN_STRIDE) {
				this.iris$fastMode = IRIS$FAST_TERRAIN_QUADS;
				this.blockFormat = true;
			}
		}
	}

	@Inject(method = "addVertex(FFFIFFIIFFF)V", at = @At("HEAD"), cancellable = true)
	private void iris$addVertexFast(float x, float y, float z, int color, float u, float v, int overlay, int light,
		float nx, float ny, float nz, CallbackInfo ci) {
		int mode = this.iris$fastMode;
		if (mode == IRIS$FAST_NONE) {
			return;
		}
		ci.cancel();

		if (!this.building) {
			throw new IllegalStateException("Not building!");
		}
		if (!this.skipEndVertexOnce && this.vertices > 0) {
			this.endLastVertex();
		}
		if (this.iris$vertexCount != 0) {
			// Mixed slow+fast partial quad: finish via standard consumer chain so extended data remains consistent.
			this.addVertex(x, y, z).setColor(color).setUv(u, v).setOverlay(overlay).setLight(light).setNormal(nx, ny, nz);
			return;
		}
		if (this.vertices >= 16777215) {
			throw new IllegalStateException("Trying to write too many vertices (>16777215) into BufferBuilder");
		}

		if (mode == IRIS$FAST_ENTITY_QUADS) {
			long ptr = this.buffer.reserve(IRIS$ENTITY_STRIDE);
			this.vertices++;
			this.vertexPointer = ptr;
			this.skipEndVertexOnce = true;

			MemoryUtil.memPutFloat(ptr, x);
			MemoryUtil.memPutFloat(ptr + 4L, y);
			MemoryUtil.memPutFloat(ptr + 8L, z);
			int abgr = ARGB.toABGR(color);
			MemoryUtil.memPutInt(ptr + 12L, IRIS$LITTLE_ENDIAN ? abgr : Integer.reverseBytes(abgr));
			MemoryUtil.memPutFloat(ptr + 16L, u);
			MemoryUtil.memPutFloat(ptr + 20L, v);
			iris$putPackedUv(ptr + 24L, overlay);
			iris$putPackedUv(ptr + 28L, light);

			boolean recalcNormal = ImmediateState.isRenderingLevel;
			if (!recalcNormal) {
				iris$putNormals(ptr + 32L, nx, ny, nz);
			}

			int q = this.iris$fastQuadCount;
			if (q == 0) {
				this.iris$q0x = x; this.iris$q0y = y; this.iris$q0z = z; this.iris$q0u = u; this.iris$q0v = v;
				this.iris$fastQuadCount = 1;
			} else if (q == 1) {
				this.iris$q1x = x; this.iris$q1y = y; this.iris$q1z = z; this.iris$q1u = u; this.iris$q1v = v;
				this.iris$fastQuadCount = 2;
			} else if (q == 2) {
				this.iris$q2x = x; this.iris$q2y = y; this.iris$q2z = z; this.iris$q2u = u; this.iris$q2v = v;
				this.iris$fastQuadCount = 3;
			} else {
				this.iris$fastQuadCount = 0;
				iris$finishEntityQuadFast(ptr, x, y, z, u, v, recalcNormal);
			}
		} else {
			long ptr = this.buffer.reserve(IRIS$TERRAIN_STRIDE);
			this.vertices++;
			this.vertexPointer = ptr;
			this.skipEndVertexOnce = true;

			MemoryUtil.memPutFloat(ptr, x);
			MemoryUtil.memPutFloat(ptr + 4L, y);
			MemoryUtil.memPutFloat(ptr + 8L, z);
			int abgr = ARGB.toABGR(color);
			MemoryUtil.memPutInt(ptr + 12L, IRIS$LITTLE_ENDIAN ? abgr : Integer.reverseBytes(abgr));
			MemoryUtil.memPutFloat(ptr + 16L, u);
			MemoryUtil.memPutFloat(ptr + 20L, v);
			iris$putPackedUv(ptr + 24L, light);

			boolean recalcNormal = ImmediateState.isRenderingLevel;
			if (!recalcNormal) {
				iris$putNormals(ptr + 28L, nx, ny, nz);
			}
			MemoryUtil.memPutInt(ptr + 48L, ExtendedDataHelper.computeMidBlock(x, y, z, currentLocalPosX, currentLocalPosY, currentLocalPosZ));
			MemoryUtil.memPutByte(ptr + 51L, currentBlockEmission);

			int q = this.iris$fastQuadCount;
			if (q == 0) {
				this.iris$q0x = x; this.iris$q0y = y; this.iris$q0z = z; this.iris$q0u = u; this.iris$q0v = v;
				this.iris$fastQuadCount = 1;
			} else if (q == 1) {
				this.iris$q1x = x; this.iris$q1y = y; this.iris$q1z = z; this.iris$q1u = u; this.iris$q1v = v;
				this.iris$fastQuadCount = 2;
			} else if (q == 2) {
				this.iris$q2x = x; this.iris$q2y = y; this.iris$q2z = z; this.iris$q2u = u; this.iris$q2v = v;
				this.iris$fastQuadCount = 3;
			} else {
				this.iris$fastQuadCount = 0;
				iris$finishTerrainQuadFast(ptr, x, y, z, u, v, recalcNormal);
			}
		}
	}

	@Unique
	private void iris$finishEntityQuadFast(long ptr3, float x3, float y3, float z3, float u3, float v3, boolean recalcNormal) {
		float x0 = this.iris$q0x, y0 = this.iris$q0y, z0 = this.iris$q0z, u0 = this.iris$q0u, v0 = this.iris$q0v;
		float x1 = this.iris$q1x, y1 = this.iris$q1y, z1 = this.iris$q1z, u1 = this.iris$q1u, v1 = this.iris$q1v;
		float x2 = this.iris$q2x, y2 = this.iris$q2y, z2 = this.iris$q2z, u2 = this.iris$q2u, v2 = this.iris$q2v;

		float dx0 = x2 - x0, dy0 = y2 - y0, dz0 = z2 - z0;
		float dx1 = x3 - x1, dy1 = y3 - y1, dz1 = z3 - z1;
		float normX = dy0 * dz1 - dz0 * dy1;
		float normY = dz0 * dx1 - dx0 * dz1;
		float normZ = dx0 * dy1 - dy0 * dx1;
		float lenSq = normX * normX + normY * normY + normZ * normZ;
		if (lenSq > 0.0f) {
			float invLen = (float) (1.0 / Math.sqrt(lenSq));
			normX *= invLen;
			normY *= invLen;
			normZ *= invLen;
		}

		int tangent = NormalHelper.computeTangent(normX, normY, normZ, x0, y0, z0, u0, v0, x1, y1, z1, u1, v1, x2, y2, z2, u2, v2);
		float midU = (u0 + u1 + u2 + u3) * 0.25f;
		float midV = (v0 + v1 + v2 + v3) * 0.25f;

		int entity = CapturedRenderingState.INSTANCE.getCurrentRenderedEntity();
		int blockEntity = CapturedRenderingState.INSTANCE.getCurrentRenderedBlockEntity();
		int item = CapturedRenderingState.INSTANCE.getCurrentRenderedItem();

		long p0 = ptr3 - 168L;
		long p1 = ptr3 - 112L;
		long p2 = ptr3 - 56L;

		if (recalcNormal) {
			int packedNormal = NormI8.pack(normX, normY, normZ, 0.0f);
			MemoryUtil.memPutInt(p0 + 32L, packedNormal);
			MemoryUtil.memPutInt(p1 + 32L, packedNormal);
			MemoryUtil.memPutInt(p2 + 32L, packedNormal);
			MemoryUtil.memPutInt(ptr3 + 32L, packedNormal);
		}

		if (IRIS$LITTLE_ENDIAN) {
			long packedIds = (entity & 0xFFFFL) | ((blockEntity & 0xFFFFL) << 16) | ((item & 0xFFFFL) << 32);
			long packedMid = Integer.toUnsignedLong(Float.floatToRawIntBits(midU))
				| ((long) Float.floatToRawIntBits(midV) << 32);

			MemoryUtil.memPutLong(p0 + 36L, packedIds);
			MemoryUtil.memPutLong(p0 + 44L, packedMid);
			MemoryUtil.memPutInt(p0 + 52L, tangent);

			MemoryUtil.memPutLong(p1 + 36L, packedIds);
			MemoryUtil.memPutLong(p1 + 44L, packedMid);
			MemoryUtil.memPutInt(p1 + 52L, tangent);

			MemoryUtil.memPutLong(p2 + 36L, packedIds);
			MemoryUtil.memPutLong(p2 + 44L, packedMid);
			MemoryUtil.memPutInt(p2 + 52L, tangent);

			MemoryUtil.memPutLong(ptr3 + 36L, packedIds);
			MemoryUtil.memPutLong(ptr3 + 44L, packedMid);
			MemoryUtil.memPutInt(ptr3 + 52L, tangent);
		} else {
			long[] ptrs = {p0, p1, p2, ptr3};
			for (long p : ptrs) {
				MemoryUtil.memPutShort(p + 36L, (short) entity);
				MemoryUtil.memPutShort(p + 38L, (short) blockEntity);
				MemoryUtil.memPutShort(p + 40L, (short) item);
				MemoryUtil.memPutShort(p + 42L, (short) 0);
				MemoryUtil.memPutFloat(p + 44L, midU);
				MemoryUtil.memPutFloat(p + 48L, midV);
				MemoryUtil.memPutInt(p + 52L, tangent);
			}
		}
	}

	@Unique
	private void iris$finishTerrainQuadFast(long ptr3, float x3, float y3, float z3, float u3, float v3, boolean recalcNormal) {
		float x0 = this.iris$q0x, y0 = this.iris$q0y, z0 = this.iris$q0z, u0 = this.iris$q0u, v0 = this.iris$q0v;
		float x1 = this.iris$q1x, y1 = this.iris$q1y, z1 = this.iris$q1z, u1 = this.iris$q1u, v1 = this.iris$q1v;
		float x2 = this.iris$q2x, y2 = this.iris$q2y, z2 = this.iris$q2z, u2 = this.iris$q2u, v2 = this.iris$q2v;

		float dx0 = x2 - x0, dy0 = y2 - y0, dz0 = z2 - z0;
		float dx1 = x3 - x1, dy1 = y3 - y1, dz1 = z3 - z1;
		float normX = dy0 * dz1 - dz0 * dy1;
		float normY = dz0 * dx1 - dx0 * dz1;
		float normZ = dx0 * dy1 - dy0 * dx1;
		float lenSq = normX * normX + normY * normY + normZ * normZ;
		if (lenSq > 0.0f) {
			float invLen = (float) (1.0 / Math.sqrt(lenSq));
			normX *= invLen;
			normY *= invLen;
			normZ *= invLen;
		}

		int tangent = NormalHelper.computeTangent(normX, normY, normZ, x0, y0, z0, u0, v0, x1, y1, z1, u1, v1, x2, y2, z2, u2, v2);
		float midU = (u0 + u1 + u2 + u3) * 0.25f;
		float midV = (v0 + v1 + v2 + v3) * 0.25f;

		long p0 = ptr3 - 156L;
		long p1 = ptr3 - 104L;
		long p2 = ptr3 - 52L;

		if (recalcNormal) {
			int packedNormal = NormI8.pack(normX, normY, normZ, 0.0f);
			MemoryUtil.memPutInt(p0 + 28L, packedNormal);
			MemoryUtil.memPutInt(p1 + 28L, packedNormal);
			MemoryUtil.memPutInt(p2 + 28L, packedNormal);
			MemoryUtil.memPutInt(ptr3 + 28L, packedNormal);
		}

		if (IRIS$LITTLE_ENDIAN) {
			int packedBlock = (currentBlock & 0xFFFF) | ((currentRenderType & 0xFFFF) << 16);
			long packedMid = Integer.toUnsignedLong(Float.floatToRawIntBits(midU))
				| ((long) Float.floatToRawIntBits(midV) << 32);

			MemoryUtil.memPutInt(p0 + 32L, packedBlock);
			MemoryUtil.memPutLong(p0 + 36L, packedMid);
			MemoryUtil.memPutInt(p0 + 44L, tangent);

			MemoryUtil.memPutInt(p1 + 32L, packedBlock);
			MemoryUtil.memPutLong(p1 + 36L, packedMid);
			MemoryUtil.memPutInt(p1 + 44L, tangent);

			MemoryUtil.memPutInt(p2 + 32L, packedBlock);
			MemoryUtil.memPutLong(p2 + 36L, packedMid);
			MemoryUtil.memPutInt(p2 + 44L, tangent);

			MemoryUtil.memPutInt(ptr3 + 32L, packedBlock);
			MemoryUtil.memPutLong(ptr3 + 36L, packedMid);
			MemoryUtil.memPutInt(ptr3 + 44L, tangent);
		} else {
			long[] ptrs = {p0, p1, p2, ptr3};
			for (long p : ptrs) {
				MemoryUtil.memPutShort(p + 32L, (short) currentBlock);
				MemoryUtil.memPutShort(p + 34L, currentRenderType);
				MemoryUtil.memPutFloat(p + 36L, midU);
				MemoryUtil.memPutFloat(p + 40L, midV);
				MemoryUtil.memPutInt(p + 44L, tangent);
			}
		}
	}

	@Unique
	private static void iris$putPackedUv(long ptr, int packed) {
		if (IRIS$LITTLE_ENDIAN) {
			MemoryUtil.memPutInt(ptr, packed);
		} else {
			MemoryUtil.memPutShort(ptr, (short) (packed & 0xFFFF));
			MemoryUtil.memPutShort(ptr + 2L, (short) ((packed >> 16) & 0xFFFF));
		}
	}

	@Unique
	private static void iris$putNormals(long ptr, float nx, float ny, float nz) {
		MemoryUtil.memPutByte(ptr, (byte) ((int) (Mth.clamp(nx, -1.0f, 1.0f) * 127.0f) & 0xFF));
		MemoryUtil.memPutByte(ptr + 1L, (byte) ((int) (Mth.clamp(ny, -1.0f, 1.0f) * 127.0f) & 0xFF));
		MemoryUtil.memPutByte(ptr + 2L, (byte) ((int) (Mth.clamp(nz, -1.0f, 1.0f) * 127.0f) & 0xFF));
	}

	@Inject(method = "addVertex(FFF)Lcom/mojang/blaze3d/vertex/VertexConsumer;", at = @At("RETURN"))
	private void iris$fillPerVertexData(float x, float y, float z, CallbackInfoReturnable<VertexConsumer> cir) {
		if (!extending || this.vertexPointer == -1L) {
			return;
		}

		if (midBlockOffset != IRIS$UNKNOWN_OFFSET) {
			long offset = this.vertexPointer + midBlockOffset;
			MemoryUtil.memPutInt(offset, ExtendedDataHelper.computeMidBlock(x, y, z, currentLocalPosX, currentLocalPosY, currentLocalPosZ));
			MemoryUtil.memPutByte(offset + 3, currentBlockEmission);
		}

		if (entityOffset != IRIS$UNKNOWN_OFFSET) {
			long offset = this.vertexPointer + entityOffset;
			MemoryUtil.memPutShort(offset, (short) currentBlock);
			MemoryUtil.memPutShort(offset + 2, currentRenderType);
		}

		if (entityIdOffset != IRIS$UNKNOWN_OFFSET) {
			long offset = this.vertexPointer + entityIdOffset;
			MemoryUtil.memPutShort(offset, (short) CapturedRenderingState.INSTANCE.getCurrentRenderedEntity());
			MemoryUtil.memPutShort(offset + 2, (short) CapturedRenderingState.INSTANCE.getCurrentRenderedBlockEntity());
			MemoryUtil.memPutShort(offset + 4, (short) CapturedRenderingState.INSTANCE.getCurrentRenderedItem());
			MemoryUtil.memPutShort(offset + 6, (short) 0);
		}
	}

	@Dynamic("Fast-path Sodium vertex pushes into extended Iris formats without VertexSerializerRegistry StampedLock lookup")
	@Inject(method = "sodium$push", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
	private void iris$sodiumPushFast(MemoryStack stack, long ptr, int count, VertexFormat srcFormat, CallbackInfo ci) {
		if (!this.extending) {
			return;
		}
		if (!this.skipEndVertexOnce && this.vertices > 0) {
			this.endLastVertex();
		}
		this.iris$fastQuadCount = 0;
		if (count <= 0) {
			this.skipEndVertexOnce = true;
			ci.cancel();
			return;
		}
		if (srcFormat == EntityVertex.FORMAT) {
			if (this.format == IrisVertexFormats.ENTITY && this.vertexSize == IRIS$ENTITY_STRIDE) {
				int length = count * IRIS$ENTITY_STRIDE;
				long dst = this.buffer.reserve(length);
				ModelToEntityVertexSerializer.serializeFast(ptr, dst, count);
				this.vertices += count;
				this.vertexPointer = dst + length - IRIS$ENTITY_STRIDE;
				this.elementsToFill = 0;
				this.skipEndVertexOnce = true;
				ci.cancel();
				return;
			} else if (this.format == IrisVertexFormats.TERRAIN && this.vertexSize == IRIS$TERRAIN_STRIDE) {
				int length = count * IRIS$TERRAIN_STRIDE;
				long dst = this.buffer.reserve(length);
				EntityToTerrainVertexSerializer.serializeFast(ptr, dst, count);
				this.vertices += count;
				this.vertexPointer = dst + length - IRIS$TERRAIN_STRIDE;
				this.elementsToFill = 0;
				this.skipEndVertexOnce = true;
				ci.cancel();
			}
		}
	}

	@Dynamic("Used to skip endLastVertex if the last push was made by Sodium")
	@Inject(method = "sodium$push", at = @At("TAIL"), remap = false, require = 0)
	private void iris$skipSodiumChange(CallbackInfo ci) {
		skipEndVertexOnce = true;
	}

	@Inject(method = "endLastVertex", at = @At("HEAD"))
	private void iris$beforeNext(CallbackInfo ci) {
		if (this.vertices == 0 || !extending) {
			return;
		}

		if (injectNormalAndUV1) {
			this.setNormal(0, 1, 0);
		}

		if (skipEndVertexOnce) {
			skipEndVertexOnce = false;
			return;
		}

		int vertexAmount = iris$vertexAmountForExtendedData();
		if (vertexAmount == 0) {
			return;
		}

		long base = ((MojangBufferAccessor) buffer).getPointer();
		long curRel = vertexPointer - base;
		if (iris$fastQuadCount != 0) {
			for (int i = iris$fastQuadCount; i >= 1; i--) {
				long prevRel = curRel - (long) i * this.vertexSize;
				long prevPtr = base + prevRel;
				if (this.iris$fastMode == IRIS$FAST_ENTITY_QUADS) {
					MemoryUtil.memPutShort(prevPtr + 36L, (short) CapturedRenderingState.INSTANCE.getCurrentRenderedEntity());
					MemoryUtil.memPutShort(prevPtr + 38L, (short) CapturedRenderingState.INSTANCE.getCurrentRenderedBlockEntity());
					MemoryUtil.memPutShort(prevPtr + 40L, (short) CapturedRenderingState.INSTANCE.getCurrentRenderedItem());
					MemoryUtil.memPutShort(prevPtr + 42L, (short) 0);
				} else if (this.iris$fastMode == IRIS$FAST_TERRAIN_QUADS) {
					MemoryUtil.memPutShort(prevPtr + 32L, (short) currentBlock);
					MemoryUtil.memPutShort(prevPtr + 34L, currentRenderType);
				}
				vertexOffsets[iris$vertexCount++] = prevRel;
			}
			iris$fastQuadCount = 0;
		}

		vertexOffsets[iris$vertexCount] = curRel;
		iris$vertexCount++;

		if (iris$vertexCount == vertexAmount) {
			fillExtendedData(vertexAmount);
		}
	}

	@Override
	public void beginBlock(int block, byte renderType, byte blockEmission, int localPosX, int localPosY, int localPosZ) {
		this.currentBlock = block;
		this.currentRenderType = renderType;
		this.currentBlockEmission = blockEmission;
		this.currentLocalPosX = localPosX;
		this.currentLocalPosY = localPosY;
		this.currentLocalPosZ = localPosZ;
	}

	@Override
	public void endBlock() {
		this.currentBlock = -1;
		this.currentRenderType = -1;
		this.currentBlockEmission = -1;
		this.currentLocalPosX = 0;
		this.currentLocalPosY = 0;
		this.currentLocalPosZ = 0;
	}

	@Unique
	private int iris$vertexAmountForExtendedData() {
		if (this.primitiveTopology == PrimitiveTopology.QUADS) {
			return 4;
		} else if (this.primitiveTopology == PrimitiveTopology.TRIANGLES) {
			return 3;
		}

		return 0;
	}

	@Unique
	private void fillExtendedData(int vertexAmount) {
		iris$vertexCount = 0;

		if (positionOffset == IRIS$UNKNOWN_OFFSET || uvOffset == IRIS$UNKNOWN_OFFSET || midTexOffset == IRIS$UNKNOWN_OFFSET || normalOffset == IRIS$UNKNOWN_OFFSET || tangentOffset == IRIS$UNKNOWN_OFFSET) {
			return;
		}

		long basePointer = ((MojangBufferAccessor) buffer).getPointer();
		polygon.setup(basePointer, vertexOffsets, positionOffset, uvOffset);

		float midU = 0;
		float midV = 0;

		for (int vertex = 0; vertex < vertexAmount; vertex++) {
			midU += polygon.u(vertex);
			midV += polygon.v(vertex);
		}

		midU /= vertexAmount;
		midV /= vertexAmount;

		if (vertexAmount == 3) {
			// NormalHelper.computeFaceNormalTri(normal, polygon);	// Removed to enable smooth shaded triangles. Mods rendering triangles with bad normals need to recalculate their normals manually or otherwise shading might be inconsistent.

			for (int vertex = 0; vertex < vertexAmount; vertex++) {
				long newPointer = basePointer + vertexOffsets[vertex];
				int vertexNormal = MemoryUtil.memGetInt(newPointer + normalOffset); // retrieve per-vertex normal

				int tangent = NormalHelper.computeTangentSmooth(NormI8.unpackX(vertexNormal), NormI8.unpackY(vertexNormal),
					NormI8.unpackZ(vertexNormal), polygon);

				MemoryUtil.memPutFloat(newPointer + midTexOffset, midU);
				MemoryUtil.memPutFloat(newPointer + midTexOffset + 4, midV);
				MemoryUtil.memPutInt(newPointer + tangentOffset, tangent);
			}
		} else {
			// TODO: Temporary fix for EMI item batching
			boolean recalculateNormal = ImmediateState.isRenderingLevel;
			NormalHelper.computeFaceNormal(normal, polygon);
			int packedNormal = 0;
			if (recalculateNormal) {
				packedNormal = NormI8.pack(normal.x, normal.y, normal.z, 0.0f);
			}
			int tangent = NormalHelper.computeTangent(normal.x, normal.y, normal.z, polygon);

			for (int vertex = 0; vertex < vertexAmount; vertex++) {
				long newPointer = basePointer + vertexOffsets[vertex];

				MemoryUtil.memPutFloat(newPointer + midTexOffset, midU);
				MemoryUtil.memPutFloat(newPointer + midTexOffset + 4, midV);
				if (recalculateNormal) {
					MemoryUtil.memPutInt(newPointer + normalOffset, packedNormal);
				}
				MemoryUtil.memPutInt(newPointer + tangentOffset, tangent);
			}
		}
	}
}
