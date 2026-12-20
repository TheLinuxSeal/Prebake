package prebake.neoforge;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import prebake.neoforge.MissingReferences.Missing;
import prebake.neoforge.MixinProblems.Kind;
import prebake.neoforge.MixinProblems.Problem;

/**
 * The part of the bake report for people: what does not fit together in this set of mods, by mod. It is a list of
 * things to look at, not of things that fail: mods come with code and mixins for other versions and other mods, and
 * most of it is never used.
 */
final class ModReport {
    private static final int USERS_SHOWN = 3;
    private static final int NAMES_SHOWN = 8;
    private static final int LINES_SHOWN = 12;
    private static final int SIMILAR_SHOWN = 3;
    private static final Pattern MISSING_CLASS = Pattern.compile("(?:ClassNotFoundException|NoClassDefFoundError|ClassMetadataNotFoundException)\\b[^:]*: ([\\w.$/]+)");
    private static final String FABRIC_API = "net.fabricmc.fabric.api.";

    /** A mod that is installed twice, and the copy that is not loaded. */
    record Duplicate(LoadedMods.Mod used, ModJars.Mod leftOut) {
    }

    private final LoadedMods mods;
    private final Map<String, String> modules; // class -> module
    private final List<Duplicate> duplicates = new ArrayList<>();
    private int fabricApiParts;
    private final Map<String, Duplicate> leftOutClasses = new HashMap<>();
    private final Map<String, String> packages = new HashMap<>(); // package -> module
    private final Map<String, String> roots = new HashMap<>(); // the package all of a mod's classes are in -> module
    private final List<Problem> mixins;
    private final Map<String, String> broken;
    private final ClientCode clientCode;
    private final Set<String> withClientCode = new TreeSet<>(); // the modules of what is left out of a server's report
    private SortedMap<String, SortedMap<Missing, SortedSet<String>>> missing = new TreeMap<>();

    /**
     * @param modules the module of every class
     * @param jars    the mods in the mods folder, loaded or not
     * @param broken  the classes that cannot load because of a mixin, with the error
     */
    ModReport(LoadedMods mods, Map<String, String> modules, List<ModJars.Mod> jars, List<Problem> mixins, Map<String, String> broken, ClientCode clientCode) {
        this.mods = mods;
        this.modules = modules;
        this.mixins = new ArrayList<>(mixins);
        this.clientCode = clientCode;
        this.broken = new TreeMap<>(broken);
        mixins.stream().filter(problem -> problem.kind() == Kind.BREAKS_CLASS).map(Problem::target).forEach(this.broken::remove);
        findDuplicates(jars);
        Map<String, String> commonPackages = new HashMap<>();

        modules.forEach((className, module) -> {
            String name = packageOf(className);
            packages.put(name, module);
            commonPackages.merge(module, name, ModReport::commonPackage);
        });
        commonPackages.forEach((module, name) -> {
            if (isOneMods(name)) roots.put(name, module);
        });
    }

    /** Whether a package belongs to one mod: {@code de.author} does not, as the author may have other mods, that are not here. */
    private static boolean isOneMods(String name) {
        int parts = name.split("\\.").length;
        return parts > 2 || parts == 2 && name.indexOf('.') > 3; // not a domain such as de, com or net
    }

    /** Looks for what is missing, with the class files as the game would load them. */
    void findMissing(MissingReferences references, Function<String, List<byte[]>> bytes) {
        missing = references.find(bytes, className -> ownerOf(className) != null);
        // A mixin for a class that does not exist is listed as that, and never applied.
        Set<String> unused = mixins.stream().filter(problem -> problem.kind() == Kind.NO_TARGET).map(Problem::mixin).collect(Collectors.toSet());

        missing.forEach((module, uses) -> {
            // Of a mod's own classes, only left out test code and the like can be missing. What they inherit is another matter.
            uses.keySet().removeIf(reference -> reference.member() == null && !leftOutClasses.containsKey(reference.className()) && module.equals(moduleOf(reference.className())));
            uses.values().forEach(users -> users.removeAll(unused));
            uses.values().removeIf(Set::isEmpty);
        });

        leaveOutClientCode();
    }

    /** A server never runs it, so it does not matter if it would fit. */
    private void leaveOutClientCode() {
        missing.forEach((module, uses) -> {
            boolean any = uses.entrySet().removeIf(use -> clientCode.isClientOnly(use.getKey().className()) || use.getValue().stream().allMatch(clientCode::isClientOnly));
            if (any) withClientCode.add(module);
        });
        mixins.removeIf(problem -> isLeftOut(problem.target(), problem.mixin()));
        broken.keySet().removeIf(className -> isLeftOut(className, className));
    }

