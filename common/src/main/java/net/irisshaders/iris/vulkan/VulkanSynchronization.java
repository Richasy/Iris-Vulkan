package net.irisshaders.iris.vulkan;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.irisshaders.iris.bench.IrisBench;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;

import java.util.Arrays;

import static org.lwjgl.vulkan.KHRSynchronization2.*;

/**
 * Hybrid per-resource + global Sync2 barrier tracker.
 * Tracks RAW/WAR/WAW hazards per VkImage and VkBuffer handle for targeted transfers,
 * clears, mipmaps, composite passes, and compute dispatches, while seamlessly folding
 * into a global Sync2 state for open-ended passes (world / vanilla UI / external CBs).
 */
public class VulkanSynchronization {
	public static final long GRAPHICS = VK_PIPELINE_STAGE_2_ALL_GRAPHICS_BIT_KHR | VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT_KHR;
	public static final long GRAPHICS_READS = VK_ACCESS_2_SHADER_READ_BIT_KHR | VK_ACCESS_2_UNIFORM_READ_BIT_KHR
		| VK_ACCESS_2_VERTEX_ATTRIBUTE_READ_BIT_KHR | VK_ACCESS_2_INDEX_READ_BIT_KHR | VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT_KHR
		| VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT_KHR | VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT_KHR;
	public static final long GRAPHICS_WRITES = VK_ACCESS_2_SHADER_WRITE_BIT_KHR | VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT_KHR
		| VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT_KHR;

	private final ResourceTable images = new ResourceTable(128);
	private final ResourceTable buffers = new ResourceTable(64);

	private long globalWriteStages;
	private long globalWriteAccess;
	private long globalAvailableStages;
	private long globalVisibleStage;
	private long globalVisibleAccess;
	private long globalReaderStages;
	// Destination stages for which all current globalReaderStages have already been waited on.
	private long globalReadersSyncedDst;

	// Reusable batch scratch buffers (render-thread only)
	private long[] opHandles = new long[64];
	private boolean[] opIsBuffer = new boolean[64];
	private long[] opStage = new long[64];
	private long[] opReadAccess = new long[64];
	private long[] opWriteAccess = new long[64];
	private int opCount;
	private int batchEpoch = 1;

	public void beginBatch() {
		this.opCount = 0;
	}

	public void readImage(long image, long stage, long readAccess) {
		if (image != 0L && readAccess != 0L) {
			this.addOp(image, false, stage, readAccess, 0L);
		}
	}

	public void writeImage(long image, long stage, long readAccess, long writeAccess) {
		if (image != 0L && (readAccess | writeAccess) != 0L) {
			this.addOp(image, false, stage, readAccess, writeAccess);
		}
	}

	public void readBuffer(long buffer, long stage, long readAccess) {
		if (buffer != 0L && readAccess != 0L) {
			this.addOp(buffer, true, stage, readAccess, 0L);
		}
	}

	public void writeBuffer(long buffer, long stage, long readAccess, long writeAccess) {
		if (buffer != 0L && (readAccess | writeAccess) != 0L) {
			this.addOp(buffer, true, stage, readAccess, writeAccess);
		}
	}

	private void addOp(long handle, boolean isBuffer, long stage, long readAccess, long writeAccess) {
		if (stage == 0L) {
			throw new IllegalArgumentException("memory accesses require a pipeline stage");
		}
		int idx = this.opCount;
		if (idx == this.opHandles.length) {
			int next = this.opHandles.length * 2;
			this.opHandles = Arrays.copyOf(this.opHandles, next);
			this.opIsBuffer = Arrays.copyOf(this.opIsBuffer, next);
			this.opStage = Arrays.copyOf(this.opStage, next);
			this.opReadAccess = Arrays.copyOf(this.opReadAccess, next);
			this.opWriteAccess = Arrays.copyOf(this.opWriteAccess, next);
		}
		this.opHandles[idx] = handle;
		this.opIsBuffer[idx] = isBuffer;
		this.opStage[idx] = stage;
		this.opReadAccess[idx] = readAccess;
		this.opWriteAccess[idx] = writeAccess;
		this.opCount = idx + 1;
	}

