package prebake.bench;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.mojang.blaze3d.platform.FramerateLimitTracker;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.gui.screens.TitleScreen;

/**
 * The benchmark, driven by one call per frame on the render thread.
 *
 * <ol>
 *   <li>Startup: marks when Fabric runs mod code, the first frame, and the first title screen (resource loading done).</li>
 *   <li>Join: copies the world {@code PREBAKE_BENCH_WORLD} to a scratch folder, opens the copy, and times it until
 *       the loading screen closes with the player in the world. A copy, so every run starts from the same saved state.</li>
 *   <li>Frames: records every frame time from then on, for {@code PREBAKE_BENCH_SETTLE} seconds ("loading": chunks are
 *       still being built) and then {@code PREBAKE_BENCH_MEASURE} seconds ("steady").</li>
 *   <li>Writes one JSON line to {@code results.jsonl} and the frame times to {@code frames/<run>.csv}, then quits.</li>
 * </ol>
 *
 * For the run it turns off pause-on-focus-loss, the AFK frame limit, and (unless {@code PREBAKE_BENCH_UNCAP=0}) the
 * frame limit and VSync, so the FPS numbers measure the game, not a cap. Options are restored before quitting.
 *
 * The player is left standing where the world was saved. Without {@code PREBAKE_BENCH_WORLD} this does nothing.
 */
public final class Bench {
    private static final Logger LOGGER = LoggerFactory.getLogger("Prebake Bench");
    /** Folder in saves/ for the copy; deleted and recreated each run. */
    static final String COPY = "prebake-bench-copy";
    private static final Settings SETTINGS = Settings.fromEnvironment();

    private enum State { STARTING, JOINING, MEASURING, DONE }

    private static State state = State.STARTING;
    private static long firstFrame = -1;
    private static long titleScreen = -1;
    private static long openNanos;
    private static long joinNanos;
    private static long lastFrameNanos;
    private static boolean settled;
    private static int throttledFrames;
    private static Boolean savedPauseOnLostFocus;
    private static Integer savedFramerateLimit;
    private static Boolean savedVsync;
    private static final FrameLog FRAMES = new FrameLog();
    private static Map<String, long[]> gcAtJoin;
    private static Map<String, long[]> gcAtSettle;

    private Bench() {
    }

    static void logSettings() {
        if (SETTINGS == null) return;
        LOGGER.info("Benchmark mode: will open a copy of saves/{}, then record {} s of loading and {} s of steady frames as '{}'",
                SETTINGS.world, SETTINGS.settleSeconds, SETTINGS.measureSeconds, label());
    }

    public static void onFrame(Minecraft minecraft) {
        if (SETTINGS == null || state == State.DONE) return;

        try {
            step(minecraft);
        } catch (Throwable t) {
            LOGGER.error("Benchmark failed", t);
            fail(minecraft, t.toString());
        }
    }

    private static void step(Minecraft minecraft) throws IOException {
        long now = System.nanoTime();

        switch (state) {
            case STARTING -> {
                if (firstFrame < 0) firstFrame = System.currentTimeMillis();

                if (minecraft.gui.screen() instanceof TitleScreen) {
                    titleScreen = System.currentTimeMillis();
                    openWorld(minecraft);
                }
            }
            case JOINING -> {
                keepActive(minecraft);

                if (minecraft.level != null && minecraft.player != null && minecraft.gui.screen() == null) {
                    joinNanos = now;
                    lastFrameNanos = now;
                    gcAtJoin = gcSnapshot();
                    state = State.MEASURING;
                    LOGGER.info(String.format(Locale.ROOT, "In the world after %.2f s; recording frames", seconds(joinNanos - openNanos)));
                }
            }
            case MEASURING -> {
                keepActive(minecraft);
                if (minecraft.getFramerateLimitTracker().getThrottleReason() != FramerateLimitTracker.FramerateThrottleReason.NONE) {
                    throttledFrames++;
                }

                FRAMES.add(now - joinNanos, now - lastFrameNanos);
                lastFrameNanos = now;
                long elapsed = now - joinNanos;

                if (!settled && elapsed >= SETTINGS.settleNanos()) {
                    gcAtSettle = gcSnapshot();
                    settled = true;
                }

                if (elapsed >= SETTINGS.settleNanos() + SETTINGS.measureNanos()) finish(minecraft);
            }
            case DONE -> {
            }
        }
    }

