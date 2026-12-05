package net.irisshaders.iris.bench;

import com.mojang.blaze3d.systems.RenderSystem;
import net.irisshaders.iris.Iris;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

/**
 * Opt-in, zero-overhead benchmark telemetry harness enabled only when IRIS_BENCH_DIR is set.
 */
public final class IrisBench {
	private static final Path BENCH_DIR = resolveBenchDir();
	public static final boolean ENABLED = BENCH_DIR != null;

	private static boolean metaWritten;
	private static boolean autoConfirmedMissingContent;
	private static long lastFrameStartNs;
	private static long currentFrameStartNs;
	private static long currentLevelStartNs;
	private static long lastLevelDurationNs;
	private static long lastPollNs;

	private static String activeRecordTag;
	private static int recordTargetFrames;
	private static int recordCount;
	private static long[] recIntervalNs;
	private static long[] recRenderCpuNs;
	private static long[] recWorldRenderNs;

	public static final int T_BEGIN_LEVEL = 0;
	public static final int T_SHADOWS = 1;
	public static final int T_DEFERRED = 2;
	public static final int T_HAND_PREP = 3;
	public static final int T_COMPOSITE_FINAL = 4;
	public static final int T_COLOR_SPACE = 5;
	public static final int T_SUBMIT = 6;
	public static final int T_AWAIT_SUBMIT = 7;
	public static final int T_WORLD_BEFORE_DRAW = 8;
	public static final int T_SHADER_APPLY = 9;
	public static final int T_SHADER_BINDINGS = 10;
	public static final int T_COMPOSITE_DRAW = 11;
	public static final int T_COMPUTE_DISPATCH = 12;
	public static final int T_MIPMAPS = 13;
	public static final int T_SHADOW_SETUP = 14;
	public static final int T_SHADOW_PREPARE_CHUNKS = 15;
	public static final int T_SHADOW_TERRAIN_DRAW = 16;
	public static final int T_SHADOW_ENTITIES = 17;
	public static final int T_SHADOW_POST = 18;
	public static final int T_SHADOW_PREPARE_PASS = 19;
	public static final int T_SHADOW_ENT_EXTRACT = 20;
	public static final int T_SHADOW_ENT_SUBMIT = 21;
	public static final int T_SHADOW_BE_EXTRACT = 22;
	public static final int T_SHADOW_BE_SUBMIT = 23;
	public static final int T_SHADOW_FEAT_PREP = 24;
	public static final int T_SHADOW_FEAT_DRAW = 25;
	public static final int T_SHADOW_FEAT_SORT = 26;
	public static final int T_SHADOW_FEAT_MODEL = 27;
	public static final int T_SHADOW_FEAT_ITEM = 28;
	public static final int T_SHADOW_FEAT_BLOCK = 29;
	public static final int T_SHADOW_FEAT_OTHER = 30;
	public static final int T_SHADOW_FEAT_UPLOAD = 31;
	public static final int T_MAIN_FEAT_PREP = 32;
	public static final int T_MAIN_FEAT_SORT = 33;
	public static final int T_MAIN_FEAT_BUILD = 34;
	public static final int T_MAIN_FEAT_UPLOAD = 35;
	private static final String[] TIMER_NAMES = {
		"begin_level", "shadows", "deferred", "hand_prep", "composite_final", "color_space",
		"submit", "await_submit", "world_before_draw", "shader_apply", "shader_bindings",
		"composite_draw", "compute_dispatch", "mipmaps",
		"shadow_setup", "shadow_prepare_chunks", "shadow_terrain_draw",
		"shadow_entities", "shadow_post", "shadow_prepare_pass",
		"shadow_ent_extract", "shadow_ent_submit", "shadow_be_extract",
		"shadow_be_submit", "shadow_feat_prep", "shadow_feat_draw",
		"shadow_feat_sort", "shadow_feat_model", "shadow_feat_item",
		"shadow_feat_block", "shadow_feat_other", "shadow_feat_upload",
		"main_feat_prep", "main_feat_sort", "main_feat_build", "main_feat_upload"
	};

