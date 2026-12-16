package prebake.agent;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import prebake.util.Json;

/**
 * NeoForge's JVM arguments in a launch that ForgeWrapper starts, as Prism Launcher does. ForgeWrapper reads them from
 * NeoForge's installer ({@code version.json}) and applies them inside the running JVM: it sets the {@code -D}
 * properties, makes the module path's jars modules, and opens and exports packages to them. So they are not on the
 * command line, and the agent's bake and relaunch, which start BootstrapLauncher directly, add them from here.
 */
final class ForgeWrapperArgs {
    /** The system property ForgeWrapper sets from the installer's {@code -DlibraryDirectory}, or else itself. */
    static final String LIBRARY_DIRECTORY = "libraryDirectory";

    private ForgeWrapperArgs() {
    }

    /**
     * The installer's JVM arguments as ForgeWrapper applied them in this JVM: its placeholders filled in as
     * ForgeWrapper does, and each {@code -D} property with the value it has now (ForgeWrapper adds its own jars to
     * {@code ignoreList}). The class path is the launch's own, so the installer's {@code -cp}, if any, is left out.
     *
     * @param gameArgs BootstrapLauncher's arguments, which ForgeWrapper also gets (with {@code --fml.*})
     */
    static List<String> of(List<String> gameArgs) throws IOException {
        String libraryDir = System.getProperty(LIBRARY_DIRECTORY);
        String neoForge = LaunchInputs.argument(gameArgs, "--fml.neoForgeVersion", null);
        String minecraft = LaunchInputs.argument(gameArgs, "--fml.mcVersion", null);

        if (libraryDir == null || neoForge == null || minecraft == null) {
            throw new IOException("NeoForge's module path is not on the command line, and this is no NeoForge launch "
                    + "through ForgeWrapper either (-D" + LIBRARY_DIRECTORY + ", --fml.neoForgeVersion and "
                    + "--fml.mcVersion are not all set): cannot repeat it");
        }

        Path installer = installer(Path.of(libraryDir), gameArgs, neoForge);
        String minecraftJar = System.getProperty("forgewrapper.minecraft", "minecraft-" + minecraft + "-client.jar");
        String versionName = Path.of(minecraftJar).getFileName().toString().replaceFirst("\\.[^.]*$", "");

        return of(readJvmArgs(installer), value -> value
                .replace("${classpath_separator}", File.pathSeparator)
                .replace("${library_directory}", libraryDir)
                .replace("${version_name}", versionName));
    }

    static List<String> of(List<String> installerArgs, UnaryOperator<String> placeholders) {
        List<String> args = new ArrayList<>();

        for (int i = 0; i < installerArgs.size(); i++) {
            String arg = placeholders.apply(installerArgs.get(i));

            if (arg.equals("-cp") || arg.equals("-classpath") || arg.equals("--class-path")) {
                i++;
                continue;
            }

            if (arg.startsWith("-D")) {
                int equals = arg.indexOf('=');
                String name = equals < 0 ? arg.substring(2) : arg.substring(2, equals);
                String now = System.getProperty(name);
                if (now != null) arg = "-D" + name + "=" + now;
            }

            args.add(arg);
        }

        return args;
    }

    /** The module path in {@code args}: the value of {@code -p} or {@code --module-path}, or "" if there is none. */
    static String modulePath(List<String> args) {
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if ((arg.equals("-p") || arg.equals("--module-path")) && i + 1 < args.size()) return args.get(i + 1);
            if (arg.startsWith("--module-path=")) return arg.substring("--module-path=".length());
        }

        return "";
    }

    /** Where ForgeWrapper takes the installer from: {@code -Dforgewrapper.installer}, else the library directory. */
    static Path installer(Path libraryDir, List<String> gameArgs, String neoForge) {
        String property = System.getProperty("forgewrapper.installer");
        if (property != null) return Path.of(property).toAbsolutePath();

        Path dir = libraryDir;
        for (String part : LaunchInputs.argument(gameArgs, "--fml.forgeGroup", "net.neoforged").split("\\.")) dir = dir.resolve(part);
        return dir.resolve("neoforge").resolve(neoForge).resolve("neoforge-" + neoForge + "-installer.jar");
    }

    /** The {@code arguments.jvm} strings of the installer's {@code version.json}. */
    static List<String> readJvmArgs(Path installer) throws IOException {
        if (!Files.isRegularFile(installer)) throw new IOException("no NeoForge installer at " + installer + ", where ForgeWrapper takes it from");

        Object version;

        try (ZipFile zip = new ZipFile(installer.toFile())) {
            ZipEntry entry = zip.getEntry("version.json");
            if (entry == null) throw new IOException("no version.json in " + installer);

            try (InputStream in = zip.getInputStream(entry)) {
                version = Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("cannot read version.json in " + installer, e);
        }

        List<String> args = new ArrayList<>();

        for (Object arg : Json.list(Json.get(version, "arguments"), "jvm")) {
            if (arg instanceof String string) args.add(string);
        }

        if (args.isEmpty()) throw new IOException("no JVM arguments in version.json of " + installer);
        return args;
    }
}