	public void commitBatch() {
		this.commitBatch(IrisBench.C_BARRIER_TRANSFER);
	}

	public void commitBatch(int categoryCounter) {
		if (IrisBench.ENABLED) {
			IrisBench.inc(IrisBench.C_IRIS_SYNC_CALLS);
		}
		int count = this.opCount;
		this.opCount = 0;
		if (count == 0) {
			return;
		}

		long barSrcStage = 0L;
		long barSrcAccess = 0L;
		long barDstStage = 0L;
		long barDstAccess = 0L;

		// Pass 1: inspect all touched resources + global state to accumulate minimal barrier.
		for (int i = 0; i < count; i++) {
			var table = this.opIsBuffer[i] ? this.buffers : this.images;
			int slot = table.find(this.opHandles[i]);
			long stage = this.opStage[i];
			long reads = this.opReadAccess[i];
			long writes = this.opWriteAccess[i];

			if (writes != 0L) {
				if (slot >= 0) {
					long wSrc = table.writeStages[slot] | table.readerStages[slot]
						| (reads != 0L ? table.availableStages[slot] : 0L);
					if (wSrc != 0L) {
						barSrcStage |= wSrc;
						barSrcAccess |= table.writeAccess[slot];
						barDstStage |= stage;
						barDstAccess |= reads | writes;
					}
				}
				if (this.globalWriteStages != 0L) {
					barSrcStage |= this.globalWriteStages | this.globalAvailableStages;
					barSrcAccess |= this.globalWriteAccess;
					barDstStage |= stage;
					barDstAccess |= reads | writes;
				} else if (reads != 0L && this.globalAvailableStages != 0L
					&& ((this.globalVisibleStage & stage) != stage || (this.globalVisibleAccess & reads) != reads)) {
					barSrcStage |= this.globalAvailableStages;
					barDstStage |= stage;
					barDstAccess |= reads;
				}
				if (this.globalReaderStages != 0L && (this.globalReadersSyncedDst & stage) != stage) {
					barSrcStage |= this.globalReaderStages;
					barDstStage |= stage;
				}
			} else if (reads != 0L) {
				if (slot >= 0) {
					if (table.writeStages[slot] != 0L) {
						barSrcStage |= table.writeStages[slot] | table.availableStages[slot];
						barSrcAccess |= table.writeAccess[slot];
						barDstStage |= stage;
						barDstAccess |= reads;
					} else if (table.availableStages[slot] != 0L
						&& ((table.visibleStage[slot] & stage) != stage || (table.visibleAccess[slot] & reads) != reads)) {
						barSrcStage |= table.availableStages[slot];
						barDstStage |= stage;
						barDstAccess |= reads;
					}
				}
				if (this.globalWriteStages != 0L) {
					barSrcStage |= this.globalWriteStages | this.globalAvailableStages;
					barSrcAccess |= this.globalWriteAccess;
					barDstStage |= stage;
					barDstAccess |= reads;
				} else if (this.globalAvailableStages != 0L
					&& ((this.globalVisibleStage & stage) != stage || (this.globalVisibleAccess & reads) != reads)) {
					barSrcStage |= this.globalAvailableStages;
					barDstStage |= stage;
					barDstAccess |= reads;
				}
			}
		}

		if (barSrcStage != 0L) {
			emitBarrier(barSrcStage, barSrcAccess, barDstStage, barDstAccess, categoryCounter);

			// Update global state satisfied by this barrier.
			if (this.globalWriteStages != 0L
				&& (barSrcStage & this.globalWriteStages) == this.globalWriteStages
				&& (barSrcAccess & this.globalWriteAccess) == this.globalWriteAccess) {
				this.globalWriteStages = 0L;
				this.globalWriteAccess = 0L;
				this.globalAvailableStages |= barDstStage;
				this.globalVisibleStage = barDstStage;
				this.globalVisibleAccess = barDstAccess;
			} else if (this.globalAvailableStages != 0L
				&& (barSrcStage & this.globalAvailableStages) == this.globalAvailableStages
				&& barDstAccess != 0L) {
				if (barDstStage == this.globalVisibleStage) {
					this.globalVisibleAccess |= barDstAccess;
				} else if (barDstAccess == this.globalVisibleAccess) {
					this.globalVisibleStage |= barDstStage;
				} else {
					this.globalVisibleStage = barDstStage;
					this.globalVisibleAccess = barDstAccess;
				}
			}
			if (this.globalReaderStages != 0L && (barSrcStage & this.globalReaderStages) == this.globalReaderStages) {
				this.globalReadersSyncedDst |= barDstStage;
			}
		}

		int epoch = ++this.batchEpoch;
		if (epoch == 0) {
			this.images.clearEpochs();
			this.buffers.clearEpochs();
			epoch = ++this.batchEpoch;
		}

		// Pass 2a: apply all read-only updates first.
		for (int i = 0; i < count; i++) {
			if (this.opWriteAccess[i] != 0L) {
				continue;
			}
			var table = this.opIsBuffer[i] ? this.buffers : this.images;
			int slot = table.getOrCreate(this.opHandles[i]);
			long stage = this.opStage[i];
			long reads = this.opReadAccess[i];
			if (table.writeStages[slot] != 0L) {
				table.writeStages[slot] = 0L;
				table.writeAccess[slot] = 0L;
				table.availableStages[slot] = barDstStage;
				table.visibleStage[slot] = barDstStage;
				table.visibleAccess[slot] = barDstAccess;
			} else if (table.availableStages[slot] != 0L && barSrcStage != 0L
				&& ((table.visibleStage[slot] & stage) != stage || (table.visibleAccess[slot] & reads) != reads)) {
				if (barDstStage == table.visibleStage[slot]) {
					table.visibleAccess[slot] |= barDstAccess;
				} else if (barDstAccess == table.visibleAccess[slot]) {
					table.visibleStage[slot] |= barDstStage;
				} else {
					table.visibleStage[slot] = barDstStage;
					table.visibleAccess[slot] = barDstAccess;
				}
			}
			table.readerStages[slot] |= stage;
			if (table.lastReadEpoch[slot] != epoch) {
				table.lastReadEpoch[slot] = epoch;
				table.batchReadStages[slot] = stage;
			} else {
				table.batchReadStages[slot] |= stage;
			}
			table.markDirty(slot);
		}

		// Pass 2b: apply all write updates (preserving any same-batch reads on the same handle).
		for (int i = 0; i < count; i++) {
			long writes = this.opWriteAccess[i];
			if (writes == 0L) {
				continue;
			}
			var table = this.opIsBuffer[i] ? this.buffers : this.images;
			int slot = table.getOrCreate(this.opHandles[i]);
			long stage = this.opStage[i];
			long reads = this.opReadAccess[i];
			if (table.lastWriteEpoch[slot] != epoch) {
				table.lastWriteEpoch[slot] = epoch;
				table.writeStages[slot] = stage;
				table.writeAccess[slot] = writes;
				table.availableStages[slot] = 0L;
				table.visibleStage[slot] = 0L;
				table.visibleAccess[slot] = 0L;
				long sameBatchReads = table.lastReadEpoch[slot] == epoch ? table.batchReadStages[slot] : 0L;
				table.readerStages[slot] = (reads != 0L ? stage : 0L) | sameBatchReads;
			} else {
				table.writeStages[slot] |= stage;
				table.writeAccess[slot] |= writes;
				if (reads != 0L) {
					table.readerStages[slot] |= stage;
				}
			}
			table.markDirty(slot);
		}
	}