	public static final int C_WORLD_DRAWS = 0;
	public static final int C_WORLD_SET_PIPELINE = 1;
	public static final int C_WORLD_SET_ATTACHMENTS = 2;
	public static final int C_WORLD_CREATE_PASS = 3;
	public static final int C_ADAPTED_DRAWS = 4;
	public static final int C_VK_BIND_PIPELINE = 5;
	public static final int C_VK_BIND_ZERO_VB = 6;
	public static final int C_VK_BIND_SET0 = 7;
	public static final int C_VK_UPDATE_SET0 = 8;
	public static final int C_VK_PUSH_DESCRIPTORS = 9;
	public static final int C_VK_PUSH_UNIFORMS = 10;
	public static final int C_VK_PUSH_CONSTANTS = 11;
	public static final int C_IRIS_SYNC_CALLS = 12;
	public static final int C_IRIS_BARRIERS_EMITTED = 13;
	public static final int C_RP_MEMORY_BARRIERS = 14;
	public static final int C_RP_WRITE_TO_BUFFER = 15;
	public static final int C_RP_COPY_TO_BUFFER = 16;
	public static final int C_RP_WRITE_TO_TEXTURE = 17;
	public static final int C_RP_COPY_TEX_TO_TEX = 18;
	public static final int C_RP_CLEARS = 19;
	public static final int C_RP_CREATE_RENDER_PASS = 20;
	public static final int C_RP_SUBMIT = 21;
	public static final int C_COMPOSITE_DRAWS = 22;
	public static final int C_COMPUTE_DISPATCHES = 23;
	public static final int C_COLOR_MIPMAPS = 24;
	public static final int C_DEPTH_MIPMAPS = 25;
	public static final int C_BARRIER_GLOBAL = 26;
	public static final int C_BARRIER_COMPOSITE = 27;
	public static final int C_BARRIER_COMPUTE = 28;
	public static final int C_BARRIER_TRANSFER = 29;
	public static final int C_SHADOW_ENTITIES_COUNT = 30;
	public static final int C_SHADOW_BE_COUNT = 31;
	public static final int C_SHADOW_FEAT_GROUPS = 32;
	public static final int C_SHADOW_FEAT_SUBMITS = 33;
	public static final int C_MAIN_FEAT_GROUPS = 34;
	public static final int C_MAIN_FEAT_SUBMITS = 35;
	public static final int C_STAGED_VB_CREATES = 36;
	public static final int C_STAGED_VB_DRAWS = 37;
	private static final String[] COUNTER_NAMES = {
		"world_draws", "world_set_pipeline", "world_set_attachments", "world_create_pass", "adapted_draws",
		"vk_bind_pipeline", "vk_bind_zero_vb", "vk_bind_set0", "vk_update_set0", "vk_push_descriptors",
		"vk_push_uniforms", "vk_push_constants", "iris_sync_calls", "iris_barriers_emitted",
		"rp_memory_barriers", "rp_write_to_buffer", "rp_copy_to_buffer", "rp_write_to_texture",
		"rp_copy_tex_to_tex", "rp_clears", "rp_create_render_pass", "rp_submit",
		"composite_draws", "compute_dispatches", "color_mipmaps", "depth_mipmaps",
		"barriers_global", "barriers_composite", "barriers_compute", "barriers_transfer",
		"shadow_entities_count", "shadow_be_count",
		"shadow_feat_groups", "shadow_feat_submits", "main_feat_groups", "main_feat_submits",
		"staged_vb_creates", "staged_vb_draws"
	};

	private static final long[] frameTimers = new long[TIMER_NAMES.length];
	private static final long[] totalTimers = new long[TIMER_NAMES.length];
	private static final long[] frameCounters = new long[COUNTER_NAMES.length];
	private static final long[] totalCounters = new long[COUNTER_NAMES.length];
	private static int profileFrames;

	private IrisBench() {
	}

	public static boolean isRecording() {
		return ENABLED && activeRecordTag != null;
	}

	public static void addTime(int timer, long durationNs) {
		if (ENABLED && activeRecordTag != null) {
			frameTimers[timer] += durationNs;
		}
	}

	public static void inc(int counter) {
		if (ENABLED && activeRecordTag != null) {
			frameCounters[counter]++;
		}
	}

	public static void addCount(int counter, long amount) {
		if (ENABLED && activeRecordTag != null) {
			frameCounters[counter] += amount;
		}
	}

	private static Path resolveBenchDir() {
		String dir = System.getenv("IRIS_BENCH_DIR");
		if (dir == null || dir.isBlank()) {
			return null;
		}
		try {
			Path path = Path.of(dir);
			Files.createDirectories(path);
			return path;
		} catch (Exception e) {
			Iris.logger.error("Failed to initialize IRIS_BENCH_DIR={}", dir, e);
			return null;
		}
	}

	public static void onFrameStart() {
		if (!ENABLED) {
			return;
		}
		long now = System.nanoTime();
		currentFrameStartNs = now;
		lastLevelDurationNs = 0L;
	}

	public static void onLevelStart() {
		if (!ENABLED) {
			return;
		}
		currentLevelStartNs = System.nanoTime();
	}

	public static void onLevelEnd() {
		if (!ENABLED) {
			return;
		}
		if (currentLevelStartNs != 0L) {
			lastLevelDurationNs = System.nanoTime() - currentLevelStartNs;
			currentLevelStartNs = 0L;
		}
	}

