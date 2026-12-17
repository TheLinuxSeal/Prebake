package prebake.agent;

import java.io.IOException;
import java.nio.file.Files;

import prebake.runtime.LiveMixins;

/**
 * The mixins to leave for the launch on this launch ({@link LiveMixins}): {@code -Dprebake.ignoreMixins}, or else what
 * the player last typed in Prebake's window, which the bake directory keeps. Fabric only. The list travels with the
 * launch's inputs as a system property, which the fingerprint and the bake read.
 */
final class IgnoredMixins {
    /** What the player typed in Prebake's window, in the bake directory. */
    static final String SAVED = "ignore-mixins.txt";

    private IgnoredMixins() {
    }

    /** Whether {@code -Dprebake.ignoreMixins} sets the list, in which case the window shows it but cannot change it. */
    static boolean setByProperty() {
        return System.getProperty(LiveMixins.PROPERTY) != null;
    }

    /** The list for this launch, in one form ({@link LiveMixins.Names#format}); empty for none. */
    static String current(AgentFiles files) {
        String value = System.getProperty(LiveMixins.PROPERTY);

        if (value == null) {
            try {
                value = files.read(SAVED);
            } catch (IOException e) {
                Log.warn("cannot read " + files.file(SAVED), e);
            }
        }

        return LiveMixins.Names.parse(value).format();
    }

    /** Keeps what the player typed for the next launches. */
    static void save(AgentFiles files, String list) throws IOException {
        if (list.isEmpty()) {
            Files.deleteIfExists(files.file(SAVED));
        } else {
            Files.createDirectories(files.dir);
            files.write(SAVED, list + "\n");
        }
    }

    /** The inputs with the list as their property, or without the property for an empty list. */
    static LaunchInputs apply(LaunchInputs in, String list) {
        return in.withProperty(LiveMixins.PROPERTY, list.isEmpty() ? null : list);
    }

    /** The list in the inputs, as {@link #apply} put it there. */
    static String of(LaunchInputs in) {
        return in.properties().getOrDefault(LiveMixins.PROPERTY, "");
    }
}
