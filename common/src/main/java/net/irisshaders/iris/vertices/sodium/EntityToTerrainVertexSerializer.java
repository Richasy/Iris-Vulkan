package net.irisshaders.iris.vertices.sodium;

import net.caffeinemc.mods.sodium.api.util.NormI8;
import net.caffeinemc.mods.sodium.api.vertex.format.common.EntityVertex;
import net.caffeinemc.mods.sodium.api.vertex.serializer.VertexSerializer;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.irisshaders.iris.vertices.IrisVertexFormats;
import net.irisshaders.iris.vertices.NormalHelper;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteOrder;

public class EntityToTerrainVertexSerializer implements VertexSerializer {
	private static final boolean LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
	private static final int MIDCOORD = IrisVertexFormats.TERRAIN.getElement("mc_midTexCoord").offset();
	private static final int TANGENT = IrisVertexFormats.TERRAIN.getElement("at_tangent").offset();
	private static final int SRC_STRIDE = EntityVertex.STRIDE;
	private static final int DST_STRIDE = IrisVertexFormats.TERRAIN.getVertexSize();

	@Override
	public void serialize(long src, long dst, int vertexCount) {
		serializeFast(src, dst, vertexCount);
	}

	public static void serializeFast(long srcBase, long dstBase, int vertexCount) {
		// Only accept quads, to be safe
		final int quadCount = vertexCount >> 2;
		final short entity = (short) CapturedRenderingState.INSTANCE.getCurrentRenderedEntity();
		final short blockEntity = (short) CapturedRenderingState.INSTANCE.getCurrentRenderedBlockEntity();
		final int packedIds = LITTLE_ENDIAN
			? (entity & 0xFFFF) | ((blockEntity & 0xFFFF) << 16)
			: ((entity & 0xFFFF) << 16) | (blockEntity & 0xFFFF);

		long src = srcBase;
		long dst = dstBase;
		for (int i = 0; i < quadCount; i++) {
			final long v0 = src;
			final long v1 = src + SRC_STRIDE;
			final long v2 = v1 + SRC_STRIDE;
			final long v3 = v2 + SRC_STRIDE;

			final int normal = MemoryUtil.memGetInt(v0 + 32);
			final float v0x = MemoryUtil.memGetFloat(v0);
			final float v0y = MemoryUtil.memGetFloat(v0 + 4);
			final float v0z = MemoryUtil.memGetFloat(v0 + 8);
			final float v0u = MemoryUtil.memGetFloat(v0 + 16);
			final float v0v = MemoryUtil.memGetFloat(v0 + 20);

			final float v1x = MemoryUtil.memGetFloat(v1);
			final float v1y = MemoryUtil.memGetFloat(v1 + 4);
			final float v1z = MemoryUtil.memGetFloat(v1 + 8);
			final float v1u = MemoryUtil.memGetFloat(v1 + 16);
			final float v1v = MemoryUtil.memGetFloat(v1 + 20);

			final float v2x = MemoryUtil.memGetFloat(v2);
			final float v2y = MemoryUtil.memGetFloat(v2 + 4);
			final float v2z = MemoryUtil.memGetFloat(v2 + 8);
			final float v2u = MemoryUtil.memGetFloat(v2 + 16);
			final float v2v = MemoryUtil.memGetFloat(v2 + 20);

			final int tangent = NormalHelper.computeTangent(null, NormI8.unpackX(normal), NormI8.unpackY(normal), NormI8.unpackZ(normal),
				v0x, v0y, v0z, v0u, v0v, v1x, v1y, v1z, v1u, v1v, v2x, v2y, v2z, v2u, v2v);

			final float midU = (v0u + v1u + v2u + MemoryUtil.memGetFloat(v3 + 16)) * 0.25f;
			final float midV = (v0v + v1v + v2v + MemoryUtil.memGetFloat(v3 + 20)) * 0.25f;
			final long packedMid = LITTLE_ENDIAN
				? Integer.toUnsignedLong(Float.floatToRawIntBits(midU)) | ((long) Float.floatToRawIntBits(midV) << 32)
				: ((long) Float.floatToRawIntBits(midU) << 32) | Integer.toUnsignedLong(Float.floatToRawIntBits(midV));

			long writeSrc = v0;
			long writeDst = dst;
			for (int j = 0; j < 4; j++) {
				MemoryUtil.memPutLong(writeDst, MemoryUtil.memGetLong(writeSrc));
				MemoryUtil.memPutLong(writeDst + 8, MemoryUtil.memGetLong(writeSrc + 8));
				MemoryUtil.memPutLong(writeDst + 16, MemoryUtil.memGetLong(writeSrc + 16));
				MemoryUtil.memPutInt(writeDst + 24, MemoryUtil.memGetInt(writeSrc + 28));
				MemoryUtil.memPutInt(writeDst + 28, normal);
				MemoryUtil.memPutInt(writeDst + 32, packedIds);
				MemoryUtil.memPutLong(writeDst + MIDCOORD, packedMid);
				MemoryUtil.memPutInt(writeDst + TANGENT, tangent);
				MemoryUtil.memPutInt(writeDst + 48, 0);

				writeSrc += SRC_STRIDE;
				writeDst += DST_STRIDE;
			}
			src += SRC_STRIDE * 4L;
			dst += DST_STRIDE * 4L;
		}
	}
}
