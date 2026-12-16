package prebake.agent;

/** The mod loader of a launch the agent runs in. */
enum Loader {
    FABRIC("Fabric"),
    /** NeoForge 21.x for Minecraft 1.21.1: BootstrapLauncher, ModLauncher 11, FML 4 (see {@code prebake.neoforge}). */
    NEOFORGE("NeoForge");

    final String displayName;

    Loader(String displayName) {
        this.displayName = displayName;
    }

    /** What a launch the agent does not take over says: "starting with Fabric as usual". */
    String asUsual() {
        return "starting with " + displayName + " as usual";
    }
}
