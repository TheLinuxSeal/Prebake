package prebake.baker;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.impl.util.LoaderUtil;

import prebake.runtime.BakeManifest;
import prebake.runtime.MixinPlugins;
import prebake.runtime.LiveMixins;
import prebake.runtime.ModSet;
import prebake.util.BakeFiles;

/**
 * Main class of the bake JVM, which {@code prebake bake} starts with the same class path, game jar, JVM arguments
 * and working directory as a Fabric launch. Run it directly only if you set all of that up yourself.
 *
 * <pre>prebake.baker.BakerMain --out DIR --tool-jar JAR [--side server|client] [--launch-jvm-arg ARG]...
 *     [--default-java-opt ARG]... [--keep-going] [--no-run-script] -- [game args]</pre>
 *
 * <p>The launch JVM arguments, default Java options and game arguments are what a normal launch passes; the baked
 * run script passes them too.
 */
public final class BakerMain {
    private BakerMain() {
    }

    public static void main(String[] args) {
        int status;

        try {
            status = run(args);
        } catch (Throwable t) {
            System.err.println("[prebake] bake failed:");
            t.printStackTrace();
            status = 1;
        }

        System.out.flush();
        // Mods' preLaunch hooks and the server bundler may leave non-daemon threads behind.
        System.exit(status);
    }