	public void syncBufferTransfer(long srcBuffer, long dstBuffer) {
		this.beginBatch();
		if (srcBuffer != 0L) {
			this.readBuffer(srcBuffer, VK_PIPELINE_STAGE_2_COPY_BIT_KHR, VK_ACCESS_2_TRANSFER_READ_BIT_KHR);
		}
		if (dstBuffer != 0L) {
			this.writeBuffer(dstBuffer, VK_PIPELINE_STAGE_2_COPY_BIT_KHR, 0L, VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR);
		}
		this.commitBatch();
	}

	public void syncBufferClear(long dstBuffer) {
		this.beginBatch();
		this.writeBuffer(dstBuffer, VK_PIPELINE_STAGE_2_CLEAR_BIT_KHR, 0L, VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR);
		this.commitBatch();
	}

	public void syncImageClear(long dstImage) {
		this.beginBatch();
		this.writeImage(dstImage, VK_PIPELINE_STAGE_2_CLEAR_BIT_KHR, 0L, VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR);
		this.commitBatch();
	}

	public void syncImageCopy(long srcImage, long dstImage) {
		this.beginBatch();
		this.readImage(srcImage, VK_PIPELINE_STAGE_2_COPY_BIT_KHR, VK_ACCESS_2_TRANSFER_READ_BIT_KHR);
		this.writeImage(dstImage, VK_PIPELINE_STAGE_2_COPY_BIT_KHR, 0L, VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR);
		this.commitBatch();
	}

