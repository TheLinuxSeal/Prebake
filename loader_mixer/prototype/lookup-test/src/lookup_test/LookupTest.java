package lookup_test;

import net.fabricmc.api.ModInitializer;
import net.minecraft.class_2378;
import net.minecraft.class_2960;
import net.minecraft.class_7923;

/**
 * A Fabric mod that asks for other mods' blocks and items while it starts: -Dlookup_test.ids=item/create:wrench,...
 * With -Dlookup_test.fail=true it then fails. Compiled against stubs with Fabric's (intermediary) names.
 */
public class LookupTest implements ModInitializer {
    @Override
    public void onInitialize() {
        for (String entry : System.getProperty("lookup_test.ids", "").split(",")) {
            if (entry.isEmpty()) continue;
            String[] parts = entry.split("[/:]", 3);
            class_2378<?> registry = parts[0].equals("block") ? class_7923.field_41175 : class_7923.field_41178; // BLOCK : ITEM
            class_2960 id = class_2960.method_60655(parts[1], parts[2]);
            Object value = registry.method_10223(id); // get
            System.out.println("[lookup-test] " + entry + " = " + value + " (" + (value == null ? null : value.getClass().getName())
                    + "), containsKey " + registry.method_10250(id));
        }
        if (Boolean.getBoolean("lookup_test.fail")) throw new IllegalStateException("lookup_test fails on purpose");
    }
}
