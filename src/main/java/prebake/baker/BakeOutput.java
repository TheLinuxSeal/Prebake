package prebake.baker;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;

import prebake.agent.Training;
import prebake.runtime.BakeManifest;
import prebake.runtime.ClassPathSubstitutes;
import prebake.runtime.LiveMixins;
import prebake.runtime.MixinPlugins;
import prebake.util.ArgFiles;
import prebake.util.BakeFiles;

/**
 * Writes the bake output directory:
 * <ul>
 *   <li>{@code overlay.jar}: every class whose final bytes differ from the copy on disk, plus generated classes;</li>
 *   <li>{@code unsigned/}: unsigned copies of the signed jars among Knot's code sources (see
 *       {@link UnsignedCopies}), listed in {@code classpath-substitutes.properties};</li>
 *   <li>{@code server.args} / {@code client.args}: a Java argument file with the flat class path (overlay first,
 *       then Knot's code sources in Knot's order, then Fabric Loader and its libraries) and the launcher's JVM
 *       arguments;</li>
 *   <li>{@code run-server.sh} / {@code run-client.sh}: starts the baked game, optionally recording or using a JDK
 *       AOT cache;</li>
 *   <li>{@code mixin-plugins.txt}: the Mixin configs and their plugins, which the baked launcher sets up again
 *       (see {@link MixinPlugins});</li>
 *   <li>{@code bake.properties}: what was baked, checked by the baked launcher at startup;</li>
 *   <li>{@code bake-report.txt}: counts, failures and warnings.</li>
 * </ul>
 */
final class BakeOutput {
    static final String OVERLAY_JAR = "overlay.jar";
    static final String REPORT = "bake-report.txt";

    /** Fixed entry time so identical input gives a byte-identical overlay. */
    private static final FileTime ENTRY_TIME = FileTime.fromMillis(315532800000L + 86400000L * 31); // 1980-02-01

    private BakeOutput() {
    }

    record Inputs(
            Path outDir,
            Path workDir,
            Path javaExecutable,
            Path toolJar,
            List<Path> loaderClassPath,
            List<Path> codeSources,
            List<Path> inputGameJars,
            BakeManifest manifest,
            Map<String, List<Path>> duplicates,
            SortedSet<String> shadowedLoaderClasses,
            Set<String> signedSplitPackages,
            List<MixinPlugins.Config> mixinConfigs,
            SortedSet<String> pluginApplyHooks,
            LiveMixins.Names liveMixins,
            List<String> liveConfigs,
            List<String> launchJvmArgs,
            List<String> defaultJavaOpts,
            List<String> gameArgs,
            boolean runScript,
            long durationMillis) {

        String side() {
            return manifest.side();
        }

        boolean client() {
            return BakeFiles.CLIENT.equals(side());
        }
    }

    /** Writes the report, and the runnable output if {@code runnable}. */
    static void write(Inputs in, BakeResult result, boolean runnable) throws IOException {
        Files.createDirectories(in.outDir());
        Files.writeString(in.outDir().resolve(REPORT), report(in, result), StandardCharsets.UTF_8);

        if (!runnable) return;

        Path overlay = in.outDir().resolve(OVERLAY_JAR);
        writeOverlay(overlay, result);

        deleteRecursively(in.outDir().resolve(UnsignedCopies.DIR));
        Map<Path, Path> substitutes = UnsignedCopies.write(in.outDir(), in.codeSources());
        ClassPathSubstitutes.write(in.outDir(), substitutes);

        Files.writeString(in.outDir().resolve(BakeFiles.argsFile(in.side())), ArgFiles.format(jvmArgs(in, overlay, substitutes)), StandardCharsets.UTF_8);
        // Class data caches made for the previous bake do not match the new class path; launches make new ones.
        for (String file : BakeFiles.cacheFiles(in.side())) BakeFiles.deleteIfExists(in.outDir().resolve(file));
        if (in.runScript()) writeRunScript(in);
        MixinPlugins.write(in.outDir(), in.mixinConfigs());
        LiveMixins.write(in.outDir(), in.liveMixins(), in.liveConfigs(), gameSources(overlay, in.codeSources(), substitutes));
        in.manifest().write(in.outDir());
    }