	public static void onFrameEnd(Minecraft mc) {
		if (!ENABLED) {
			return;
		}
		long now = System.nanoTime();
		long intervalNs = lastFrameStartNs == 0L ? 0L : (currentFrameStartNs - lastFrameStartNs);
		long renderCpuNs = now - currentFrameStartNs;
		lastFrameStartNs = currentFrameStartNs;

		if (!metaWritten && RenderSystem.getDevice() != null) {
			writeMeta();
		}

		if (activeRecordTag != null) {
			if (intervalNs > 0L) {
				recIntervalNs[recordCount] = intervalNs;
				recRenderCpuNs[recordCount] = renderCpuNs;
				recWorldRenderNs[recordCount] = lastLevelDurationNs;
				for (int i = 0; i < frameTimers.length; i++) {
					totalTimers[i] += frameTimers[i];
				}
				for (int i = 0; i < frameCounters.length; i++) {
					totalCounters[i] += frameCounters[i];
				}
				profileFrames++;
				recordCount++;
			}
			java.util.Arrays.fill(frameTimers, 0L);
			java.util.Arrays.fill(frameCounters, 0L);
			if (recordCount >= recordTargetFrames) {
				finishRecording();
			}
			return;
		}

		if (now - lastPollNs >= 150_000_000L) {
			lastPollNs = now;
			maybeAutoConfirmShowcaseWarning(mc);
			pollCommand(mc);
		}
	}

	private static void maybeAutoConfirmShowcaseWarning(Minecraft mc) {
		if (autoConfirmedMissingContent || mc == null || mc.gui == null) {
			return;
		}
		Screen screen = mc.gui.screen();
		if (screen == null || screen.getTitle() == null) {
			return;
		}
		String title = screen.getTitle().getString();
		if (!title.contains("Missing content detected") && !title.contains("缺失内容")) {
			return;
		}
		for (var child : screen.children()) {
			if (child instanceof Button button && button.getMessage() != null) {
				String label = button.getMessage().getString();
				if (label.contains("我知道我在做什么") || label.contains("I know what I'm doing") || label.contains("Proceed")) {
					autoConfirmedMissingContent = true;
					Iris.logger.info("IrisBench auto-confirming isolated test world warning screen: '{}' -> '{}'", title, label);
					button.onPress(null);
					return;
				}
			}
		}
	}

	private static void writeMeta() {
		metaWritten = true;
		try {
			var info = RenderSystem.getDevice().getDeviceInfo();
			String shader = Iris.getIrisConfig() != null ? Iris.getIrisConfig().getShaderPackName().orElse("none") : "unknown";
			String json = String.format(Locale.ROOT,
				"{\"backend\":\"%s\",\"gpu\":\"%s\",\"driver\":\"%s\",\"shader\":\"%s\",\"pid\":%d}%n",
				escape(info.backendName()), escape(info.name()), escape(info.driverInfo()),
				escape(shader), ProcessHandle.current().pid());
			Files.writeString(BENCH_DIR.resolve("meta.json"), json, StandardCharsets.UTF_8);
		} catch (Exception e) {
			Iris.logger.warn("IrisBench failed to write meta.json", e);
		}
	}

