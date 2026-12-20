package net.neoforged.neoforgespi.locating;

/** A stand-in with the parts that Prebake uses, for {@code prebake.neoforge.ModSearchTest}. */
public record ModFileDiscoveryAttributes(IModFile parent) {
    public static final ModFileDiscoveryAttributes DEFAULT = new ModFileDiscoveryAttributes(null);

    public ModFileDiscoveryAttributes withParent(IModFile parent) {
        return new ModFileDiscoveryAttributes(parent);
    }
}