    private boolean isLeftOut(String className, String user) {
        if (!clientCode.isClientOnly(className)) return false;
        if (modules.containsKey(user)) withClientCode.add(modules.get(user));
        return true;
    }

    /**
     * Whether a class fails only because a server does not have the client's classes, which it uses itself. If it does not
     * use any, a mixin brings them into code that the server may need.
     */
    private boolean isForClient(String className, String error) {
        Matcher gone = MISSING_CLASS.matcher(error);
        return clientCode.usesClient(className) && gone.find() && clientCode.isClientOnly(gone.group(1).replace('/', '.'));
    }

    /**
     * Where a class is, or should be if it does not exist: in a left-out copy of a mod, in a mod that has its package, or
     * in Minecraft or Fabric API. Null if it is likely of a mod that is not installed, which the code that uses it
     * normally checks for.
     */
    private String ownerOf(String className) {
        Duplicate duplicate = leftOutClasses.get(className);
        if (duplicate != null) return duplicate.used + " (only in its " + duplicate.leftOut.loader() + " build " + duplicate.leftOut.version() + ")";
        String module = moduleOf(className);
        if (module != null) return name(module);
        if (className.startsWith("net.minecraft.")) return name("minecraft");
        return className.startsWith(FABRIC_API) ? "Forgified Fabric API" : null;
    }

    /** The module that has the class, or else its package, or else all of whose classes are in a package around it. */
    private String moduleOf(String className) {
        if (modules.containsKey(className)) return modules.get(className);
        String name = packageOf(className);
        String module = packages.get(name);

        while (module == null && name.indexOf('.') > 0) {
            module = roots.get(name);
            name = packageOf(name);
        }

        return module;
    }

    private String name(String module) {
        LoadedMods.Mod mod = mods.in(module);
        return mod == null ? module : (module.equals("minecraft") ? "NeoForge's " : "") + mod;
    }

    private static String packageOf(String className) {
        int end = className.lastIndexOf('.');
        return end < 0 ? "" : className.substring(0, end);
    }

    private static String commonPackage(String a, String b) {
        while (!b.equals(a) && !b.startsWith(a + ".")) {
            if (a.isEmpty()) return a;
            a = packageOf(a);
        }

        return a;
    }

    private void findDuplicates(List<ModJars.Mod> jars) {
        Map<String, LoadedMods.Mod> loaded = new HashMap<>();
        for (LoadedMods.Mod mod : mods.all()) for (String id : mod.ids()) loaded.put(ModJars.normalized(id), mod);

        for (ModJars.Mod jar : jars) {
            LoadedMods.Mod used = loaded.get(ModJars.normalized(jar.id()));
            if (used == null || used.file().equals(jar.where())) continue;
            // Two copies for the same loader: the newest is used. In jars inside other jars, that is how it works.
            boolean otherLoader = !used.loader().equals(jar.loader());
            if (!otherLoader && jar.outer() != null) continue;

            if (used.name().startsWith("Forgified Fabric")) { // many Fabric mods have parts of Fabric API inside
                fabricApiParts++;
                continue;
            }

            Duplicate duplicate = new Duplicate(used, jar);
            if (duplicates.stream().anyMatch(d -> d.used == used && d.leftOut.loader().equals(jar.loader()) && d.leftOut.version().equals(jar.version()))) continue;
            duplicates.add(duplicate);

            for (String className : jar.classes()) {
                if (!modules.containsKey(className)) leftOutClasses.putIfAbsent(className, duplicate);
            }
        }

        duplicates.sort(Comparator.comparing(duplicate -> duplicate.used.name(), String.CASE_INSENSITIVE_ORDER));
    }

    private static final class Section {
        final List<String> errors = new ArrayList<>();
        final List<String> warnings = new ArrayList<>();
        final List<String> client = new ArrayList<>();
        final List<String> notes = new ArrayList<>();
    }

    /** One line for the log. */
    String summary() {
        Map<String, Section> sections = sections();
        long errors = sections.values().stream().filter(section -> !section.errors.isEmpty()).count();
        long warnings = sections.values().stream().filter(section -> section.errors.isEmpty() && !section.warnings.isEmpty()).count();
        long stopped = mods.problems().stream().filter(LoadedMods.Problem::error).count();
        return String.format("%,d mod%s: %s%,d with errors, %,d with warnings, %,d installed twice", mods.all().size(), mods.all().size() == 1 ? "" : "s",
                stopped == 0 ? "" : "the loader stops at " + (stopped == 1 ? "an error" : stopped + " errors") + ", ", errors, warnings, duplicates.size());
    }

