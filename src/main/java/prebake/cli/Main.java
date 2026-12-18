package prebake.cli;

import java.util.Arrays;
import java.util.List;

/**
 * Command-line entry point ({@code java -jar prebake.jar <command>}).
 *
 * <p>This class runs in a plain JVM with no Fabric classes available. Commands that need
 * Fabric Loader (baking) start a second JVM with the server install's libraries on its class path.
 */
public final class Main {
    private Main() {
    }

    public static void main(String[] args) {
        int status;

        try {
            status = run(Arrays.asList(args));
        } catch (UsageException e) {
            System.err.println("error: " + e.getMessage());
            System.err.println();
            printUsage();
            status = 2;
        } catch (Exception e) {
            System.err.println("error: " + e.getMessage());
            status = 1;
        }

        System.exit(status);
    }

    static int run(List<String> args) throws Exception {
        if (args.isEmpty() || List.of("help", "-h", "--help").contains(args.getFirst())) {
            printUsage();
            return 0;
        }

        return switch (args.getFirst()) {
            case "bake" -> BakeCommand.run(args.subList(1, args.size()));
            case "native" -> NativeCommand.run(args.subList(1, args.size()));
            case "profile" -> ProfileCommand.run(args.subList(1, args.size()));
            default -> throw new UsageException("unknown command '" + args.getFirst() + "'");
        };
    }

    static void printUsage() {
        System.out.println("""
                usage: prebake <command> [options]

                commands:
                  bake    Apply every class transformation of a Fabric server or client install ahead
                          of time (entrypoint patches, class tweakers, environment stripping and Mixin)
                          and write a launch setup that runs the game without Knot or runtime Mixin.
                  native  Compile a baked server (experimental) or client (more experimental) into a
                          native executable with GraalVM native-image. Needs a training run first:
                            PREBAKE_TRACE=1 JAVA=<graalvm>/bin/java <bake dir>/run-server.sh
                          (run-client.sh for a client). For a client, PREBAKE_TRACE=title instead
                          starts it hidden and closes it at the title screen; the build then
                          registers every class by name and compiles the mods' jars whole.
                  profile Show where a launch spent its time, from a Java Flight Recorder file: what the
                          game's main thread did over time, and the time of each phase (class loading,
                          the vanilla bootstrap, mods' entrypoints, textures, models...). Record one
                          with these JVM options, then quit the game once it has done what you measure:
                            -XX:FlightRecorderOptions=stackdepth=256
                            -XX:StartFlightRecording=filename=startup.jfr,settings=profile,jdk.CPUTimeSample#enabled=true
                          (JDK 25 or later; on older JDKs leave out ",jdk.CPUTimeSample#enabled=true").
                          The recording holds the JVM's command line and environment; the report only
                          method names.

                bake options:
                  --server-dir DIR   Fabric server install (made by the Fabric installer's 'server'
                                     command).
                  --client-dir DIR   Fabric client in the Minecraft launcher's layout (versions/,
                                     libraries/, assets/), e.g. ~/.minecraft after the Fabric
                                     installer's 'client' command. One of the two is required.
                  --version ID       Client version to bake, e.g. fabric-loader-0.20.1-26.4. Default:
                                     the only Fabric version in DIR/versions.
                  --username NAME    Player name for the client's offline launch (singleplayer only).
                                     Default: Player
                  --out DIR          Where to write the baked output. Default: DIR/prebake
                  --java PATH        Java executable for the bake. Default: the one running prebake.
                  --jvm-arg ARG      Extra argument for the bake JVM (repeatable), e.g. --jvm-arg -Xmx4G
                  --keep-going       Write output even if some classes failed to transform. The result
                                     is marked incomplete and the baked launcher refuses to start it.
                  --ignore-mixins LIST
                                     For mod developers: leave these mixins out of the bake, for Mixin
                                     to apply at launch. Mixin configs (examplemod.mixins.json) or
                                     mixin classes, separated by commas. The jars that hold them are
                                     not baked, so new builds of them need no new bake. Default: the
                                     prebake.ignoreMixins system property.

                native options:
                  --server-dir DIR        The baked server install. One of the two is required.
                  --client-dir DIR        The baked client, as for bake (with --version and --username
                                          if the bake had them). Writes run-native-client.sh.
                  --bake-dir DIR          The bake output. Default: DIR/prebake
                  --graalvm DIR           GraalVM to build with. Default: $GRAALVM_HOME, or the running JDK
                                          if it has native-image.
                  --native-image-arg ARG  Extra native-image argument (repeatable), e.g. -march=native

                profile options:
                  FILE              The recording (.jfr).
                  --until SECONDS   Only what happened in the first SECONDS after the JVM started.
                  --thread NAME     The thread to follow as the main thread. Default: the client's Render
                                    thread, or a server's main thread and Server thread.
                  --phase TEXT      Also list the methods inside the phases whose names contain TEXT.
                """);
    }
}