	public static void recordEvent(String event, String detail, long durationNs) {
		if (!ENABLED) {
			return;
		}
		try {
			String backend = RenderSystem.getDevice() != null ? RenderSystem.getDevice().getDeviceInfo().backendName() : "unknown";
			String shader = Iris.getIrisConfig() != null ? Iris.getIrisConfig().getShaderPackName().orElse("none") : "unknown";
			String line = String.format(Locale.ROOT,
				"{\"ts_ms\":%d,\"event\":\"%s\",\"detail\":\"%s\",\"duration_ms\":%.3f,\"backend\":\"%s\",\"shader\":\"%s\"}%n",
				System.currentTimeMillis(), escape(event), escape(detail), durationNs / 1_000_000.0,
				escape(backend), escape(shader));
			Files.writeString(BENCH_DIR.resolve("events.jsonl"), line, StandardCharsets.UTF_8,
				StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		} catch (Exception e) {
			Iris.logger.warn("IrisBench failed to record event {}", event, e);
		}
	}

	private static void pollCommand(Minecraft mc) {
		Path cmdPath = BENCH_DIR.resolve("cmd.txt");
		if (!Files.exists(cmdPath)) {
			return;
		}
		String content;
		try {
			content = Files.readString(cmdPath, StandardCharsets.UTF_8).trim();
			Files.deleteIfExists(cmdPath);
		} catch (IOException e) {
			return;
		}
		if (content.isEmpty()) {
			return;
		}
		String[] parts = content.split("\\s+");
		String op = parts[0].toUpperCase(Locale.ROOT);
		try {
			switch (op) {
				case "RECORD" -> {
					String tag = parts[1];
					int frames = Integer.parseInt(parts[2]);
					activeRecordTag = tag;
					recordTargetFrames = Math.max(1, frames);
					recordCount = 0;
					recIntervalNs = new long[recordTargetFrames];
					recRenderCpuNs = new long[recordTargetFrames];
					recWorldRenderNs = new long[recordTargetFrames];
					java.util.Arrays.fill(frameTimers, 0L);
					java.util.Arrays.fill(totalTimers, 0L);
					java.util.Arrays.fill(frameCounters, 0L);
					java.util.Arrays.fill(totalCounters, 0L);
					profileFrames = 0;
				}
				case "SCREENSHOT" -> {
					String name = parts[1];
					Path outFile = BENCH_DIR.resolve(name);
					Path doneFile = BENCH_DIR.resolve(name + ".done");
					Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget(), image -> {
						try (image) {
							image.writeToFile(outFile);
							Files.writeString(doneFile, "ok\n", StandardCharsets.UTF_8);
						} catch (Exception e) {
							Iris.logger.error("IrisBench screenshot failed: {}", name, e);
							writeDoneQuiet(doneFile, "error: " + e);
						}
					});
				}
				case "RELOAD" -> {
					String tag = parts.length > 1 ? parts[1] : "reload";
					Path doneFile = BENCH_DIR.resolve(tag + ".done");
					long t0 = System.nanoTime();
					try {
						Iris.reload();
						long elapsed = System.nanoTime() - t0;
						recordEvent("bench_reload", tag, elapsed);
						Files.writeString(doneFile, String.format(Locale.ROOT, "ok %.3f%n", elapsed / 1_000_000.0), StandardCharsets.UTF_8);
					} catch (Exception e) {
						Iris.logger.error("IrisBench reload failed", e);
						writeDoneQuiet(doneFile, "error: " + e);
					}
				}
				default -> Iris.logger.warn("IrisBench unknown command: {}", content);
			}
		} catch (Exception e) {
			Iris.logger.error("IrisBench failed handling command: {}", content, e);
		}
	}

	private static void finishRecording() {
		String tag = activeRecordTag;
		int count = recordCount;
		long[] intervals = recIntervalNs;
		long[] cpus = recRenderCpuNs;
		long[] worlds = recWorldRenderNs;
		activeRecordTag = null;
		recIntervalNs = null;
		recRenderCpuNs = null;
		recWorldRenderNs = null;

		Path csv = BENCH_DIR.resolve(tag + "_frames.csv");
		Path done = BENCH_DIR.resolve(tag + ".done");
		try (BufferedWriter w = Files.newBufferedWriter(csv, StandardCharsets.UTF_8)) {
			w.write("frame,interval_ns,render_cpu_ns,world_render_ns\n");
			for (int i = 0; i < count; i++) {
				w.write(i + "," + intervals[i] + "," + cpus[i] + "," + worlds[i] + "\n");
			}
			writeProfileSummary(tag, profileFrames);
			Files.writeString(done, "ok " + count + "\n", StandardCharsets.UTF_8);
		} catch (IOException e) {
			Iris.logger.error("IrisBench failed writing {}", csv, e);
			writeDoneQuiet(done, "error: " + e);
		}
	}

	private static void writeProfileSummary(String tag, int frames) {
		if (frames <= 0) {
			return;
		}
		Path out = BENCH_DIR.resolve(tag + "_profile.json");
		StringBuilder sb = new StringBuilder(2048);
		sb.append("{\n  \"frames\": ").append(frames).append(",\n  \"timers_avg_us\": {\n");
		for (int i = 0; i < TIMER_NAMES.length; i++) {
			double avgUs = (totalTimers[i] / (double) frames) / 1_000.0;
			sb.append("    \"").append(TIMER_NAMES[i]).append("\": ")
				.append(String.format(Locale.ROOT, "%.2f", avgUs))
				.append(i + 1 < TIMER_NAMES.length ? ",\n" : "\n");
		}
		sb.append("  },\n  \"counters_avg_per_frame\": {\n");
		for (int i = 0; i < COUNTER_NAMES.length; i++) {
			double avg = totalCounters[i] / (double) frames;
			sb.append("    \"").append(COUNTER_NAMES[i]).append("\": ")
				.append(String.format(Locale.ROOT, "%.2f", avg))
				.append(i + 1 < COUNTER_NAMES.length ? ",\n" : "\n");
		}
		sb.append("  }\n}\n");
		try {
			Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
		} catch (IOException e) {
			Iris.logger.warn("IrisBench failed writing {}", out, e);
		}
	}

	private static void writeDoneQuiet(Path path, String msg) {
		try {
			Files.writeString(path, msg + "\n", StandardCharsets.UTF_8);
		} catch (IOException ignored) {
		}
	}

	private static String escape(String s) {
		if (s == null) {
			return "";
		}
		return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ");
	}
}