    String text() {
        StringBuilder text = new StringBuilder();
        Map<String, Section> sections = sections();
        long fabric = mods.all().stream().filter(LoadedMods.Mod::fabric).count();
        text.append(String.format("%,d mods (%,d for NeoForge, %,d for Fabric)%n", mods.all().size(), mods.all().size() - fabric, fabric));
        text.append(String.format("%s%n", summary()));
        if (!withClientCode.isEmpty()) text.append(String.format("Not listed: code in %,d mods that only a client can run%n", withClientCode.size()));

        loaderProblems(text);
        title(text, "Errors", sections.values().stream().mapToInt(section -> section.errors.size()).sum());
        text.append("A class of the game or of a mod cannot load. The game stops when it needs that class.\n");
        sections.forEach((name, section) -> mod(text, name, section.errors));

        title(text, "Warnings", sections.values().stream().mapToInt(section -> section.warnings.size()).sum());
        text.append("Code that does not fit together. It fails if it is ever used, and some of it never is.\n");
        sections.forEach((name, section) -> mod(text, name, section.warnings));

        int client = sections.values().stream().mapToInt(section -> section.client.size()).sum();

        if (client > 0) {
            title(text, "Client code", client);
            text.append("Classes that cannot load because a server does not have the client's classes. Normal for what draws\nsomething. It only matters if the server stops with the name of one of them.\n");
            sections.forEach((name, section) -> mod(text, name, section.client));
        }

        title(text, "Mods that are installed twice", duplicates.size());
        for (Duplicate duplicate : duplicates) {
            text.append(String.format("- %s: uses %s (%s), leaves out %s %s (%s)%n", duplicate.used.name(), duplicate.used.loader(), duplicate.used.version(),
                    duplicate.leftOut.loader(), duplicate.leftOut.version(), duplicate.leftOut.where()));
            Set<String> users = usersOfLeftOut(duplicate);
            if (!users.isEmpty()) text.append("  Classes only the left out one has are used by: ").append(String.join(", ", users)).append('\n');
        }

        if (fabricApiParts > 0) text.append(String.format("- Fabric API: uses Forgified Fabric API, leaves out %,d parts inside of other mods. This is normal.%n", fabricApiParts));

        title(text, "Notes", sections.values().stream().mapToInt(section -> section.notes.size()).sum());
        text.append("Injections that found no place and do not have to. Normal in mods for several versions or loaders.\n");
        sections.forEach((name, section) -> mod(text, name, section.notes));
        return text.toString();
    }

    /** Errors first: each one can cause a warning for every Fabric mod. */
    private void loaderProblems(StringBuilder text) {
        if (mods.problems().isEmpty()) return;
        title(text, "Problems the loader found", mods.problems().size());
        mods.problems().stream().filter(LoadedMods.Problem::error)
                .forEach(problem -> text.append("- error: ").append(problem.text().replace("\n", "\n  ")).append('\n'));
        mods.problems().stream().filter(problem -> !problem.error())
                .collect(Collectors.groupingBy(LoadedMods.Problem::kind, LinkedHashMap::new, Collectors.toList()))
                .values().forEach(similar -> {
                    similar.stream().limit(SIMILAR_SHOWN).forEach(problem -> text.append("- warning: ").append(problem.text().replace("\n", "\n  ")).append('\n'));
                    if (similar.size() > SIMILAR_SHOWN) text.append("  ... and the same for ").append(similar.size() - SIMILAR_SHOWN).append(" more\n");
                });
    }

    private Set<String> usersOfLeftOut(Duplicate duplicate) {
        Set<String> users = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        missing.forEach((module, references) -> {
            if (references.keySet().stream().anyMatch(reference -> leftOutClasses.get(reference.className()) == duplicate)) users.add(name(module));
        });
        return users;
    }

    private static void title(StringBuilder text, String title, int count) {
        text.append(String.format("%n%s: %,d%n", title, count)).append("-".repeat(title.length())).append('\n');
    }

