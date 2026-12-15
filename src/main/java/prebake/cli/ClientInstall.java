package prebake.cli;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import prebake.util.Json;

/**
 * A Fabric client in the Minecraft launcher's directory layout ({@code .minecraft}, or what
 * {@code scripts/setup-test-client.sh} writes): {@code versions/<id>/<id>.json}, resolved through
 * {@code inheritsFrom} (the Fabric installer writes a profile that inherits from the vanilla version), libraries in
 * Maven layout under {@code libraries/}, and {@code assets/}.
 *
 * <p>Resolves what the launcher would run for that version on this OS: the library class path, the client jar, and
 * the JVM and game arguments. The game arguments are for an <b>offline</b> launch (a name and a dummy access
 * token, as in mod development environments), so the game can play singleplayer but cannot join online servers.
 * Only the {@code arguments} format of Minecraft 1.13+ with per-OS native libraries (1.19+) is supported.
 *
 * @param gameDir         the game directory (absolute, normalized)
 * @param versionId       the launched version, e.g. {@code fabric-loader-0.20.1-26.4}
 * @param mainClass       the version's main class ({@code KnotClient} for Fabric)
 * @param libraries       the class path without the client jar, in launcher order (the profile's own libraries
 *                        first, then inherited ones; the first of a group:artifact:classifier wins)
 * @param clientJar       the vanilla client jar of the root version
 * @param jvmArgs         the version's JVM arguments for this OS, without the class path
 * @param defaultJavaOpts the launcher's default JVM options for this OS ({@code default-user-jvm}: heap and GC
 *                        settings that apply unless the player set their own)
 * @param gameArgs        the game arguments
 * @param warnings        problems that do not prevent a launch, such as a missing asset index
 */