    private static void openWorld(Minecraft minecraft) throws IOException {
        Path saves = minecraft.getLevelSource().getBaseDir();
        Path template = saves.resolve(SETTINGS.world);

        if (!Files.isRegularFile(template.resolve("level.dat"))) {
            fail(minecraft, "no world in " + template + " (PREBAKE_BENCH_WORLD is the world's folder name in saves/)");
            return;
        }

        Path copy = saves.resolve(COPY);
        deleteTree(copy);
        copyTree(template, copy);

        // For the run only; stop() puts them back before the game saves its options.
        savedPauseOnLostFocus = minecraft.options.pauseOnLostFocus;
        minecraft.options.pauseOnLostFocus = false;

        if (SETTINGS.uncapFps) {
            savedFramerateLimit = minecraft.options.framerateLimit().get();
            savedVsync = minecraft.options.enableVsync().get();
            minecraft.options.framerateLimit().set(Options.UNLIMITED_FRAMERATE_CUTOFF);
            minecraft.options.enableVsync().set(false);
        }

        LOGGER.info("Opening a copy of saves/{}", SETTINGS.world);
        state = State.JOINING;
        openNanos = System.nanoTime();
        minecraft.createWorldOpenFlows().openWorld(COPY, () -> fail(minecraft, "Minecraft did not open the world (see the log)"));
    }

    /** Counts as input, so the game does not drop to 30 FPS after a minute without any ("Reduce FPS when AFK"). */
    private static void keepActive(Minecraft minecraft) {
        minecraft.getFramerateLimitTracker().onInputReceived();
    }

    private static void finish(Minecraft minecraft) throws IOException {
        long settle = SETTINGS.settleNanos();
        long end = settle + SETTINGS.measureNanos();
        Map<String, long[]> gcAtEnd = gcSnapshot();

        FrameLog.Window loading = FRAMES.window(0, settle);
        FrameLog.Window steady = FRAMES.window(settle, end);

        Json result = header(minecraft);
        result.put("world_join_s", seconds(joinNanos - openNanos));
        result.put("loading", window(loading, gcAtJoin, gcAtSettle));
        result.put("steady", window(steady, gcAtSettle, gcAtEnd));
        result.put("throttled_frames", throttledFrames);

        String run = runId();
        Path frames = SETTINGS.outDir.resolve("frames").resolve(run + ".csv");
        writeFrames(frames);
        result.put("frames_file", SETTINGS.outDir.relativize(frames).toString());
        appendResult(result);
        state = State.DONE;

        LOGGER.info(String.format(Locale.ROOT,
                "[%s] title screen %.2f s, world join %.2f s; steady: %.0f avg FPS, p50 %.0f, p98 %.0f, p99.5 %.0f (%d frames over 50 ms); results in %s",
                label(), (titleScreen - processStart()) / 1000.0, seconds(joinNanos - openNanos), steady.avgFps(),
                1000 / steady.percentileMs(50), 1000 / steady.percentileMs(98), 1000 / steady.percentileMs(99.5), steady.over50ms(),
                SETTINGS.outDir.resolve("results.jsonl")));
        if (throttledFrames > 0) {
            LOGGER.warn("{} frames were throttled by the game's FPS limiter (window minimized?); this run is not representative", throttledFrames);
        }

        stop(minecraft);
    }

    private static void fail(Minecraft minecraft, String message) {
        if (state == State.DONE) return;
        state = State.DONE;
        LOGGER.error("Benchmark failed: {}", message);

        try {
            Json result = header(minecraft);
            result.put("error", message);
            appendResult(result);
        } catch (Throwable t) {
            LOGGER.error("Cannot write the benchmark result", t);
        }

        stop(minecraft);
    }

