package prebake.baker;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/** What a bake produced and everything it noticed along the way. */
final class BakeResult {
    /** Classes whose runtime bytes differ from what is on disk, plus generated classes: the overlay jar. */
    final SortedMap<String, byte[]> overlay = new TreeMap<>();

    int scanned;
    int unchanged;
    int skippedUntransformable;
    /** Classes of jars that hold mixins left for the launch: they load unbaked. */
    int leftForLaunch;

    final SortedSet<String> fabricTransformed = new TreeSet<>();
    final SortedSet<String> mixinTransformed = new TreeSet<>();
    final SortedSet<String> generated = new TreeSet<>();
    /** Classes defined by mixin tooling while mixins were applied (e.g. MixinExtras' LocalRef implementations). */
    final SortedSet<String> definedDuringBake = new TreeSet<>();

    /** Mixin classes themselves; Mixin refuses to load them, and nothing at runtime should. */
    final SortedSet<String> mixinClasses = new TreeSet<>();
    /** Classes annotated as belonging entirely to the other side; Knot refuses to load them. */
    final SortedSet<String> environmentStripped = new TreeSet<>();
    /** Names found in a code source that Knot could not return bytes for (e.g. multi-release leftovers). */
    final SortedSet<String> unreadable = new TreeSet<>();

    /** Transformation failures. Any entry makes the bake incomplete. */
    final List<Failure> failures = new ArrayList<>();

    /**
     * Classes referenced from Mixin-transformed classes that exist nowhere: not in the game, mods, libraries,
     * loader or JDK, and Mixin cannot generate them. Mapped to the classes that reference them.
     */
    final SortedMap<String, SortedSet<String>> unresolvedReferences = new TreeMap<>();

    /** Mixin targets that are not on the class path (typically optional or other-side targets). */
    final SortedSet<String> missingMixinTargets = new TreeSet<>();

    boolean complete() {
        return failures.isEmpty();
    }

    void fail(String className, String stage, Throwable error) {
        failures.add(new Failure(className, stage, error));
    }

    List<Failure> failures() {
        return Collections.unmodifiableList(failures);
    }

    record Failure(String className, String stage, Throwable error) {
    }
}