public record ClientInstall(
        Path gameDir,
        String versionId,
        String mainClass,
        List<Path> libraries,
        Path clientJar,
        List<String> jvmArgs,
        List<String> defaultJavaOpts,
        List<String> gameArgs,
        List<String> warnings) {

    public static final String KNOT_CLIENT = "net.fabricmc.loader.impl.launch.knot.KnotClient";
    public static final String DEFAULT_USERNAME = "Player";
    static final String LAUNCHER_NAME = "prebake";

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z_]+)}");
    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final int MAX_INHERITANCE = 16;

    /** Opens {@code versionId}, or the only Fabric client version in the game directory if it is null. */
    public static ClientInstall open(Path gameDir, String versionId, String username) throws IOException {
        return open(gameDir, versionId, username, Os.current());
    }

    static ClientInstall open(Path gameDir, String versionId, String username, Os os) throws IOException {
        gameDir = gameDir.toAbsolutePath().normalize();

        if (!Files.isDirectory(gameDir.resolve("versions"))) {
            throw new IOException(gameDir + " is not a Minecraft game directory (no versions/). Create a client with "
                    + "the Fabric installer (client mode) or scripts/setup-test-client.sh");
        }

        if (!USERNAME.matcher(username).matches()) {
            throw new IOException("invalid username '" + username + "': 1 to 16 letters, digits or underscores");
        }

        if (versionId == null) versionId = findFabricVersion(gameDir);

        // Most derived first.
        List<Object> chain = new ArrayList<>();
        List<String> chainIds = new ArrayList<>();

        for (String id = versionId; id != null; id = Json.string(chain.getLast(), "inheritsFrom")) {
            if (chainIds.contains(id) || chainIds.size() >= MAX_INHERITANCE) {
                throw new IOException("version inheritance loop or chain too long: " + chainIds + " -> " + id);
            }

            chain.add(readVersion(gameDir, id));
            chainIds.add(id);
        }

        List<Object> rootFirst = new ArrayList<>(chain);
        Collections.reverse(rootFirst);

        for (int i = 0; i < chain.size(); i++) {
            if (Json.get(chain.get(i), "arguments") == null && Json.get(chain.get(i), "minecraftArguments") != null) {
                throw new IOException("version " + chainIds.get(i) + " uses the pre-1.13 argument format, which is not supported");
            }
        }

        String mainClass = first(chain, "mainClass");
        if (mainClass == null) throw new IOException("version " + versionId + " has no main class");

        String root = chainIds.getLast();
        String jarId = Json.string(chain.getLast(), "jar") != null ? Json.string(chain.getLast(), "jar") : root;
        Path clientJar = gameDir.resolve("versions").resolve(jarId).resolve(jarId + ".jar");

        if (!Files.isRegularFile(clientJar)) {
            throw new IOException("client jar not found: " + clientJar + " (start version " + root + " once in the launcher)");
        }

        List<Path> libraries = libraries(gameDir, chain, chainIds, os);
        List<String> warnings = new ArrayList<>();

        String assetIndex = assetIndexId(rootFirst);
        Path assetsDir = gameDir.resolve("assets");

        if (assetIndex == null) {
            warnings.add("version " + versionId + " names no asset index");
        } else if (!Files.isRegularFile(assetsDir.resolve("indexes").resolve(assetIndex + ".json"))) {
            warnings.add("asset index " + assetIndex + " is missing from " + assetsDir.resolve("indexes")
                    + "; the game will run without sounds and most languages");
        }

        Map<String, String> values = new HashMap<>();
        values.put("auth_player_name", username);
        values.put("version_name", versionId);
        values.put("game_directory", gameDir.toString());
        values.put("assets_root", assetsDir.toString());
        values.put("assets_index_name", assetIndex == null ? "" : assetIndex);
        values.put("auth_uuid", offlineUuid(username));
        values.put("auth_access_token", "0");
        values.put("clientid", "");
        values.put("auth_xuid", "");
        values.put("user_type", "msa");
        values.put("version_type", first(chain, "type") == null ? "release" : first(chain, "type"));
        values.put("natives_directory", nativesDirectory(gameDir, versionId).toString());
        values.put("launcher_name", LAUNCHER_NAME);
        values.put("launcher_version", launcherVersion());
        values.put("classpath_separator", File.pathSeparator);
        values.put("library_directory", gameDir.resolve("libraries").toString());

        List<String> jvmArgs = withoutClassPath(arguments(rootFirst, "jvm", os));
        List<String> defaultJavaOpts = arguments(rootFirst, "default-user-jvm", os);
        List<String> gameArgs = withoutEmptyOptions(substitute(arguments(rootFirst, "game", os), values, versionId));

        return new ClientInstall(gameDir, versionId, mainClass, List.copyOf(libraries), clientJar,
                List.copyOf(substitute(jvmArgs, values, versionId)), List.copyOf(substitute(defaultJavaOpts, values, versionId)),
                List.copyOf(gameArgs), List.copyOf(warnings));
    }

    /** Where the launcher's JVM arguments point LWJGL, JNA and Netty for native libraries. */
    public static Path nativesDirectory(Path gameDir, String versionId) {
        return gameDir.resolve("versions").resolve(versionId).resolve("natives");
    }

    public boolean isFabric() {
        return KNOT_CLIENT.equals(mainClass);
    }

    /** The class path a launcher would use: the libraries, then the client jar. */
    public List<Path> launchClassPath() {
        List<Path> result = new ArrayList<>(libraries);
        result.add(clientJar);
        return result;
    }

    /** The UUID the game itself gives an offline player of that name, in the launcher's undashed form. */
    static String offlineUuid(String username) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + username).getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
    }

    private static String findFabricVersion(Path gameDir) throws IOException {
        List<String> candidates = new ArrayList<>();

        try (Stream<Path> dirs = Files.list(gameDir.resolve("versions"))) {
            for (Path dir : dirs.sorted().toList()) {
                String id = dir.getFileName().toString();
                Path json = dir.resolve(id + ".json");
                if (!Files.isRegularFile(json)) continue;

                try {
                    if (KNOT_CLIENT.equals(Json.string(Json.parse(Files.readString(json)), "mainClass"))) candidates.add(id);
                } catch (IllegalArgumentException e) {
                    // Not a version we can read; it cannot be the Fabric one we are looking for.
                }
            }
        }

        if (candidates.size() == 1) return candidates.getFirst();

        if (candidates.isEmpty()) {
            throw new IOException("no Fabric client version in " + gameDir.resolve("versions")
                    + "; install one with the Fabric installer (client mode) or scripts/setup-test-client.sh");
        }

        throw new IOException("several Fabric client versions in " + gameDir.resolve("versions") + ": "
                + String.join(", ", candidates) + "; choose one with --version");
    }

    private static Object readVersion(Path gameDir, String id) throws IOException {
        if (id.isEmpty() || id.contains("/") || id.contains("\\") || id.equals(".") || id.equals("..")) {
            throw new IOException("invalid version id '" + id + "'");
        }

        Path json = gameDir.resolve("versions").resolve(id).resolve(id + ".json");

        if (!Files.isRegularFile(json)) {
            throw new IOException("version " + id + " not found: " + json + " (start it once in the launcher)");
        }

        try {
            Object version = Json.parse(Files.readString(json));
            if (!(version instanceof Map<?, ?>)) throw new IOException(json + " is not a version file");
            return version;
        } catch (IllegalArgumentException e) {
            throw new IOException("cannot read " + json + ": " + e.getMessage(), e);
        }
    }

    private static List<Path> libraries(Path gameDir, List<Object> chain, List<String> chainIds, Os os) throws IOException {
        Map<String, Path> byKey = new LinkedHashMap<>();
        Path librariesDir = gameDir.resolve("libraries");

        for (int i = 0; i < chain.size(); i++) {
            for (Object library : Json.list(chain.get(i), "libraries")) {
                if (!allowed(Json.get(library, "rules"), os)) continue;

                String name = Json.string(library, "name");
                if (name == null) throw new IOException("library without a name in version " + chainIds.get(i));

                if (Json.get(library, "natives") != null) {
                    throw new IOException("library " + name + " in version " + chainIds.get(i)
                            + " uses the pre-1.19 natives layout, which is not supported");
                }

                MavenName maven = MavenName.parse(name);
                if (byKey.containsKey(maven.key())) continue;

                String relative = Json.string(Json.get(Json.get(library, "downloads"), "artifact"), "path");
                Path file = librariesDir.resolve(relative != null ? relative : maven.path()).normalize();

                if (!file.startsWith(librariesDir)) throw new IOException("library path outside libraries/: " + file);
                if (!Files.isRegularFile(file)) {
                    throw new IOException("library " + name + " is missing: " + file + " (start version "
                            + chainIds.getFirst() + " once in the launcher)");
                }

                byKey.put(maven.key(), file);
            }
        }

        return new ArrayList<>(byKey.values());
    }

    private static String assetIndexId(List<Object> rootFirst) {
        String id = null;

        for (Object version : rootFirst) {
            String index = Json.string(Json.get(version, "assetIndex"), "id");
            if (index == null) index = Json.string(version, "assets");
            if (index != null) id = index;
        }

        return id;
    }

    private static String first(List<Object> chain, String key) {
        for (Object version : chain) {
            String value = Json.string(version, key);
            if (value != null) return value;
        }

        return null;
    }

    /** {@code arguments.<kind>} of every version, inherited ones first, with rule-guarded entries evaluated. */
    static List<String> arguments(List<Object> rootFirst, String kind, Os os) throws IOException {
        List<String> result = new ArrayList<>();

        for (Object version : rootFirst) {
            for (Object entry : Json.list(Json.get(version, "arguments"), kind)) {
                if (entry instanceof String s) {
                    result.add(s);
                } else if (entry instanceof Map<?, ?> guarded) {
                    if (!allowed(guarded.get("rules"), os)) continue;

                    Object value = guarded.get("value");

                    if (value instanceof String s) {
                        result.add(s);
                    } else if (value instanceof List<?> list) {
                        for (Object item : list) {
                            if (!(item instanceof String s)) throw new IOException("argument value is not a string: " + item);
                            result.add(s);
                        }
                    } else {
                        throw new IOException("unsupported argument value: " + value);
                    }
                } else {
                    throw new IOException("unsupported argument entry: " + entry);
                }
            }
        }

        return result;
    }

    /**
     * The launcher's rule semantics: without rules, allowed; otherwise the last matching rule decides, and nothing
     * matching means disallowed. No launcher feature (demo user, custom resolution, quick play) is enabled.
     */
    static boolean allowed(Object rules, Os os) throws IOException {
        if (rules == null) return true;
        if (!(rules instanceof List<?> list)) throw new IOException("rules are not a list: " + rules);

        boolean allowed = false;

        for (Object rule : list) {
            if (!(Json.get(rule, "os") == null || os.matches(Json.get(rule, "os")))) continue;

            if (Json.get(rule, "features") instanceof Map<?, ?> features) {
                // Every feature is off: a rule matches only if it asks for features to be off.
                if (features.values().stream().anyMatch(Boolean.TRUE::equals)) continue;
            }

            String action = Json.string(rule, "action");
            if (!"allow".equals(action) && !"disallow".equals(action)) throw new IOException("unknown rule action: " + action);
            allowed = "allow".equals(action);
        }

        return allowed;
    }

    /** Drops the launcher's {@code -cp ${classpath}}: the class path is prebake's to decide. */
    private static List<String> withoutClassPath(List<String> args) {
        List<String> result = new ArrayList<>();

        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);

            if ((arg.equals("-cp") || arg.equals("-classpath") || arg.equals("--class-path"))
                    && i + 1 < args.size() && args.get(i + 1).contains("${classpath}")) {
                i++;
                continue;
            }

            result.add(arg);
        }

        return result;
    }

    /** Drops {@code --option ""} pairs, which the launcher would fill from an account (client id, Xbox user id). */
    private static List<String> withoutEmptyOptions(List<String> args) {
        List<String> result = new ArrayList<>();

        for (int i = 0; i < args.size(); i++) {
            if (args.get(i).startsWith("--") && i + 1 < args.size() && args.get(i + 1).isEmpty()) {
                i++;
                continue;
            }

            result.add(args.get(i));
        }

        return result;
    }

    private static List<String> substitute(List<String> args, Map<String, String> values, String versionId) throws IOException {
        List<String> result = new ArrayList<>(args.size());

        for (String arg : args) {
            Matcher matcher = PLACEHOLDER.matcher(arg);
            StringBuilder out = new StringBuilder();

            while (matcher.find()) {
                String value = values.get(matcher.group(1));
                if (value == null) throw new IOException("unsupported placeholder " + matcher.group() + " in version " + versionId);
                matcher.appendReplacement(out, Matcher.quoteReplacement(value));
            }

            matcher.appendTail(out);
            result.add(out.toString());
        }

        return result;
    }

    private static String launcherVersion() {
        String version = ClientInstall.class.getPackage().getImplementationVersion();
        return version != null ? version : "dev";
    }

    /** A Maven coordinate as launchers write it: {@code group:artifact:version[:classifier][@extension]}. */
    record MavenName(String group, String artifact, String version, String classifier, String extension) {
        static MavenName parse(String name) throws IOException {
            String extension = "jar";
            int at = name.indexOf('@');

            if (at >= 0) {
                extension = name.substring(at + 1);
                name = name.substring(0, at);
            }

            String[] parts = name.split(":");
            if (parts.length < 3 || parts.length > 4) throw new IOException("invalid library name '" + name + "'");

            return new MavenName(parts[0], parts[1], parts[2], parts.length == 4 ? parts[3] : null, extension);
        }

        String key() {
            return group + ":" + artifact + (classifier == null ? "" : ":" + classifier);
        }

        String path() {
            return group.replace('.', '/') + "/" + artifact + "/" + version + "/" + artifact + "-" + version
                    + (classifier == null ? "" : "-" + classifier) + "." + extension;
        }
    }

    /** The OS facts that launcher rules test. */
    record Os(String name, String arch, String version) {
        static Os current() {
            String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
            String name = os.startsWith("windows") ? "windows" : os.startsWith("mac") || os.contains("darwin") ? "osx" : "linux";
            return new Os(name, System.getProperty("os.arch"), System.getProperty("os.version"));
        }

        boolean matches(Object rule) throws IOException {
            if (!(rule instanceof Map<?, ?>)) throw new IOException("os rule is not an object: " + rule);

            String ruleName = Json.string(rule, "name");
            if (ruleName != null && !ruleName.equals(name)) return false;

            String ruleArch = Json.string(rule, "arch");
            if (ruleArch != null && !archMatches(ruleArch)) return false;

            String ruleVersion = Json.string(rule, "version");
            if (ruleVersion != null && !Pattern.compile(ruleVersion).matcher(version).find()) return false;

            if (Json.get(rule, "versionRange") instanceof Map<?, ?> range) {
                if (range.get("min") instanceof String min && compareVersions(version, min) < 0) return false;
                if (range.get("max") instanceof String max && compareVersions(version, max) >= 0) return false;
            }

            return true;
        }

        private boolean archMatches(String ruleArch) {
            return switch (ruleArch) {
                case "x86" -> arch.equals("x86") || arch.equals("i386") || arch.equals("i686");
                case "x86_64" -> arch.equals("amd64") || arch.equals("x86_64");
                case "arm64" -> arch.equals("aarch64") || arch.equals("arm64");
                default -> arch.equalsIgnoreCase(ruleArch);
            };
        }

        static int compareVersions(String a, String b) {
            String[] x = a.split("[.\\-]");
            String[] y = b.split("[.\\-]");

            for (int i = 0; i < Math.max(x.length, y.length); i++) {
                long p = i < x.length ? leadingNumber(x[i]) : 0;
                long q = i < y.length ? leadingNumber(y[i]) : 0;
                if (p != q) return Long.compare(p, q);
            }

            return 0;
        }

        private static long leadingNumber(String part) {
            int end = 0;
            while (end < part.length() && end < 18 && Character.isDigit(part.charAt(end))) end++;
            return end == 0 ? 0 : Long.parseLong(part.substring(0, end));
        }
    }
}
