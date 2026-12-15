package prebake.baker;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;

import prebake.agent.BakeRecord;

/**
 * Main class of the background bake that the agent starts when a game exits ({@code prebake.agent.BackgroundBake}).
 * Takes {@link BakerMain}'s arguments, bakes, and records the result for the agent: the fingerprint of the launch
 * the bake was made from if it succeeded, or that it failed.
 */
public final class AgentBakeMain {
    private AgentBakeMain() {
    }

    public static void main(String[] args) {
        Path out = Path.of(value(args, "--out")).toAbsolutePath().normalize();
        int status = 1;
        String fingerprint = null;

        try {
            System.out.println("[prebake] background bake started at " + Instant.now());
            // As of the start: if mods change while baking, the next launch sees a difference and bakes again.
            fingerprint = BakeRecord.fingerprint(out);
            status = BakerMain.run(args);
        } catch (Throwable t) {
            System.out.println("[prebake] bake failed:");
            t.printStackTrace(System.out);
        }

        try {
            if (fingerprint != null) {
                if (status == 0) {
                    BakeRecord.succeeded(out, fingerprint);
                    System.out.println("[prebake] the next launch starts the baked game");
                } else {
                    BakeRecord.failed(out, fingerprint);
                    System.out.println("[prebake] bake failed; the agent tries again when mods change");
                }
            }
        } catch (IOException e) {
            System.out.println("[prebake] cannot record the bake result: " + e);
            status = 1;
        } finally {
            BakeRecord.releaseLock(out);
        }

        System.out.flush();
        // Mods' preLaunch hooks may leave non-daemon threads behind.
        System.exit(status);
    }

    private static String value(String[] args, String option) {
        for (int i = 0; i + 1 < args.length && !args[i].equals("--"); i++) {
            if (args[i].equals(option)) return args[i + 1];
        }

        throw new IllegalArgumentException(option + " is required");
    }
}