    private static void stop(Minecraft minecraft) {
        if (savedPauseOnLostFocus != null) {
            minecraft.options.pauseOnLostFocus = savedPauseOnLostFocus;
            savedPauseOnLostFocus = null;
        }

        if (savedFramerateLimit != null) {
            minecraft.options.framerateLimit().set(savedFramerateLimit);
            minecraft.options.enableVsync().set(savedVsync);
            savedFramerateLimit = null;
        }

        if (SETTINGS.quit) minecraft.stop();
    }

    private static Json header(Minecraft minecraft) {
        Json json = new Json();
        long start = processStart();
        json.put("run", DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
        json.put("label", label());
        json.put("launcher", launcher());
        json.put("aot_cache", aotCache());
        json.put("minecraft", FabricLoader.getInstance().getModContainer("minecraft")
                .map(mod -> mod.getMetadata().getVersion().getFriendlyString()).orElse(null));
        json.put("java", System.getProperty("java.runtime.version"));
        json.put("max_heap_mb", Runtime.getRuntime().maxMemory() / (1024 * 1024));
        json.put("cpus", Runtime.getRuntime().availableProcessors());
        json.put("world", SETTINGS.world);
        json.put("render_distance", minecraft.options.renderDistance().get());
        json.put("simulation_distance", minecraft.options.simulationDistance().get());
        int framerateLimit = minecraft.options.framerateLimit().get();
        json.put("framerate_limit", framerateLimit >= Options.UNLIMITED_FRAMERATE_CUTOFF ? "unlimited" : framerateLimit);
        json.put("vsync", minecraft.options.enableVsync().get());
        json.put("graphics", String.valueOf(minecraft.options.graphicsPreset().get()));
        json.put("window", minecraft.getWindow().getWidth() + "x" + minecraft.getWindow().getHeight());
        json.put("settle_s", SETTINGS.settleSeconds);
        json.put("measure_s", SETTINGS.measureSeconds);

        Json startup = new Json();
        startup.put("pre_launch", since(start, Marks.preLaunch));
        startup.put("client_init", since(start, Marks.clientInit));
        startup.put("first_frame", since(start, firstFrame));
        startup.put("title_screen", since(start, titleScreen));
        json.put("startup_s", startup);
        return json;
    }

    private static Json window(FrameLog.Window window, Map<String, long[]> gcFrom, Map<String, long[]> gcTo) {
        Json json = new Json();
        json.put("frames", window.frames());
        json.put("avg_fps", window.avgFps());

        for (double p : new double[] {50, 90, 98, 99, 99.5}) {
            String name = "p" + (p == Math.rint(p) ? String.valueOf((int) p) : String.valueOf(p).replace('.', '_'));
            json.put(name + "_ms", window.percentileMs(p));
            json.put(name + "_fps", 1000 / window.percentileMs(p));
        }

        json.put("max_ms", window.maxMs());
        json.put("over_50ms", window.over50ms());

        Json gc = new Json();
        if (gcFrom != null && gcTo != null) {
            for (Map.Entry<String, long[]> entry : gcTo.entrySet()) {
                long[] before = gcFrom.getOrDefault(entry.getKey(), new long[2]);
                Json collector = new Json();
                collector.put("count", entry.getValue()[0] - before[0]);
                collector.put("ms", entry.getValue()[1] - before[1]);
                gc.put(entry.getKey(), collector);
            }
        }
        json.put("gc", gc);
        return json;
    }

    private static void writeFrames(Path file) throws IOException {
        Files.createDirectories(file.getParent());

        try (Writer out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            out.write("t_s,frame_ms\n");
            for (int i = 0; i < FRAMES.size(); i++) {
                out.write(String.format(Locale.ROOT, "%.6f,%.4f%n", FRAMES.end(i) / 1e9, FRAMES.duration(i) / 1e6));
            }
        }
    }

    private static void appendResult(Json result) throws IOException {
        Files.createDirectories(SETTINGS.outDir);
        Files.writeString(SETTINGS.outDir.resolve("results.jsonl"), result + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static String runId() {
        String time = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(Instant.now());
        return time + "-" + label().replaceAll("[^A-Za-z0-9+_-]", "_");
    }

    /** {@code PREBAKE_BENCH_LABEL}, or knot / baked / baked+aot from the launcher and JVM options. */
    static String label() {
        if (SETTINGS != null && SETTINGS.label != null) return SETTINGS.label;
        String base = switch (launcher()) {
            case "Knot" -> "knot";
            case "BakedLauncher" -> "baked";
            default -> launcher().toLowerCase(Locale.ROOT);
        };
        return aotCache() ? base + "+aot" : base;
    }

    private static String launcher() {
        try {
            return FabricLauncherBase.getLauncher().getClass().getSimpleName();
        } catch (Throwable t) {
            return "unknown";
        }
    }

    private static boolean aotCache() {
        return ManagementFactory.getRuntimeMXBean().getInputArguments().stream().anyMatch(arg -> arg.startsWith("-XX:AOTCache="));
    }

    /** When the process started (the JVM's own start is a little later), in wall-clock milliseconds. */
    private static long processStart() {
        return ProcessHandle.current().info().startInstant()
                .map(Instant::toEpochMilli)
                .orElseGet(() -> ManagementFactory.getRuntimeMXBean().getStartTime());
    }

    private static Double since(long start, long mark) {
        return mark < 0 ? null : (mark - start) / 1000.0;
    }

    private static double seconds(long nanos) {
        return nanos / 1e9;
    }

    /** Collection count and total milliseconds per garbage collector. */
    private static Map<String, long[]> gcSnapshot() {
        Map<String, long[]> result = new LinkedHashMap<>();
        for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
            result.put(bean.getName(), new long[] {bean.getCollectionCount(), bean.getCollectionTime()});
        }
        return result;
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;

        try (Stream<Path> paths = Files.walk(dir)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> paths = Files.walk(from)) {
            paths.forEach(path -> {
                Path relative = from.relativize(path);
                if (relative.toString().equals("session.lock")) return;
                Path target = to.resolve(relative.toString());

                try {
                    if (Files.isDirectory(path)) {
                        Files.createDirectories(target);
                    } else {
                        Files.copy(path, target, StandardCopyOption.COPY_ATTRIBUTES);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /** Benchmark settings from environment variables (or the matching prebake.bench.* system properties). */
    private record Settings(String world, double settleSeconds, double measureSeconds, String label, Path outDir, boolean quit,
            boolean uncapFps) {
        static Settings fromEnvironment() {
            String world = value("PREBAKE_BENCH_WORLD", "prebake.bench.world");
            if (world == null || world.isBlank()) return null;

            try {
                String out = value("PREBAKE_BENCH_OUT", "prebake.bench.out");
                Path gameDir = FabricLoader.getInstance().getGameDir();
                return new Settings(world,
                        number("PREBAKE_BENCH_SETTLE", "prebake.bench.settle", 20),
                        number("PREBAKE_BENCH_MEASURE", "prebake.bench.measure", 40),
                        value("PREBAKE_BENCH_LABEL", "prebake.bench.label"),
                        out == null ? gameDir.resolve("prebake-bench") : gameDir.resolve(out),
                        !"0".equals(value("PREBAKE_BENCH_QUIT", "prebake.bench.quit")),
                        !"0".equals(value("PREBAKE_BENCH_UNCAP", "prebake.bench.uncap")));
            } catch (NumberFormatException e) {
                LOGGER.error("Benchmark disabled: {}", e.getMessage());
                return null;
            }
        }

        long settleNanos() {
            return (long) (settleSeconds * 1e9);
        }

        long measureNanos() {
            return (long) (measureSeconds * 1e9);
        }

        private static String value(String env, String property) {
            String value = System.getenv(env);
            return value != null ? value : System.getProperty(property);
        }

        private static double number(String env, String property, double fallback) {
            String value = value(env, property);
            if (value == null || value.isBlank()) return fallback;
            double number = Double.parseDouble(value);
            if (!(number >= 0)) throw new NumberFormatException(env + " must be a number of seconds, not " + value);
            return number;
        }
    }
}