	public void syncBufferToImage(long srcBuffer, long dstImage) {
		this.beginBatch();
		if (srcBuffer != 0L) {
			this.readBuffer(srcBuffer, VK_PIPELINE_STAGE_2_COPY_BIT_KHR, VK_ACCESS_2_TRANSFER_READ_BIT_KHR);
		}
		this.writeImage(dstImage, VK_PIPELINE_STAGE_2_COPY_BIT_KHR, 0L, VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR);
		this.commitBatch();
	}

	public void syncImageToBuffer(long srcImage, long dstBuffer) {
		this.beginBatch();
		this.readImage(srcImage, VK_PIPELINE_STAGE_2_COPY_BIT_KHR, VK_ACCESS_2_TRANSFER_READ_BIT_KHR);
		this.writeBuffer(dstBuffer, VK_PIPELINE_STAGE_2_COPY_BIT_KHR, 0L, VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR);
		this.commitBatch();
	}

	public void syncImageBlit(long image) {
		this.beginBatch();
		this.writeImage(image, VK_PIPELINE_STAGE_2_BLIT_BIT_KHR, VK_ACCESS_2_TRANSFER_READ_BIT_KHR, VK_ACCESS_2_TRANSFER_WRITE_BIT_KHR);
		this.commitBatch();
	}

	public void syncDepthMipPass(long image) {
		this.beginBatch();
		this.readImage(image, VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT_KHR, VK_ACCESS_2_SHADER_SAMPLED_READ_BIT_KHR);
		this.writeImage(image,
			VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT_KHR | VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT_KHR,
			VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT_KHR,
			VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT_KHR);
		this.commitBatch(IrisBench.C_BARRIER_COMPOSITE);
	}

	public void syncColorMipmapDispatch(long image, long counterBuffer) {
		this.beginBatch();
		this.writeImage(image, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
			VK_ACCESS_2_SHADER_READ_BIT_KHR, VK_ACCESS_2_SHADER_WRITE_BIT_KHR);
		this.writeBuffer(counterBuffer, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR,
			VK_ACCESS_2_SHADER_STORAGE_READ_BIT_KHR, VK_ACCESS_2_SHADER_STORAGE_WRITE_BIT_KHR);
		this.commitBatch(IrisBench.C_BARRIER_COMPUTE);
	}

	public void forgetImage(long image) {
		if (image != 0L) {
			this.images.markRetired(image);
		}
	}

	private void foldDirtyIntoGlobal() {
		foldTableIntoGlobal(this.images);
		foldTableIntoGlobal(this.buffers);
	}

	private void foldTableIntoGlobal(ResourceTable table) {
		int count = table.dirtyCount;
		if (count == 0) {
			return;
		}
		for (int i = 0; i < count; i++) {
			int slot = table.dirtyIndices[i];
			long ws = table.writeStages[slot];
			if (ws != 0L) {
				this.globalWriteStages |= ws;
				this.globalWriteAccess |= table.writeAccess[slot];
			}
			long avail = table.availableStages[slot];
			if (avail != 0L) {
				this.globalAvailableStages |= avail;
				if (table.visibleStage[slot] != this.globalVisibleStage || table.visibleAccess[slot] != this.globalVisibleAccess) {
					this.globalVisibleStage = 0L;
					this.globalVisibleAccess = 0L;
				}
			}
			long rs = table.readerStages[slot];
			if (rs != 0L) {
				this.globalReaderStages |= rs;
				this.globalReadersSyncedDst = 0L;
			}
			table.clearSlot(slot);
		}
		table.dirtyCount = 0;
		table.reclaimRetired();
	}

