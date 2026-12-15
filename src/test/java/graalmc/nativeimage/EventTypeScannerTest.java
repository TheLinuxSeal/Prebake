package graalmc.nativeimage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

class EventTypeScannerTest {
    @Test
    void findsTypeArgumentsOfEventSignatures() {
        String constants = "\u0001junk"
                + "Lnet/fabricmc/fabric/api/event/Event<Lnet/fabricmc/fabric/api/event/lifecycle/v1/ServerTickEvents$EndTick;>;"
                + "\u0001Ljava/util/Map<Lfoo/Key;Lnet/fabricmc/fabric/api/event/Event<+Lfoo/Listener;>;>;"
                + "\u0001Lnet/fabricmc/fabric/api/event/Event<Lfoo/Generic<Ljava/lang/String;>;>;"
                + "\u0001Lnet/fabricmc/fabric/api/event/Event<TT;>;"
                + "\u0001Lnet/fabricmc/fabric/api/event/Event<*>;";
        Set<String> found = new TreeSet<>();
        EventTypeScanner.scanClass(constants.getBytes(StandardCharsets.UTF_8), found);
        assertEquals(Set.of("net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents$EndTick", "foo.Listener", "foo.Generic"), found);
    }
}
