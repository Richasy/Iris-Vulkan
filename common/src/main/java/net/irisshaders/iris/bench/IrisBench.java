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

	private IrisBench() {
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
				recordCount++;
				if (recordCount >= recordTargetFrames) {
					finishRecording();
				}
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
			Files.writeString(done, "ok " + count + "\n", StandardCharsets.UTF_8);
		} catch (IOException e) {
			Iris.logger.error("IrisBench failed writing {}", csv, e);
			writeDoneQuiet(done, "error: " + e);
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