	public void sync(long stage, long reads, long writes) {
		if (IrisBench.ENABLED) {
			IrisBench.inc(IrisBench.C_IRIS_SYNC_CALLS);
		}
		if ((reads | writes) == 0) return;
		if (stage == 0) throw new IllegalArgumentException("memory accesses require a pipeline stage");

		this.foldDirtyIntoGlobal();

		if (writes != 0) {
			long source = this.globalWriteStages | this.globalReaderStages | (reads != 0 ? this.globalAvailableStages : 0L);
			if (source != 0) {
				emitBarrier(source, this.globalWriteAccess, stage, reads | writes, IrisBench.C_BARRIER_GLOBAL);
			}
			this.globalWriteStages = stage;
			this.globalWriteAccess = writes;
			this.globalAvailableStages = 0L;
			this.globalVisibleStage = 0L;
			this.globalVisibleAccess = 0L;
			this.globalReaderStages = reads != 0 ? stage : 0L;
			this.globalReadersSyncedDst = 0L;
			return;
		}

		if (this.globalWriteStages != 0) {
			emitBarrier(this.globalWriteStages | this.globalAvailableStages, this.globalWriteAccess, stage, reads, IrisBench.C_BARRIER_GLOBAL);
			this.globalWriteStages = 0L;
			this.globalWriteAccess = 0L;
			this.globalAvailableStages = stage;
			this.globalVisibleStage = stage;
			this.globalVisibleAccess = reads;
			this.globalReaderStages |= stage;
			this.globalReadersSyncedDst = 0L;
			return;
		}

		if (this.globalAvailableStages != 0 && ((this.globalVisibleStage & stage) != stage || (reads & this.globalVisibleAccess) != reads)) {
			emitBarrier(this.globalAvailableStages, 0L, stage, reads, IrisBench.C_BARRIER_GLOBAL);
			if (stage == this.globalVisibleStage) {
				this.globalVisibleAccess |= reads;
			} else if (reads == this.globalVisibleAccess) {
				this.globalVisibleStage |= stage;
			} else {
				this.globalVisibleStage = stage;
				this.globalVisibleAccess = reads;
			}
		}
		this.globalReaderStages |= stage;
		this.globalReadersSyncedDst = 0L;
	}

	private static void emitBarrier(long srcStage, long srcAccess, long dstStage, long dstAccess, int categoryCounter) {
		if (IrisBench.ENABLED) {
			IrisBench.inc(IrisBench.C_IRIS_BARRIERS_EMITTED);
			IrisBench.inc(categoryCounter);
		}
		try (var stack = MemoryStack.stackPush()) {
			var memory = VkMemoryBarrier2.calloc(1, stack).sType$Default().srcStageMask(srcStage).srcAccessMask(srcAccess)
				.dstStageMask(dstStage).dstAccessMask(dstAccess);
			vkCmdPipelineBarrier2KHR(VulkanCommandBridge.commandBuffer(), VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(memory));
		}
	}

	private static final class ResourceTable {
		private final Long2IntOpenHashMap indexByHandle;
		private long[] handles;
		private long[] writeStages;
		private long[] writeAccess;
		private long[] availableStages;
		private long[] visibleStage;
		private long[] visibleAccess;
		private long[] readerStages;
		private long[] batchReadStages;
		private int[] lastReadEpoch;
		private int[] lastWriteEpoch;
		private boolean[] queued;
		private boolean[] retired;
		private int[] dirtyIndices;
		private int[] freeSlots;
		private int size;
		private int dirtyCount;
		private int freeCount;
		private int retiredCount;