    static int run(String[] args) throws IOException {
        Path out = null;
        Path toolJar = null;
        boolean keepGoing = false;
        boolean runScript = true;
        EnvType side = EnvType.SERVER;
        List<String> launchJvmArgs = new ArrayList<>();
        List<String> defaultJavaOpts = new ArrayList<>();
        String[] gameArgs = new String[0];

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--out" -> out = Path.of(args[++i]).toAbsolutePath().normalize();
                case "--tool-jar" -> toolJar = LoaderUtil.normalizeExistingPath(Path.of(args[++i]));
                case "--keep-going" -> keepGoing = true;
                case "--no-run-script" -> runScript = false; // the agent starts the baked game itself
                case "--side" -> side = EnvType.valueOf(args[++i].toUpperCase(Locale.ROOT));
                case "--launch-jvm-arg" -> launchJvmArgs.add(args[++i]);
                case "--default-java-opt" -> defaultJavaOpts.add(args[++i]);
                case "--" -> {
                    gameArgs = Arrays.copyOfRange(args, i + 1, args.length);
                    i = args.length;
                }
                default -> throw new IllegalArgumentException("unknown argument " + args[i]);
            }
        }

        if (out == null || toolJar == null) throw new IllegalArgumentException("--out and --tool-jar are required");

        if (!DefinedClassRecorder.installed()) {
            System.out.println("[prebake] warning: started without -javaagent:prebake.jar=bake; classes that mixin tooling "
                    + "defines while applying mixins will be reported as unresolved instead of baked");
        }

        long start = System.nanoTime();

        LiveMixins.Names liveMixins = LiveMixins.Names.parse(System.getProperty(LiveMixins.PROPERTY));
        if (!liveMixins.isEmpty()) {
            LiveMixins.startBake(liveMixins);
            System.out.println("[prebake] leaving for the launch (-D" + LiveMixins.PROPERTY + "): " + liveMixins.format());
        }

        System.out.println("[prebake] initializing Fabric Loader (mods' preLaunch entrypoints run now)");
        KnotSession session = KnotSession.start(side, gameArgs);
        Set<Path> liveJars = liveMixins.isEmpty() ? Set.of() : LiveMixins.liveJars();

        if (!liveMixins.isEmpty()) {
            for (String unmatched : LiveMixins.unmatched()) {
                System.out.println("[prebake] warning: no mod has " + unmatched + " (-D" + LiveMixins.PROPERTY + ")");
            }

            System.out.println("[prebake] not baking the classes of " + liveJars.size() + " jars with mixins left for the launch: "
                    + liveJars.stream().map(jar -> jar.getFileName().toString()).toList());
        }

        int javaFeature = Runtime.version().feature();
        ClassUniverse universe = ClassUniverse.scan(session.codeSources(), javaFeature);
        System.out.printf("[prebake] %,d classes in %d code sources%n", universe.classes().size(), session.codeSources().size());

        Baker baker = new Baker(session, universe, Baker.resourceExists(ClassLoader.getSystemClassLoader()), DefinedClassRecorder::get,
                liveJars);
        BakeResult result = baker.bake();

        List<Path> loaderClassPath = loaderClassPath(toolJar, session.codeSources());
        SortedSet<String> shadowed = new TreeSet<>(ClassUniverse.scan(loaderClassPath, javaFeature).classes().keySet());
        shadowed.retainAll(universe.classes().keySet());
        Set<String> signedSplitPackages = UnsignedCopies.splitPackages(loaderClassPath, universe.classes().keySet());
        List<MixinPlugins.Config> mixinConfigs = session.mixinConfigs();
        List<String> liveConfigs = liveConfigs(liveMixins, mixinConfigs);
        SortedSet<String> pluginApplyHooks = PluginHooks.withApplyWork(mixinConfigs, name -> {
            try {
                return session.rawBytes(name);
            } catch (IOException e) {
                return null;
            }
        });

        BakeManifest manifest = new BakeManifest(result.complete(), side.name().toLowerCase(Locale.ROOT), ModSet.of(session.mods()));
        long durationMillis = (System.nanoTime() - start) / 1_000_000;

        BakeOutput.Inputs inputs = new BakeOutput.Inputs(
                out,
                Path.of("").toAbsolutePath(),
                Path.of(System.getProperty("java.home"), "bin", "java"),
                toolJar,
                loaderClassPath,
                session.codeSources(),
                session.inputGameJars(),
                manifest,
                universe.duplicates(),
                shadowed,
                signedSplitPackages,
                mixinConfigs,
                pluginApplyHooks,
                liveMixins,
                liveConfigs,
                List.copyOf(launchJvmArgs),
                List.copyOf(defaultJavaOpts),
                List.of(gameArgs),
                runScript,
                durationMillis);

        boolean runnable = result.complete() || keepGoing;
        BakeOutput.write(inputs, result, runnable);

        System.out.printf("[prebake] %,d classes scanned in %.1f s: %,d changed by Fabric, %,d by Mixin, %,d generated; overlay has %,d classes%n",
                result.scanned, durationMillis / 1000.0, result.fabricTransformed.size(), result.mixinTransformed.size(),
                result.generated.size() + result.definedDuringBake.size(), result.overlay.size());

        if (!signedSplitPackages.isEmpty()) {
            System.out.printf("[prebake] warning: %d packages are split between signed loader libraries and the game "
                    + "class path; loading them will fail (see %s)%n", signedSplitPackages.size(), BakeOutput.REPORT);
        }

        if (!result.unresolvedReferences.isEmpty()) {
            System.out.printf("[prebake] warning: %d classes referenced from Mixin output exist nowhere (see %s)%n",
                    result.unresolvedReferences.size(), BakeOutput.REPORT);
        }

        if (!result.complete()) {
            System.out.printf("[prebake] %d classes failed to transform, first: [%s] %s: %s%n",
                    result.failures().size(), result.failures().getFirst().stage(), result.failures().getFirst().className(),
                    result.failures().getFirst().error());
            System.out.println(runnable
                    ? "[prebake] output written but marked incomplete (--keep-going)"
                    : "[prebake] no runnable output written; see " + out.resolve(BakeOutput.REPORT));
            return runnable ? 0 : 1;
        }

        System.out.printf("[prebake] done. Start the baked %s with %s%n", manifest.side(), out.resolve(BakeFiles.runScript(manifest.side())));
        return 0;
    }

    /**
     * The configs Mixin gets at launch, in its order: those with live pairs, which the bake dropped, and the listed
     * ones (which may have none, if all their targets were already in live jars).
     */
    static List<String> liveConfigs(LiveMixins.Names liveMixins, List<MixinPlugins.Config> mixinConfigs) {
        if (liveMixins.isEmpty()) return List.of();

        Set<String> live = LiveMixins.configsWithLivePairs();
        return mixinConfigs.stream().map(MixinPlugins.Config::name)
                .filter(name -> live.contains(name) || liveMixins.configs().contains(name))
                .toList();
    }

    /**
     * This JVM's class path minus prebake.jar and Knot's code sources: Fabric Loader and its libraries. (A client's
     * launch class path also holds the game's libraries, which Knot takes over as code sources.)
     */
    private static List<Path> loaderClassPath(Path toolJar, List<Path> codeSources) {
        List<Path> result = new ArrayList<>();
        Set<Path> knot = new HashSet<>();

        for (Path source : codeSources) {
            knot.add(Files.exists(source) ? LoaderUtil.normalizeExistingPath(source) : source);
        }

        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
            Path path = Path.of(entry);
            if (!Files.exists(path)) continue;

            path = LoaderUtil.normalizeExistingPath(path);
            if (!path.equals(toolJar) && !knot.contains(path)) result.add(path);
        }

        return result;
    }
}
