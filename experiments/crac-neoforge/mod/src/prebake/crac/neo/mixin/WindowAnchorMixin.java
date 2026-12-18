package prebake.crac.neo.mixin;

import com.mojang.blaze3d.platform.Window;
import org.spongepowered.asm.mixin.Mixin;

/** Gives MovePlugin its call on the class that asks GLFW for an OpenGL version ({@link prebake.crac.neo.WindowHints}). */
@Mixin(Window.class)
public abstract class WindowAnchorMixin {
}
