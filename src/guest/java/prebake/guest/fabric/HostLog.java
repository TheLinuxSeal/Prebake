package prebake.guest.fabric;

import net.fabricmc.loader.impl.util.log.LogCategory;
import net.fabricmc.loader.impl.util.log.LogHandler;
import net.fabricmc.loader.impl.util.log.LogLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;

/** Fabric Loader's messages go into the game's log. Without this it would keep them until the game ends. */
final class HostLog implements LogHandler {
    private static final Logger LOG = LoggerFactory.getLogger("FabricLoader");

    @Override
    public void log(long time, LogLevel level, LogCategory category, String message, Throwable error, boolean fromReplay, boolean wasSuppressed) {
        LOG.atLevel(level(level)).setCause(error).log(message);
    }

    @Override
    public boolean shouldLog(LogLevel level, LogCategory category) {
        return LOG.isEnabledForLevel(level(level));
    }

    private static Level level(LogLevel level) {
        return switch (level) {
            case ERROR -> Level.ERROR;
            case WARN -> Level.WARN;
            case INFO -> Level.INFO;
            case DEBUG -> Level.DEBUG;
            case TRACE -> Level.TRACE;
        };
    }

    @Override
    public void close() {
    }
}
