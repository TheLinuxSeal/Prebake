package loader_mixer.choice;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.stream.Stream;

import com.mojang.logging.LogUtils;
import cpw.mods.jarhandling.SecureJar;
import loader_mixer.choice.Setting.Mistake;
import net.neoforged.fml.ModLoadingIssue;
import net.neoforged.fml.loading.FMLLoader;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.fml.loading.moddiscovery.locators.JarInJarDependencyLocator;
import net.neoforged.fml.loading.moddiscovery.readers.JarModsDotTomlModFileReader;
import net.neoforged.neoforgespi.ILaunchContext;
import net.neoforged.neoforgespi.locating.IDiscoveryPipeline;
import net.neoforged.neoforgespi.locating.IModFile;
import net.neoforged.neoforgespi.locating.IModFileCandidateLocator;
import org.slf4j.Logger;

/**
 * Runs before NeoForge looks for mods, and takes the jars that are left out, so that NeoForge skips them. Also adds the mod inside this jar, since NeoForge does not look for mods in a jar with services like this one.
 */
public final class ChoiceLocator implements IModFileCandidateLocator {
    private static final Logger LOG = LogUtils.getLogger();

    @Override
    public int getPriority() {
        return HIGHEST_SYSTEM_PRIORITY + 1;
    }

    @Override
    public void findCandidates(ILaunchContext context, IDiscoveryPipeline pipeline) {
        try {
            long start = System.nanoTime();
            Choice choice = Choice.make(jars(context), Setting.read(FMLPaths.CONFIGDIR.get(), System.getProperties()));
            choice.files().forEach(context::addLocated);
            PlaceholderReader.leftOut = choice.mods();
            choice.message().forEach(line -> LOG.info("[loader-mixer] {}", line));
            LOG.info("[loader-mixer] looked for mods that are installed twice ({} ms); config/{} has the choice", (System.nanoTime() - start) / 1_000_000, Setting.FILE);
        } catch (Mistake e) {
            // Not as a problem for NeoForge's error screen: Connector then skips its setup, and Fabric mods crash first.
            throw new Error("Loader mixer: " + e.getMessage());
        } catch (IOException e) {
            pipeline.addIssue(ModLoadingIssue.error("Loader mixer: cannot read which build of a mod to use").withCause(e));
        }

        addOwnMod(pipeline);
    }

    private static List<Jar> jars(ILaunchContext context) throws IOException {
        String side = FMLLoader.getDist().isClient() ? "client" : "server";
        List<Path> files;

        try (Stream<Path> folder = Files.list(FMLPaths.MODSDIR.get())) {
            files = folder.filter(file -> file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar") && Files.isRegularFile(file))
                    .filter(file -> !context.isLocated(file)).sorted().toList();
        }

        return files.parallelStream().map(file -> {
            try {
                return Jar.read(file, side);
            } catch (IOException | RuntimeException e) { // NeoForge reports broken jars itself
                LOG.warn("[loader-mixer] cannot read {}, so there is no choice for its mods", file.getFileName(), e);
                return null;
            }
        }).filter(Objects::nonNull).toList();
    }

    private static void addOwnMod(IDiscoveryPipeline pipeline) {
        try {
            SecureJar jar = SecureJar.from(Path.of(ChoiceLocator.class.getProtectionDomain().getCodeSource().getLocation().toURI()));
            new JarInJarDependencyLocator().scanMods(List.of(IModFile.create(jar, JarModsDotTomlModFileReader::manifestParser)), pipeline);
        } catch (Exception e) {
            pipeline.addIssue(ModLoadingIssue.error("Loader mixer: cannot load its own mod").withCause(e));
        }
    }

    @Override
    public String toString() {
        return "loader mixer";
    }
}
