package prebake.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;

class MixinPluginsTest {
    static final List<String> CALLS = new ArrayList<>();

    @TempDir
    Path dir;

    @BeforeEach
    void clear() {
        CALLS.clear();
    }

    @Test
    void roundTrips() throws IOException {
        List<MixinPlugins.Config> configs = List.of(
                new MixinPlugins.Config("a.mixins.json", Recording.class.getName(), "a.mixin.", List.of("x.Target", "x.Other")),
                new MixinPlugins.Config("b.mixins.json", null, "", List.of()),
                new MixinPlugins.Config("c with space.json", null, "c.", List.of("x.Target")));

        MixinPlugins.write(dir, configs);

        assertEquals(configs, MixinPlugins.read(dir));
        assertEquals(List.of(), MixinPlugins.read(dir.resolve("missing")), "output from before the file existed");
    }

    @Test
    void callsTheSetupHooksInMixinsOrder() {
        List<MixinPlugins.Config> configs = List.of(
                new MixinPlugins.Config("a", Recording.class.getName(), "a.mixin.", List.of("x.A", "x.Shared")),
                new MixinPlugins.Config("b", null, "b.", List.of("x.B")),
                new MixinPlugins.Config("c", Recording.class.getName(), "c.mixin.", List.of("x.C", "x.Shared")));

        List<MixinPlugins.Failure> failures = MixinPlugins.setUp(configs, getClass().getClassLoader());

        assertEquals(List.of(), failures);
        assertEquals(List.of(
                "onLoad a.mixin.", "getRefMapperConfig a.mixin.",
                "onLoad c.mixin.", "getRefMapperConfig c.mixin.",
                "acceptTargets a.mixin. [x.A, x.Shared] [x.B, x.C, x.Shared]",
                "acceptTargets c.mixin. [x.C, x.Shared] [x.A, x.B, x.Shared]",
                "getMixins a.mixin.", "getMixins c.mixin."), CALLS);
    }

    @Test
    void aFailingPluginDoesNotStopTheOthers() {
        List<MixinPlugins.Config> configs = List.of(
                new MixinPlugins.Config("missing", "no.such.Plugin", "m.", List.of()),
                new MixinPlugins.Config("throws", Throwing.class.getName(), "t.", List.of()),
                new MixinPlugins.Config("ok", Recording.class.getName(), "ok.", List.of()));

        List<MixinPlugins.Failure> failures = MixinPlugins.setUp(configs, getClass().getClassLoader());

        assertEquals(List.of("missing create", "throws onLoad"),
                failures.stream().map(f -> f.config().name() + " " + f.step()).toList());
        assertInstanceOf(ClassNotFoundException.class, failures.get(0).error());
        assertInstanceOf(IllegalStateException.class, failures.get(1).error());
        assertEquals(List.of("onLoad ok.", "getRefMapperConfig ok.", "acceptTargets ok. [] []", "getMixins ok."), CALLS);
    }

    public static final class Recording implements IMixinConfigPlugin {
        private String mixinPackage;

        @Override
        public void onLoad(String mixinPackage) {
            this.mixinPackage = mixinPackage;
            CALLS.add("onLoad " + mixinPackage);
        }

        @Override
        public String getRefMapperConfig() {
            CALLS.add("getRefMapperConfig " + mixinPackage);
            return null;
        }

        @Override
        public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
            CALLS.add("acceptTargets " + mixinPackage + " " + new TreeSet<>(myTargets) + " " + new TreeSet<>(otherTargets));
        }

        @Override
        public List<String> getMixins() {
            CALLS.add("getMixins " + mixinPackage);
            return null;
        }
    }

    public static final class Throwing implements IMixinConfigPlugin {
        @Override
        public void onLoad(String mixinPackage) {
            throw new IllegalStateException("config not found");
        }
    }

    @Test
    void packageIsWhatMixinPassesToOnLoad() {
        assertEquals("com.ishland.c2me.base.mixin", MixinPlugins.Config.onLoadPackage("com.ishland.c2me.base.mixin."));
        assertEquals("a.mixin", MixinPlugins.Config.onLoadPackage("a.mixin"));
        assertEquals("", MixinPlugins.Config.onLoadPackage(""));
    }
}