    /** The class path entries of the game, as on the baked class path: the overlay and Knot's code sources. */
    static List<Path> gameSources(Path overlay, List<Path> codeSources, Map<Path, Path> substitutes) {
        List<Path> result = new ArrayList<>();
        result.add(overlay);
        codeSources.forEach(source -> result.add(substitutes.getOrDefault(source, source)));
        return result;
    }

    static List<String> jvmArgs(Inputs in, Path overlay, Map<Path, Path> substitutes) {
        Set<Path> classPath = new LinkedHashSet<>();
        classPath.add(overlay);
        in.codeSources().forEach(source -> classPath.add(substitutes.getOrDefault(source, source)));
        classPath.addAll(in.loaderClassPath());
        classPath.add(in.toolJar());

        List<String> args = new ArrayList<>(in.launchJvmArgs());
        // Lets BakedLauncher answer FabricLauncher.isClassLoaded via ClassLoader.findLoadedClass.
        args.add("--add-opens=java.base/java.lang=ALL-UNNAMED");
        // The jar Fabric started from, not the remapped one: Fabric then reuses its cached remapped jar, which is
        // already on the class path (for obfuscated versions; for 26.1+ the two are the same).
        args.add("-Dfabric.gameJarPath=" + in.inputGameJars().getFirst());
        // Keep Fabric's library classifier from mistaking the overlay (which holds patched game classes) or
        // prebake.jar for game libraries.
        args.add("-Dfabric.systemLibraries=" + overlay + File.pathSeparator + in.toolJar());
        args.add("-Dprebake.bakeDir=" + in.outDir());
        // Mixins left for the launch: the agent hands the game's classes to Mixin as they load (LiveMixins).
        if (!in.liveMixins().isEmpty()) args.add("-javaagent:" + in.toolJar() + "=" + LiveMixins.AGENT_ARGUMENT);
        args.add("-cp");
        args.add(String.join(File.pathSeparator, classPath.stream().map(Path::toString).toList()));
        return args;
    }

    private static void writeOverlay(Path target, BakeResult result) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Created-By", "prebake bake");

        Path temp = target.resolveSibling(target.getFileName() + ".tmp");

