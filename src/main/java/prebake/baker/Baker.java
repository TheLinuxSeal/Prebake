package prebake.baker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Predicate;

import org.spongepowered.asm.mixin.transformer.throwables.IllegalClassLoadError;

import net.fabricmc.loader.impl.util.LoaderUtil;

import prebake.baker.KnotSession.EnvironmentStrippedException;

/**
 * Runs every class Knot can load through Knot's own transformation pipeline and keeps the ones that change.
 */
final class Baker {
    private static final int PROGRESS_EVERY = 5_000;

    private final KnotSession session;
    private final ClassUniverse universe;
    /** Whether a class exists outside Knot's code sources: JDK, Fabric Loader and its libraries. */
    private final Predicate<String> availableOutsideUniverse;
    /** Bytes of classes that were defined in this JVM during the bake without coming from a jar, or null. */
    private final Function<String, byte[]> definedDuringBake;
    /** Jars whose classes load unbaked, with the mixins left for the launch ({@code LiveMixins}); normalized. */
    private final Set<Path> liveJars;

    Baker(KnotSession session, ClassUniverse universe, Predicate<String> availableOutsideUniverse,
            Function<String, byte[]> definedDuringBake, Set<Path> liveJars) {
        this.session = session;
        this.universe = universe;
        this.availableOutsideUniverse = availableOutsideUniverse;
        this.definedDuringBake = definedDuringBake;
        this.liveJars = liveJars;
    }

    BakeResult bake() {
        BakeResult result = new BakeResult();
        int total = universe.classes().size();

        for (String name : universe.classes().keySet()) {
            bakeClass(name, result);

            if (++result.scanned % PROGRESS_EVERY == 0) {
                System.out.printf("[prebake] %,d / %,d classes%n", result.scanned, total);
            }
        }

        collectGeneratedClasses(result);

        for (String target : session.mixinTargets()) {
            if (!universe.contains(target) && !result.overlay.containsKey(target)) {
                result.missingMixinTargets.add(target);
            }
        }

        return result;
    }

    private void bakeClass(String name, BakeResult result) {
        if (!KnotSession.isTransformable(name)) {
            result.skippedUntransformable++;
            return;
        }

        if (!liveJars.isEmpty() && isLive(universe.classes().get(name))) {
            result.leftForLaunch++;
            return;
        }

        byte[] raw;
        byte[] preMixin;

        try {
            raw = session.rawBytes(name);

            if (raw == null) {
                result.unreadable.add(name);
                return;
            }

            preMixin = session.preMixinBytes(name);
        } catch (EnvironmentStrippedException e) {
            result.environmentStripped.add(name);
            return;
        } catch (IOException | RuntimeException e) {
            result.fail(name, "fabric", e);
            return;
        }

        byte[] postMixin;

        try {
            postMixin = session.applyMixins(name, preMixin);
        } catch (IllegalClassLoadError e) {
            result.mixinClasses.add(name);
            return;
        } catch (Throwable t) { // Mixin reports apply failures as Errors
            if (t instanceof VirtualMachineError vmError) throw vmError;
            result.fail(name, "mixin", t);
            return;
        }

        if (postMixin == null) {
            result.fail(name, "mixin", new IllegalStateException("Mixin returned no bytes"));
            return;
        }

        if (!Arrays.equals(raw, preMixin)) result.fabricTransformed.add(name);
        if (!Arrays.equals(preMixin, postMixin)) result.mixinTransformed.add(name);

        if (Arrays.equals(raw, postMixin)) {
            result.unchanged++;
        } else {
            result.overlay.put(name, postMixin);
        }
    }

    /**
     * Transformed code can refer to classes that are in no jar: Mixin generates some on demand (synthetic inner
     * classes of mixins), and mixin tooling such as MixinExtras defines others while applying mixins. Follow
     * references out of every Mixin-transformed class until closed, taking such classes from Mixin or from what
     * {@link DefinedClassRecorder} saw being defined.
     */
    private void collectGeneratedClasses(BakeResult result) {
        Deque<String> pending = new ArrayDeque<>(result.mixinTransformed);

        while (!pending.isEmpty()) {
            String referrer = pending.pop();
            byte[] bytes = result.overlay.get(referrer);
            if (bytes == null) continue;

            for (String reference : ReferenceScanner.referencedClasses(bytes)) {
                if (universe.contains(reference) || result.overlay.containsKey(reference)) continue;

                SortedSet<String> knownUnresolved = result.unresolvedReferences.get(reference);

                if (knownUnresolved != null) {
                    knownUnresolved.add(referrer);
                    continue;
                }

                if (availableOutsideUniverse.test(reference)) continue;

                byte[] generated;

                try {
                    generated = session.generateClass(reference);
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError vmError) throw vmError;
                    result.fail(reference, "mixin-generate", t);
                    continue;
                }

                if (generated != null) {
                    result.overlay.put(reference, generated);
                    result.generated.add(reference);
                    pending.push(reference);
                    continue;
                }

                byte[] defined = definedDuringBake.apply(reference);

                if (defined != null) {
                    result.overlay.put(reference, defined);
                    result.definedDuringBake.add(reference);
                    pending.push(reference);
                } else {
                    result.unresolvedReferences.computeIfAbsent(reference, r -> new TreeSet<>()).add(referrer);
                }
            }
        }
    }

    private boolean isLive(Path source) {
        if (source == null || !Files.exists(source)) return false;
        return liveJars.contains(LoaderUtil.normalizeExistingPath(source));
    }

    /** True if the class file can be found by the given loader (which also searches the JDK). */
    static Predicate<String> resourceExists(ClassLoader loader) {
        return name -> loader.getResource(name.replace('.', '/') + ".class") != null;
    }
}
