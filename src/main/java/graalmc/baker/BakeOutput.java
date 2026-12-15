package graalmc.baker;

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

import graalmc.runtime.BakeManifest;
import graalmc.runtime.ClassPathSubstitutes;
import graalmc.runtime.MixinPlugins;
import graalmc.util.ArgFiles;
import graalmc.util.BakeFiles;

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
            List<String> launchJvmArgs,
            List<String> defaultJavaOpts,
            List<String> gameArgs,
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
        writeRunScript(in);
        MixinPlugins.write(in.outDir(), in.mixinConfigs());
        in.manifest().write(in.outDir());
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
        // graalmc.jar for game libraries.
        args.add("-Dfabric.systemLibraries=" + overlay + File.pathSeparator + in.toolJar());
        args.add("-Dgraalmc.bakeDir=" + in.outDir());
        args.add("-cp");
        args.add(String.join(File.pathSeparator, classPath.stream().map(Path::toString).toList()));
        return args;
    }

    private static void writeOverlay(Path target, BakeResult result) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Created-By", "graalmc bake");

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
        lines.add("# Generated by graalmc bake. Starts the baked " + in.side() + ": no Knot class loader, no runtime Mixin.");
        lines.add("#");

        if (in.client()) {
            lines.add("#   ./" + runScript + " [extra game args]     start, e.g. with --quickPlaySingleplayer \"New World\"");
            lines.add("#                                         Offline launch as " + gameArg(in, "--username")
                    + ": singleplayer works, online servers do not.");
        } else {
            lines.add("#   ./" + runScript + " [game args]           start (game args default to \"" + String.join(" ", in.gameArgs()) + "\")");
        }

        lines.add("#   GRAALMC_AOT=record ./" + runScript + "    training run; the JDK writes an AOT cache on exit (JDK 25+)");
        lines.add("#   GRAALMC_AOT=use ./" + runScript + "       start with that cache");

        if (!in.client()) {
            lines.add("#   GRAALMC_TRACE=1 JAVA=<graalvm>/bin/java ./" + runScript);
            lines.add("#                                         training run for graalmc native: GraalVM's tracing agent");
            lines.add("#                                         records reflection, resource and JNI use (merged per run)");
        }

        lines.add("#   JAVA=/path/to/java JAVA_OPTS=\"-Xmx4G\" ./" + runScript);
        if (!in.defaultJavaOpts().isEmpty()) {
            lines.add("#                                         JAVA_OPTS replaces the launcher's default JVM options");
        }

        lines.add("#");
        lines.add("# Re-run graalmc bake after changing mods, Fabric Loader or Minecraft; the launcher refuses stale output.");
        lines.add("set -euo pipefail");
        lines.add("");
        lines.add("bake_dir=" + shellQuote(in.outDir().toString()));
        lines.add("cd " + shellQuote(in.workDir().toString()));
        lines.add("");
        lines.add("# -XX:-AOTClassLinking: OpenJDK 25.0.5 crashed (SIGSEGV in AOTClassLinker::write_to_archive) while");
        lines.add("# writing this cache with class linking on. Set GRAALMC_AOT_LINKING=1 to try it on your JDK.");
        lines.add("aot_args=()");
        lines.add("[ \"${GRAALMC_AOT_LINKING:-0}\" = 1 ] || aot_args=(-XX:-AOTClassLinking)");
        lines.add("case \"${GRAALMC_AOT:-off}\" in");
        lines.add("  off) aot_args=() ;;");
        lines.add("  record) aot_args+=(\"-XX:AOTCacheOutput=$bake_dir/" + BakeFiles.aotCache(in.side()) + "\") ;;");
        lines.add("  use) aot_args+=(\"-XX:AOTCache=$bake_dir/" + BakeFiles.aotCache(in.side()) + "\") ;;");
        lines.add("  *) echo \"GRAALMC_AOT must be off, record or use\" >&2; exit 2 ;;");
        lines.add("esac");
        lines.add("");

        if (!in.client()) {
            lines.add("if [ \"${GRAALMC_TRACE:-0}\" = 1 ]; then");
            lines.add("  aot_args+=(\"-agentlib:native-image-agent=config-merge-dir=$bake_dir/" + BakeFiles.AGENT_CONFIG_DIR + "\")");
            lines.add("fi");
            lines.add("");
            lines.add("if [ \"$#\" -eq 0 ]; then set -- " + quoteAll(in.gameArgs()) + "; fi");
            lines.add("");
        }

        if (in.defaultJavaOpts().isEmpty()) {
            lines.add("read -ra java_opts <<<\"${JAVA_OPTS:-}\"");
        } else {
            lines.add("if [ -n \"${JAVA_OPTS+x}\" ]; then read -ra java_opts <<<\"$JAVA_OPTS\"; else java_opts=("
                    + quoteAll(in.defaultJavaOpts()) + "); fi");
        }

        lines.add("");
        lines.add("exec \"${JAVA:-" + in.javaExecutable() + "}\" ${java_opts[@]+\"${java_opts[@]}\"} ${aot_args[@]+\"${aot_args[@]}\"} \"@$bake_dir/"
                + BakeFiles.argsFile(in.side()) + "\" "
                + (in.client() ? "graalmc.runtime.BakedClientMain " + quoteAll(in.gameArgs()) : "graalmc.runtime.BakedServerMain")
                + " \"$@\"");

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

        out.println("GraalMC bake report");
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
        out.printf("  mixin classes (not loadable):       %,d%n", result.mixinClasses.size());
        out.printf("  other-side only (stripped):         %,d%n", result.environmentStripped.size());
        out.printf("  unreadable:                         %,d%n", result.unreadable.size());
        out.printf("generated by Mixin:                   %,d%n", result.generated.size());
        out.printf("defined during the bake:              %,d%n", result.definedDuringBake.size());
        out.printf("overlay entries:                      %,d%n", result.overlay.size());
        out.println();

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
