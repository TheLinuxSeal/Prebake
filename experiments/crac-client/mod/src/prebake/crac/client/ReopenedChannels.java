package prebake.crac.client;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.spi.FileSystemProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import net.minecraft.client.Minecraft;

/**
 * This CRaC JDK cannot reopen a FileChannel after a restore, and at the late checkpoint two kinds are open: the zip
 * file systems Fabric opens on the mod jars for their resources, and Minecraft's download log. Their channels are
 * closed before the checkpoint and, after the restore, new ones are put in the same fields.
 * (The zip file systems' fields need --add-opens jdk.zipfs/jdk.nio.zipfs=ALL-UNNAMED.)
 */
public final class ReopenedChannels {
    private record Entry(Object owner, Field field, Path path, OpenOption[] options) {}

    private static final List<Entry> closed = new ArrayList<>();

    private ReopenedChannels() {}

    public static void closeAll(Minecraft minecraft) {
        try {
            for (FileSystemProvider provider : FileSystemProvider.installedProviders()) {
                if (!provider.getScheme().equals("jar")) continue;
                Map<?, ?> filesystems = (Map<?, ?>) field(provider.getClass(), "filesystems").get(provider);
                List<Object> all;
                synchronized (filesystems) {
                    all = new ArrayList<>(filesystems.values());
                }
                for (Object fs : all) {
                    Field ch = field(fs.getClass(), "ch");
                    Path path = (Path) field(fs.getClass(), "zfpath").get(fs);
                    close(fs, ch, path, StandardOpenOption.READ);
                }
            }
            Object packSource = byType(minecraft, "net.minecraft.client.resources.server.DownloadedPackSource");
            Object queue = byType(packSource, "net.minecraft.client.resources.server.DownloadQueue");
            Object log = byType(queue, "net.minecraft.util.eventlog.JsonEventLog");
            Path logPath = ((Path) byType(queue, "java.nio.file.Path")).resolve("log.json");
            close(log, field(log.getClass(), "channel"), logPath, StandardOpenOption.WRITE, StandardOpenOption.READ, StandardOpenOption.CREATE);
        } catch (ReflectiveOperationException | IOException e) {
            throw new IllegalStateException("[prebake-crac] could not close the file channels", e);
        }
        Times.mark("closed " + closed.size() + " file channels for the checkpoint");
    }

    public static void reopenAll() {
        try {
            for (Entry e : closed) {
                SeekableByteChannel channel = e.field.getType() == FileChannel.class
                        ? FileChannel.open(e.path, e.options) : Files.newByteChannel(e.path, e.options);
                e.field.set(e.owner, channel);
            }
        } catch (ReflectiveOperationException | IOException e) {
            throw new IllegalStateException("[prebake-crac] could not reopen the file channels", e);
        }
        Times.mark("reopened " + closed.size() + " file channels");
        closed.clear();
    }

    private static void close(Object owner, Field field, Path path, OpenOption... options) throws ReflectiveOperationException, IOException {
        SeekableByteChannel channel = (SeekableByteChannel) field.get(owner);
        if (!(channel instanceof FileChannel) || !channel.isOpen()) return;
        channel.close();
        closed.add(new Entry(owner, field, path, options));
    }

    private static Field field(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException e) {
                // the superclass, then
            }
        }
        throw new NoSuchFieldException(type.getName() + "." + name);
    }

    private static Object byType(Object owner, String typeName) throws ReflectiveOperationException {
        for (Class<?> c = owner.getClass(); c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getType().getName().equals(typeName) && !java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    f.setAccessible(true);
                    return f.get(owner);
                }
            }
        }
        throw new NoSuchFieldException(owner.getClass().getName() + " has no " + typeName);
    }
}
