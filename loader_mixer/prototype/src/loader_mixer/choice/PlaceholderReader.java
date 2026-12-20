package loader_mixer.choice;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import cpw.mods.jarhandling.JarContents;
import cpw.mods.jarhandling.SecureJar;
import net.neoforged.fml.loading.moddiscovery.ModFile;
import net.neoforged.fml.loading.moddiscovery.ModFileParser;
import net.neoforged.fml.loading.moddiscovery.ModJarMetadata;
import net.neoforged.neoforgespi.language.IModFileInfo;
import net.neoforged.neoforgespi.locating.IModFile;
import net.neoforged.neoforgespi.locating.IModFileReader;
import net.neoforged.neoforgespi.locating.ModFileDiscoveryAttributes;

/**
 * Marks NeoForge mods that are left out, but inside of a jar that is used, as placeholders. Connector then loads the
 * Fabric mod with the same ID, and NeoForge drops the placeholder, because Connector makes it the older version.
 */
public final class PlaceholderReader implements IModFileReader {
    private static final String METADATA = "META-INF/neoforge.mods.toml";
    /** Set by {@link ChoiceLocator}, which runs before any jar is read. */
    static volatile Set<String> leftOut = Set.of();

    @Override
    public int getPriority() {
        return HIGHEST_SYSTEM_PRIORITY + 1;
    }

    @Override
    public IModFile read(JarContents jar, ModFileDiscoveryAttributes attributes) {
        Optional<URI> file = leftOut.isEmpty() ? Optional.empty() : jar.findFile(METADATA);
        if (file.isEmpty()) return null;
        List<String> ids;

        try (InputStream in = Files.newInputStream(Path.of(file.get()))) {
            ids = Jar.neoForgeIds(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        if (ids.isEmpty() || !leftOut.containsAll(ids)) return null;
        ModJarMetadata metadata = new ModJarMetadata(jar);
        ModFile mod = new ModFile(SecureJar.from(jar, metadata), PlaceholderReader::placeholder, attributes.withReader(this));
        metadata.setModFile(mod);
        return mod;
    }

    private static IModFileInfo placeholder(IModFile file) {
        IModFileInfo info = ModFileParser.modsTomlParser(file);

        return (IModFileInfo) Proxy.newProxyInstance(PlaceholderReader.class.getClassLoader(), new Class<?>[] {IModFileInfo.class}, (proxy, method, args) -> {
            if (method.getName().equals("getFileProperties")) return Map.of(Jar.PLACEHOLDER, true);

            try {
                return method.invoke(info, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    @Override
    public String toString() {
        return "loader mixer";
    }
}
