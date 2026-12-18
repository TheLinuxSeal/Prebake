import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import prebake.cli.ClientInstall;
import prebake.util.ArgFiles;

/**
 * LaunchArgs <game dir> <version id> <out dir>, run with prebake.jar on the class path: writes the client's launch as
 * two argument files, jvm.args (JVM arguments and class path) and game.args (main class and game arguments), for an
 * offline player named Player.
 */
public class LaunchArgs {
    public static void main(String[] args) throws Exception {
        ClientInstall client = ClientInstall.open(Path.of(args[0]), args[1], "Player");
        client.warnings().forEach(w -> System.err.println("warning: " + w));
        List<String> jvm = new ArrayList<>(client.jvmArgs());
        jvm.add("-cp");
        jvm.add(String.join(File.pathSeparator, client.libraries().stream().map(Path::toString).toList()));
        List<String> game = new ArrayList<>();
        game.add(client.mainClass());
        game.addAll(client.gameArgs());
        Path out = Path.of(args[2]);
        Files.writeString(out.resolve("jvm.args"), ArgFiles.format(jvm));
        Files.writeString(out.resolve("game.args"), ArgFiles.format(game));
        System.out.println("main class " + client.mainClass() + ", " + client.libraries().size() + " libraries");
    }
}
