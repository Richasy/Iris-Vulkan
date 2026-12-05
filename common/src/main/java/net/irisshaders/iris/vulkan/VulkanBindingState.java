package net.irisshaders.iris.vulkan;

import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.Arrays;

// this exists to help the drivers that do not manage to track this themselves... like NVIDIA! Thanks.
public class VulkanBindingState {
	private long pipeline;
	private long descriptorSet;
	private int descriptorSetEpoch;
	private Object validatedPackBindings;
	private long pushDescLayout;
	private long pushDescDrawLayout;
	private int pushDescCount;
	private long[] pushDescData = new long[32];
	private long pushUniformLayout;
	private int pushUniformSize;
	private long[] pushUniformWords = new long[16];
	private byte[] pushUniformTail = new byte[7];
	private long zeroVertexBuffer;
	private int zeroVertexBinding = -1;

	public void reset() {
		this.pipeline = 0;
		this.descriptorSet = 0;
		this.descriptorSetEpoch = 0;
		this.validatedPackBindings = null;
		this.pushDescLayout = 0;
		this.pushDescDrawLayout = 0;
		this.pushDescCount = -1;
		this.pushUniformLayout = 0;
		this.pushUniformSize = -1;
		this.zeroVertexBuffer = 0;
		this.zeroVertexBinding = -1;
	}

	public boolean pipeline(long pipeline) {
		if (this.pipeline == pipeline) return false;
		this.pipeline = pipeline;
		return true;
	}

	public boolean descriptorSet(long set, int epoch) {
		if (this.descriptorSet == set && this.descriptorSetEpoch == epoch) return false;
		this.descriptorSet = set;
		this.descriptorSetEpoch = epoch;
		return true;
	}

	public boolean packSamplersNeedValidation(Object bindings) {
		if (this.validatedPackBindings == bindings) return false;
		this.validatedPackBindings = bindings;
		return true;
	}

	public boolean pushDescriptorsChanged(long pipelineLayout, long drawLayout, long[] values, int count) {
		if (this.pushDescLayout == pipelineLayout && this.pushDescDrawLayout == drawLayout && this.pushDescCount == count) {
			boolean same = true;
			for (int i = 0; i < count; i++) {
				if (this.pushDescData[i] != values[i]) {
					same = false;
					break;
				}
			}
			if (same) {
				return false;
			}
		}
		if (this.pushDescData.length < count) {
			this.pushDescData = Arrays.copyOf(values, count);
		} else {
			System.arraycopy(values, 0, this.pushDescData, 0, count);
		}
		this.pushDescLayout = pipelineLayout;
		this.pushDescDrawLayout = drawLayout;
		this.pushDescCount = count;
		return true;
	}

	public boolean pushUniformsChanged(long pipelineLayout, ByteBuffer data) {
		int size = data.remaining();
		if (size == 0) {
			return false;
		}
		long addr = MemoryUtil.memAddress(data);
		int words = size >>> 3;
		int tail = size & 7;
		if (this.pushUniformLayout == pipelineLayout && this.pushUniformSize == size) {
			boolean same = true;
			for (int i = 0; i < words; i++) {
				if (this.pushUniformWords[i] != MemoryUtil.memGetLong(addr + ((long) i << 3))) {
					same = false;
					break;
				}
			}
			if (same && tail != 0) {
				long tailBase = addr + ((long) words << 3);
				for (int i = 0; i < tail; i++) {
					if (this.pushUniformTail[i] != MemoryUtil.memGetByte(tailBase + i)) {
						same = false;
						break;
					}
				}
			}
			if (same) {
				return false;
			}
		}
		if (this.pushUniformWords.length < words) {
			this.pushUniformWords = new long[words];
		}
		for (int i = 0; i < words; i++) {
			this.pushUniformWords[i] = MemoryUtil.memGetLong(addr + ((long) i << 3));
		}
		if (tail != 0) {
			long tailBase = addr + ((long) words << 3);
			for (int i = 0; i < tail; i++) {
				this.pushUniformTail[i] = MemoryUtil.memGetByte(tailBase + i);
			}
		}
		this.pushUniformLayout = pipelineLayout;
		this.pushUniformSize = size;
		return true;
	}

	public boolean zeroVertexBufferChanged(int binding, long buffer) {
		if (this.zeroVertexBinding == binding && this.zeroVertexBuffer == buffer) return false;
		this.zeroVertexBinding = binding;
		this.zeroVertexBuffer = buffer;
		return true;
	}

}
