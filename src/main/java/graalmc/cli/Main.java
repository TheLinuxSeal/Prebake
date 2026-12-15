package graalmc.cli;

import java.util.Arrays;
import java.util.List;

/**
 * Command-line entry point ({@code java -jar graalmc.jar <command>}).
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
            default -> throw new UsageException("unknown command '" + args.getFirst() + "'");
        };
    }

    static void printUsage() {
        System.out.println("""
                usage: graalmc <command> [options]

                commands:
                  bake    Apply every class transformation of a Fabric server or client install ahead
                          of time (entrypoint patches, class tweakers, environment stripping and Mixin)
                          and write a launch setup that runs the game without Knot or runtime Mixin.
                  native  Compile a baked server into a native executable with GraalVM native-image
                          (experimental). Needs a training run first:
                            GRAALMC_TRACE=1 JAVA=<graalvm>/bin/java <bake dir>/run-server.sh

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
                  --out DIR          Where to write the baked output. Default: DIR/graalmc
                  --java PATH        Java executable for the bake. Default: the one running graalmc.
                  --jvm-arg ARG      Extra argument for the bake JVM (repeatable), e.g. --jvm-arg -Xmx4G
                  --keep-going       Write output even if some classes failed to transform. The result
                                     is marked incomplete and the baked launcher refuses to start it.

                native options:
                  --server-dir DIR        The baked server install. Required.
                  --bake-dir DIR          The bake output. Default: DIR/graalmc
                  --graalvm DIR           GraalVM to build with. Default: $GRAALVM_HOME, or the running JDK
                                          if it has native-image.
                  --native-image-arg ARG  Extra native-image argument (repeatable), e.g. -march=native
                """);
    }
}