    private static void mod(StringBuilder text, String name, List<String> lines) {
        if (lines.isEmpty()) return;
        text.append('\n').append(name).append('\n');
        lines.stream().limit(LINES_SHOWN).forEach(line -> text.append("- ").append(line).append('\n'));
        if (lines.size() > LINES_SHOWN) text.append("- ... and ").append(lines.size() - LINES_SHOWN).append(" more\n");
    }

    /** What to say about each mod, by its name. */
    private Map<String, Section> sections() {
        Map<String, Section> sections = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<List<String>, Set<String>> noPlace = new LinkedHashMap<>();

        for (Problem problem : mixins) {
            Section section = sections.computeIfAbsent(title(modules.get(problem.mixin())), name -> new Section());
            String mixin = simpleName(problem.mixin()), target = problem.target();

            switch (problem.kind()) {
                case BREAKS_CLASS -> (isForClient(target, problem.detail()) ? section.client : section.errors).add(String.format("%s cannot load: mixin %s does not fit (%s)", target, mixin, problem.detail()));
                case SKIPPED -> (isForClient(target, problem.detail()) ? section.client : section.warnings).add(String.format("mixin %s was left out of %s: %s", mixin, target, problem.detail()));
                case NO_PLACE -> noPlace.computeIfAbsent(List.of(problem.mixin(), target), key -> new TreeSet<>()).add(problem.detail());
                case NO_TARGET -> {
                    String owner = ownerOf(target);
                    if (owner != null && !modules.containsKey(target)) section.warnings.add(String.format("mixin %s is for %s, which %s does not have", mixin, target, owner));
                }
            }
        }

        broken.forEach((className, error) -> {
            Section section = sections.computeIfAbsent(title(culprit(className, error)), name -> new Section());
            (isForClient(className, error) ? section.client : section.errors).add(String.format("%s cannot load: %s", className, error));
        });

        noPlace.forEach((key, injections) -> sections.get(title(modules.get(key.get(0)))).notes.add(
                String.format("mixin %s for %s: %s", simpleName(key.get(0)), key.get(1), String.join(", ", injections))));

        missing.forEach((module, references) -> {
            Section section = sections.computeIfAbsent(title(module), name -> new Section());
            Set<String> goneClasses = references.keySet().stream().filter(reference -> reference.member() == null).map(Missing::className).collect(Collectors.toSet());
            // By package, the classes that are missing; by class, the missing members of those that are not.
            Map<String, Set<String>> gone = new TreeMap<>();
            Map<String, SortedSet<String>> users = new HashMap<>();
            Map<String, String> owners = new HashMap<>();

            references.forEach((reference, from) -> {
                String className = reference.className();
                boolean wholeClass = goneClasses.contains(className);
                String parent = wholeClass ? packageOf(className) : className;
                gone.computeIfAbsent(parent, key -> new TreeSet<>()).add(wholeClass ? simpleName(className) : reference.memberName());
                users.computeIfAbsent(parent, key -> new TreeSet<>()).addAll(from);
                owners.putIfAbsent(parent, ownerOf(className));
            });

            gone.forEach((parent, names) -> section.warnings.add(String.format("uses %s.%s, which %s does not have (in %s)", parent,
                    names.size() == 1 ? names.iterator().next() : "{" + shown(names, NAMES_SHOWN) + "}", owners.get(parent),
                    shown(users.get(parent).stream().map(ModReport::simpleName).toList(), USERS_SHOWN))));
        });

        return sections;
    }

    /** Mixin does not say whose mixin it was if a class is missing: the mod that uses the missing class. */
    private String culprit(String className, String error) {
        Matcher gone = MISSING_CLASS.matcher(error);

        if (gone.find()) {
            Missing wanted = new Missing(gone.group(1).replace('/', '.'), null);
            for (Map.Entry<String, SortedMap<Missing, SortedSet<String>>> entry : missing.entrySet()) {
                if (entry.getValue().containsKey(wanted)) return entry.getKey();
            }
        }

        return modules.get(className);
    }

    private String title(String module) {
        LoadedMods.Mod mod = mods.in(module);
        if (mod == null) return module == null ? "(unknown)" : module;
        return String.format("%s %s (%s, %s)", mod.name(), mod.version(), mod.loader(), mod.file());
    }

    private static String shown(Collection<String> names, int limit) {
        String shown = names.stream().limit(limit).collect(Collectors.joining(", "));
        return names.size() > limit ? shown + " and " + (names.size() - limit) + " more" : shown;
    }

    private static String simpleName(String className) {
        return className.substring(className.lastIndexOf('.') + 1);
    }
}
