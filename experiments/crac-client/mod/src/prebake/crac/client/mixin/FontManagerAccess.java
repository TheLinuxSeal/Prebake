package prebake.crac.client.mixin;

import java.util.List;
import java.util.Set;

import net.minecraft.client.gui.font.FontManager;
import net.minecraft.client.gui.font.FontSet;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(FontManager.class)
public interface FontManagerAccess {
    @Mutable
    @Accessor("missingFontSet")
    void prebake$setMissingFontSet(FontSet fontSet);

    @SuppressWarnings("rawtypes")
    @Invoker("createFontSet")
    FontSet prebake$createFontSet(Identifier id, List providers, Set options);
}