		private ResourceTable(int initialCapacity) {
			this.indexByHandle = new Long2IntOpenHashMap(initialCapacity);
			this.indexByHandle.defaultReturnValue(-1);
			this.handles = new long[initialCapacity];
			this.writeStages = new long[initialCapacity];
			this.writeAccess = new long[initialCapacity];
			this.availableStages = new long[initialCapacity];
			this.visibleStage = new long[initialCapacity];
			this.visibleAccess = new long[initialCapacity];
			this.readerStages = new long[initialCapacity];
			this.batchReadStages = new long[initialCapacity];
			this.lastReadEpoch = new int[initialCapacity];
			this.lastWriteEpoch = new int[initialCapacity];
			this.queued = new boolean[initialCapacity];
			this.retired = new boolean[initialCapacity];
			this.dirtyIndices = new int[initialCapacity];
			this.freeSlots = new int[initialCapacity];
		}

		private int find(long handle) {
			return this.indexByHandle.get(handle);
		}

		private int getOrCreate(long handle) {
			int idx = this.indexByHandle.get(handle);
			if (idx >= 0) {
				this.retired[idx] = false;
				return idx;
			}
			if (this.freeCount > 0) {
				idx = this.freeSlots[--this.freeCount];
			} else {
				idx = this.size++;
				if (idx == this.handles.length) {
					this.grow();
				}
			}
			this.handles[idx] = handle;
			this.retired[idx] = false;
			this.indexByHandle.put(handle, idx);
			return idx;
		}

		private void markDirty(int slot) {
			if (!this.queued[slot]) {
				this.queued[slot] = true;
				this.dirtyIndices[this.dirtyCount++] = slot;
			}
		}

		private void clearSlot(int slot) {
			this.writeStages[slot] = 0L;
			this.writeAccess[slot] = 0L;
			this.availableStages[slot] = 0L;
			this.visibleStage[slot] = 0L;
			this.visibleAccess[slot] = 0L;
			this.readerStages[slot] = 0L;
			this.queued[slot] = false;
		}

		private void clearEpochs() {
			Arrays.fill(this.lastReadEpoch, 0, this.size, 0);
			Arrays.fill(this.lastWriteEpoch, 0, this.size, 0);
		}

		private void markRetired(long handle) {
			int idx = this.indexByHandle.get(handle);
			if (idx < 0) {
				return;
			}
			if (!this.queued[idx]) {
				this.indexByHandle.remove(handle);
				this.handles[idx] = 0L;
				this.freeSlots[this.freeCount++] = idx;
			} else if (!this.retired[idx]) {
				this.retired[idx] = true;
				this.retiredCount++;
			}
		}

		private void reclaimRetired() {
			if (this.retiredCount == 0) {
				return;
			}
			for (int slot = 0; slot < this.size && this.retiredCount > 0; slot++) {
				if (this.retired[slot] && !this.queued[slot]) {
					this.retired[slot] = false;
					this.retiredCount--;
					long h = this.handles[slot];
					if (h != 0L) {
						this.indexByHandle.remove(h);
						this.handles[slot] = 0L;
						this.freeSlots[this.freeCount++] = slot;
					}
				}
			}
		}

		private void grow() {
			int next = this.handles.length * 2;
			this.handles = Arrays.copyOf(this.handles, next);
			this.writeStages = Arrays.copyOf(this.writeStages, next);
			this.writeAccess = Arrays.copyOf(this.writeAccess, next);
			this.availableStages = Arrays.copyOf(this.availableStages, next);
			this.visibleStage = Arrays.copyOf(this.visibleStage, next);
			this.visibleAccess = Arrays.copyOf(this.visibleAccess, next);
			this.readerStages = Arrays.copyOf(this.readerStages, next);
			this.batchReadStages = Arrays.copyOf(this.batchReadStages, next);
			this.lastReadEpoch = Arrays.copyOf(this.lastReadEpoch, next);
			this.lastWriteEpoch = Arrays.copyOf(this.lastWriteEpoch, next);
			this.queued = Arrays.copyOf(this.queued, next);
			this.retired = Arrays.copyOf(this.retired, next);
			this.dirtyIndices = Arrays.copyOf(this.dirtyIndices, next);
			this.freeSlots = Arrays.copyOf(this.freeSlots, next);
		}
	}
}