        try (OutputStream file = Files.newOutputStream(temp);
             JarOutputStream jar = new JarOutputStream(file)) {
            ZipEntry manifestEntry = entry(JarFile.MANIFEST_NAME);
            jar.putNextEntry(manifestEntry);
            manifest.write(jar);
            jar.closeEntry();

            // TreeMap order: deterministic.
            for (Map.Entry<String, byte[]> cls : result.overlay.entrySet()) {
                jar.putNextEntry(entry(cls.getKey().replace('.', '/') + ".class"));
                jar.write(cls.getValue());
                jar.closeEntry();
            }
        }

        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) return;

        try (var paths = Files.walk(path)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }

    private static ZipEntry entry(String name) {
        ZipEntry entry = new ZipEntry(name);
        entry.setLastModifiedTime(ENTRY_TIME);
        return entry;
    }

    private static void writeRunScript(Inputs in) throws IOException {
        String runScript = BakeFiles.runScript(in.side());
        List<String> lines = new ArrayList<>();
        lines.add("#!/usr/bin/env bash");
        lines.add("# Generated by prebake bake. Starts the baked " + in.side() + ": no Knot class loader, no runtime Mixin.");
        lines.add("#");

        if (in.client()) {
            lines.add("#   ./" + runScript + " [extra game args]     start, e.g. with --quickPlaySingleplayer \"New World\"");
            lines.add("#                                         Offline launch as " + gameArg(in, "--username")
                    + ": singleplayer works, online servers do not.");
        } else {
            lines.add("#   ./" + runScript + " [game args]           start (game args default to \"" + String.join(" ", in.gameArgs()) + "\")");
        }

        lines.add("#   PREBAKE_AOT=off|record|use ./" + runScript);
        lines.add("#                                         the JDK AOT cache (JDK 25+). By default (auto) the first launch");
        lines.add("#                                         after a bake, or after a change of JDK or JAVA_OPTS, records it,");
        lines.add("#                                         written when the game exits; later launches start faster with it.");

        lines.add("#   PREBAKE_TRACE=1 JAVA=<graalvm>/bin/java ./" + runScript);
        lines.add("#                                         training run for prebake native: GraalVM's tracing agent");
        lines.add("#                                         records reflection, resource and JNI use (merged per run),");
        lines.add("#                                         and Prebake the classes that mods generate" + (in.client() ? " (experimental" : ""));
        if (in.client()) {
            lines.add("#                                         for clients)");
            lines.add("#   PREBAKE_TRACE=title JAVA=<graalvm>/bin/java ./" + runScript);
            lines.add("#                                         the same up to the title screen (more experimental): the");
            lines.add("#                                         game starts hidden and closes itself, and prebake native");
            lines.add("#                                         adds what a world needs (type show and Enter to see it)");
        }

        lines.add("#   JAVA=/path/to/java JAVA_OPTS=\"-Xmx4G\" ./" + runScript);
        if (!in.defaultJavaOpts().isEmpty()) {
            lines.add("#                                         JAVA_OPTS replaces the launcher's default JVM options");
        }

        lines.add("#");
        lines.add("# Re-run prebake bake after changing mods, Fabric Loader or Minecraft; the launcher refuses stale output.");
        lines.add("set -euo pipefail");
        lines.add("");
        lines.add("bake_dir=" + shellQuote(in.outDir().toString()));
        lines.add("cd " + shellQuote(in.workDir().toString()));
        lines.add("");
        lines.add("java=${JAVA:-" + shellQuote(in.javaExecutable().toString()) + "}");

        if (in.defaultJavaOpts().isEmpty()) {
            lines.add("read -ra java_opts <<<\"${JAVA_OPTS:-}\"");
        } else {
            lines.add("if [ -n \"${JAVA_OPTS+x}\" ]; then read -ra java_opts <<<\"$JAVA_OPTS\"; else java_opts=("
                    + quoteAll(in.defaultJavaOpts()) + "); fi");
        }

        lines.add("");
        lines.add("# JDK AOT cache. auto: use the cache if it was recorded with this JDK and these options (a new bake deletes");
        lines.add("# it), else record one in this launch.");
        lines.add("aot_cache=$bake_dir/" + BakeFiles.aotCache(in.side()));
        lines.add("aot_mode=${PREBAKE_AOT:-auto}");

        lines.add("# Tracing runs for prebake native need not record a cache, and may use another JDK.");
        lines.add("[ \"${PREBAKE_TRACE:-0}\" = 0 ] || [ \"$aot_mode\" != auto ] || aot_mode=off");

        if (!in.liveMixins().isEmpty()) {
            lines.add("# This bake leaves mixins for the launch (-D" + LiveMixins.PROPERTY + "), which an agent applies as classes load;");
            lines.add("# a cache would hold classes from before their mixins changed.");
            lines.add("[ \"$aot_mode\" != auto ] || aot_mode=off");
        }

        lines.add("aot_key() { # what a recorded cache depends on besides the bake: the JDK and the JVM options");
        lines.add("  local real");
        lines.add("  real=$(command -v \"$java\" || printf %s \"$java\")");
        lines.add("  real=$(realpath \"$real\" 2>/dev/null || printf %s \"$real\")");
        lines.add("  printf '%s\\n' \"java $real\" \"release $(cksum 2>/dev/null <\"${real%/bin/java}/release\" || true)\" \\");
        lines.add("    \"options ${java_opts[*]-}\" \"linking ${PREBAKE_AOT_LINKING:-0}\"");
        lines.add("}");
        lines.add("if [ \"$aot_mode\" = auto ]; then");
        lines.add("  if [ -s \"$aot_cache\" ] && [ \"$(cat \"$aot_cache.stamp\" 2>/dev/null || true)\" = \"$(aot_key)\" ]; then aot_mode=use; else aot_mode=record; fi");
        lines.add("fi");
        lines.add("# -XX:-AOTClassLinking: OpenJDK 25.0.5 crashed (SIGSEGV in AOTClassLinker::write_to_archive) while");
        lines.add("# writing this cache with class linking on. Set PREBAKE_AOT_LINKING=1 to try it on your JDK.");
        lines.add("aot_args=()");
        lines.add("[ \"${PREBAKE_AOT_LINKING:-0}\" = 1 ] || aot_args=(-XX:-AOTClassLinking)");
        lines.add("case $aot_mode in");
        lines.add("  off) aot_args=() ;;");
        lines.add("  use) aot_args+=(\"-XX:AOTCache=$aot_cache\") ;;");
        lines.add("  record) rm -f \"$aot_cache\" \"$aot_cache.stamp\" \"$aot_cache.tmp\"; aot_args+=(\"-XX:AOTCacheOutput=$aot_cache.tmp\") ;;");
        lines.add("  *) echo \"PREBAKE_AOT must be auto, off, record or use\" >&2; exit 2 ;;");
        lines.add("esac");
        lines.add("");

        lines.add("case ${PREBAKE_TRACE:-0} in");
        lines.add("  0) ;;");
        lines.add("  " + (in.client() ? "1|title" : "1") + ") aot_args+=(\"-agentlib:native-image-agent=config-merge-dir=$bake_dir/"
                + BakeFiles.AGENT_CONFIG_DIR + "\"");
        lines.add("    " + shellQuote("-javaagent:" + in.toolJar() + "=native-training") + ") ;;");
        lines.add("  *) echo \"PREBAKE_TRACE must be " + (in.client() ? "0, 1 or title" : "0 or 1") + "\" >&2; exit 2 ;;");
        lines.add("esac");

        if (in.client()) {
            lines.add("if [ \"${PREBAKE_TRACE:-0}\" = title ]; then");
            lines.add("  # Prebake's hidden start, as before a player's first launch: the game closes itself once it shows the title");
            lines.add("  # screen. OpenAL plays to no device, so the title music does not play from nowhere.");
            lines.add("  aot_args+=(-D" + Training.PROPERTY + "=true)");
            lines.add("  export ALSOFT_DRIVERS=null");
            lines.add("fi");
        }

        lines.add("");

        if (!in.client()) {
            lines.add("if [ \"$#\" -eq 0 ]; then set -- " + quoteAll(in.gameArgs()) + "; fi");
            lines.add("");
        }

        lines.add("launch=(\"$java\" ${java_opts[@]+\"${java_opts[@]}\"} ${aot_args[@]+\"${aot_args[@]}\"} \"@$bake_dir/"
                + BakeFiles.argsFile(in.side()) + "\" "
                + (in.client() ? "prebake.runtime.BakedClientMain " + quoteAll(in.gameArgs()) : "prebake.runtime.BakedServerMain")
                + " \"$@\")");
        lines.add("[ \"$aot_mode\" = record ] || exec \"${launch[@]}\"");
        lines.add("");
        lines.add("# Recording: the JVM writes the cache when the game exits. Run the game as a child, so the cache can be put in");
        lines.add("# place and stamped afterwards. Ctrl+C reaches the game as usual; the script waits for it to finish.");
        lines.add("echo \"[prebake] Recording a JDK AOT cache in this launch. The JDK writes it when the " + in.side()
                + " exits, which takes a little longer; later launches start faster with it.\" >&2");
        lines.add("trap : INT");
        lines.add("status=0");
        lines.add("\"${launch[@]}\" || status=$?");
        lines.add("trap - INT");
        lines.add("if [ -s \"$aot_cache.tmp\" ]; then");
        lines.add("  mv -f \"$aot_cache.tmp\" \"$aot_cache\"");
        lines.add("  aot_key >\"$aot_cache.stamp\"");
        lines.add("else");
        lines.add("  echo \"[prebake] No AOT cache was written (see the JVM's messages above); the next launch tries again.\" >&2");
        lines.add("fi");
        lines.add("exit \"$status\"");

        Path target = in.outDir().resolve(runScript);
        Files.writeString(target, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);

        try {
            Files.setPosixFilePermissions(target, EnumSet.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
                    PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_EXECUTE,
                    PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_EXECUTE));
        } catch (UnsupportedOperationException e) {
            // Not a POSIX file system; the script is still usable through bash.
        }
    }

    /** The value after {@code option} in the game arguments, or "?". */
    private static String gameArg(Inputs in, String option) {
        int index = in.gameArgs().indexOf(option);
        return index >= 0 && index + 1 < in.gameArgs().size() ? in.gameArgs().get(index + 1) : "?";
    }

    private static String quoteAll(List<String> values) {
        return String.join(" ", values.stream().map(BakeFiles::shellQuote).toList());
    }

    static String shellQuote(String value) {
        return BakeFiles.shellQuote(value);
    }

    static String report(Inputs in, BakeResult result) {
        StringWriter text = new StringWriter();
        PrintWriter out = new PrintWriter(text);

        out.println("Prebake bake report");
        out.println("===================");
        out.println();
        out.printf("status:   %s%n", result.complete() ? "complete" : "INCOMPLETE (" + result.failures().size() + " failures)");
        out.printf("side:     %s%n", in.manifest().side());
        out.printf("duration: %.1f s%n", in.durationMillis() / 1000.0);
        out.printf("mods:     %d%n", in.manifest().mods().size());
        in.manifest().mods().forEach((id, version) -> out.printf("  %s %s%n", id, version));
        out.println();

        out.printf("classes scanned:                      %,d%n", result.scanned);
        out.printf("  unchanged:                          %,d%n", result.unchanged);
        out.printf("  changed by Fabric transforms:       %,d%n", result.fabricTransformed.size());
        out.printf("  changed by Mixin:                   %,d%n", result.mixinTransformed.size());
        out.printf("  never transformed by Knot (log4j):  %,d%n", result.skippedUntransformable);
        if (!in.liveMixins().isEmpty()) out.printf("  in jars with mixins left for launch: %,d%n", result.leftForLaunch);
        out.printf("  mixin classes (not loadable):       %,d%n", result.mixinClasses.size());
        out.printf("  other-side only (stripped):         %,d%n", result.environmentStripped.size());
        out.printf("  unreadable:                         %,d%n", result.unreadable.size());
        out.printf("generated by Mixin:                   %,d%n", result.generated.size());
        out.printf("defined during the bake:              %,d%n", result.definedDuringBake.size());
        out.printf("overlay entries:                      %,d%n", result.overlay.size());
        out.println();

        if (!in.liveMixins().isEmpty()) {
            out.printf("mixins left for the launch (-D%s): %s%n", LiveMixins.PROPERTY, in.liveMixins().format());
            out.printf("  Mixin gets these configs at launch: %s%n", in.liveConfigs().isEmpty() ? "none" : String.join(", ", in.liveConfigs()));
            out.println();
        }

        section(out, "Failures", result.failures().isEmpty() ? List.of() : result.failures().stream().map(failure -> {
            StringWriter trace = new StringWriter();
            failure.error().printStackTrace(new PrintWriter(trace));
            return "[" + failure.stage() + "] " + failure.className() + "\n" + trace.toString().indent(4).stripTrailing();
        }).toList());

        section(out, "Unresolved references from Mixin-transformed classes (missing at runtime unless guarded)",
                result.unresolvedReferences.entrySet().stream()
                        .map(e -> e.getKey() + "  <-  " + String.join(", ", e.getValue()))
                        .toList());

        section(out, "Mixin targets not on the class path (usually optional or other-side targets)",
                List.copyOf(result.missingMixinTargets));

        section(out, "Game classes that also exist in Fabric Loader's libraries (the flat class path loads the game's copy)",
                List.copyOf(in.shadowedLoaderClasses()));

        section(out, "Packages split between a signed loader library and the game class path (the JVM rejects these)",
                List.copyOf(in.signedSplitPackages()));

        section(out, "Mixin config plugins, set up again at launch (onLoad, getRefMapperConfig, acceptTargets, getMixins)",
                in.mixinConfigs().stream()
                        .filter(config -> config.pluginClass() != null)
                        .map(config -> config.name() + "  ->  " + config.pluginClass())
                        .toList());

        section(out, "Mixin plugin hooks that do work while mixins are applied, which happens only at bake time (not repeated at launch)",
                List.copyOf(in.pluginApplyHooks()));

        section(out, "Classes in more than one of Knot's code sources (first wins, as in Knot)",
                in.duplicates().entrySet().stream()
                        .map(e -> e.getKey() + "  " + e.getValue())
                        .toList());

        section(out, "Generated by Mixin", List.copyOf(result.generated));
        section(out, "Defined by mixin tooling during the bake", List.copyOf(result.definedDuringBake));
        section(out, "Knot code sources (lookup order)", in.codeSources().stream().map(Path::toString).toList());

        out.flush();
        return text.toString();
    }

    private static final int SECTION_LIMIT = 200;

    private static void section(PrintWriter out, String title, List<String> lines) {
        out.printf("%s: %d%n", title, lines.size());

        for (int i = 0; i < Math.min(lines.size(), SECTION_LIMIT); i++) {
            out.println("  " + lines.get(i));
        }

        if (lines.size() > SECTION_LIMIT) out.printf("  ... and %d more%n", lines.size() - SECTION_LIMIT);

        out.println();
    }
}
