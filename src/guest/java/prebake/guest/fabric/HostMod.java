package prebake.guest.fabric;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;
import net.fabricmc.loader.api.metadata.ContactInformation;
import net.fabricmc.loader.api.metadata.CustomValue;
import net.fabricmc.loader.api.metadata.ModDependency;
import net.fabricmc.loader.api.metadata.ModEnvironment;
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.fabricmc.loader.api.metadata.Person;

/** A mod of the base loader, as Fabric mods see it: they can ask if it is installed, and depend on it. */
record HostMod(String getId, Version getVersion, String getName, String getDescription, Collection<Person> getAuthors, String icon) implements ModMetadata {
    /** @param authors can be null, and {@code icon} too */
    static HostMod of(String id, String version, String name, String description, String authors, String icon) {
        return new HostMod(id, version(version), name, description, authors == null ? List.of() : List.of(new Author(authors)), icon);
    }

    private record Author(String getName) implements Person {
        @Override
        public ContactInformation getContact() {
            return ContactInformation.EMPTY;
        }
    }

    private static Version version(String version) {
        try {
            return Version.parse(version);
        } catch (VersionParsingException e) {
            return version("0.0.0"); // only an empty one
        }
    }

    /** Fabric Loader then leaves its classes to the game. */
    @Override
    public String getType() {
        return "builtin";
    }

    /** Fabric Loader does not expect other IDs from a built-in mod: it takes the mod twice, and stops. */
    @Override
    public Collection<String> getProvides() {
        return List.of();
    }

    @Override
    public ModEnvironment getEnvironment() {
        return ModEnvironment.UNIVERSAL;
    }

    @Override
    public Collection<ModDependency> getDependencies() {
        return List.of(); // the base loader has checked them
    }

    @Override
    public Collection<Person> getContributors() {
        return List.of();
    }

    @Override
    public ContactInformation getContact() {
        return ContactInformation.EMPTY;
    }

    @Override
    public Collection<String> getLicense() {
        return List.of();
    }

    @Override
    public Optional<String> getIconPath(int size) {
        return Optional.ofNullable(icon);
    }

    @Override
    public boolean containsCustomValue(String key) {
        return false;
    }

    @Override
    public CustomValue getCustomValue(String key) {
        return null;
    }

    @Override
    public Map<String, CustomValue> getCustomValues() {
        return Map.of();
    }

    @Override
    @Deprecated
    public boolean containsCustomElement(String key) {
        return false;
    }
}
