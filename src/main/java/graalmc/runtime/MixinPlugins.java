package graalmc.runtime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;

import graalmc.util.BakeFiles;

/**
 * Mixin configs and their plugins ({@code IMixinConfigPlugin}) as Mixin set them up during the bake, so that a baked
 * launch can set the plugins up again.
 *
 * <p>Mixin creates one plugin per config when it starts and calls its setup hooks, and some mods do their own
 * initialization there: ImmediatelyFast loads its config in {@code onLoad} and has no other entrypoint, Sodium and
 * Lithium load their option files. A baked launch never starts Mixin, so the launcher repeats those calls, in the
 * order Mixin 0.8 makes them ({@code MixinProcessor.selectConfigs}, then {@code prepareConfigs}):
 * <ol>
 *   <li>for every config: create the plugin, {@code onLoad(mixin package)}, {@code getRefMapperConfig()};</li>
 *   <li>for every config: {@code acceptTargets(its targets, every other config's targets)};</li>
 *   <li>for every config: {@code getMixins()}.</li>
 * </ol>
 * The per-class hooks ({@code shouldApplyMixin}, {@code preApply}, {@code postApply}) are part of applying mixins,
 * which happened at bake time, and are not repeated; the bake report lists plugins whose {@code preApply} or
 * {@code postApply} do something.
 */
public final class MixinPlugins {
    public static final String FILE_NAME = BakeFiles.MIXIN_PLUGINS;

    private MixinPlugins() {
    }

    /**
     * One Mixin config.
     *
     * @param name         the config's name (its resource path)
     * @param pluginClass  its plugin class, or null if it has none
     * @param mixinPackage what Mixin passed to {@code onLoad}
     * @param targets      its target classes, as Mixin passes them to {@code acceptTargets}
     */
    public record Config(String name, String pluginClass, String mixinPackage, List<String> targets) {
        public Config {
            targets = List.copyOf(targets);
        }
    }

    /** A plugin hook that threw. Mixin would have logged or failed; the launcher logs it and goes on. */
    public record Failure(Config config, String step, Throwable error) {
    }

    public static void write(Path dir, List<Config> configs) throws IOException {
        StringBuilder text = new StringBuilder("# Mixin configs as set up during the bake, in Mixin's order (see graalmc.runtime.MixinPlugins)\n");

        for (Config config : configs) {
            line(text, "config", config.name());
            if (config.pluginClass() != null) line(text, "plugin", config.pluginClass());
            line(text, "package", config.mixinPackage());
            config.targets().forEach(target -> line(text, "target", target));
        }

        Files.writeString(dir.resolve(FILE_NAME), text, StandardCharsets.UTF_8);
    }

    /** The recorded configs, or none for output baked before this file existed. */
    public static List<Config> read(Path dir) throws IOException {
        Path file = dir.resolve(FILE_NAME);
        if (!Files.isRegularFile(file)) return List.of();

        List<Config> result = new ArrayList<>();
        String name = null;
        String plugin = null;
        String mixinPackage = "";
        List<String> targets = new ArrayList<>();

        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.isEmpty() || line.startsWith("#")) continue;

            int space = line.indexOf(' ');
            String key = space < 0 ? line : line.substring(0, space);
            String value = space < 0 ? "" : line.substring(space + 1);

            switch (key) {
                case "config" -> {
                    if (name != null) result.add(new Config(name, plugin, mixinPackage, targets));
                    name = value;
                    plugin = null;
                    mixinPackage = "";
                    targets = new ArrayList<>();
                }
                case "plugin" -> plugin = value;
                case "package" -> mixinPackage = value;
                case "target" -> targets.add(value);
                default -> throw new IOException(file + ": unknown line '" + line + "'");
            }

            if (name == null) throw new IOException(file + ": '" + key + "' before the first config");
        }

        if (name != null) result.add(new Config(name, plugin, mixinPackage, targets));
        return result;
    }

    /**
     * Creates the plugins and calls their setup hooks as Mixin does. A plugin whose class cannot be created or whose
     * hook throws is reported and skipped for the later steps; the others still run.
     */
    public static List<Failure> setUp(List<Config> configs, ClassLoader loader) {
        List<Failure> failures = new ArrayList<>();
        List<IMixinConfigPlugin> plugins = new ArrayList<>(configs.size());

        for (Config config : configs) {
            IMixinConfigPlugin plugin = null;

            if (config.pluginClass() != null) {
                try {
                    plugin = (IMixinConfigPlugin) Class.forName(config.pluginClass(), true, loader).getDeclaredConstructor().newInstance();
                    plugin.onLoad(config.mixinPackage());
                    plugin.getRefMapperConfig();
                } catch (Throwable t) {
                    failures.add(new Failure(config, plugin == null ? "create" : "onLoad", unwrap(t)));
                    plugin = null;
                }
            }

            plugins.add(plugin);
        }

        for (int i = 0; i < configs.size(); i++) {
            IMixinConfigPlugin plugin = plugins.get(i);
            if (plugin == null) continue;

            Set<String> others = new HashSet<>();

            for (int j = 0; j < configs.size(); j++) {
                if (j != i) others.addAll(configs.get(j).targets());
            }

            try {
                plugin.acceptTargets(new HashSet<>(configs.get(i).targets()), others);
            } catch (Throwable t) {
                failures.add(new Failure(configs.get(i), "acceptTargets", t));
                plugins.set(i, null);
            }
        }

        for (int i = 0; i < configs.size(); i++) {
            IMixinConfigPlugin plugin = plugins.get(i);
            if (plugin == null) continue;

            try {
                plugin.getMixins();
            } catch (Throwable t) {
                failures.add(new Failure(configs.get(i), "getMixins", t));
            }
        }

        return failures;
    }

    /** The number of configs that have a plugin. */
    public static long pluginCount(List<Config> configs) {
        return configs.stream().filter(config -> config.pluginClass() != null).count();
    }

    private static Throwable unwrap(Throwable t) {
        return t instanceof java.lang.reflect.InvocationTargetException e && e.getCause() != null ? e.getCause() : t;
    }

    private static void line(StringBuilder text, String key, String value) {
        if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("line break in " + key + " '" + value + "'");
        }

        text.append(key).append(' ').append(value).append('\n');
    }
}
