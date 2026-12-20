plugins {
    java
}

group = "prebake"
// Release builds pass -PprebakeVersion=<tag without the v> (see .github/workflows/build.yml).
version = providers.gradleProperty("prebakeVersion").getOrElse("0.1.0-SNAPSHOT")

val fabricLoaderVersion = providers.gradleProperty("fabricLoaderVersion").get()
val spongeMixinVersion = providers.gradleProperty("spongeMixinVersion").get()
val asmVersion = providers.gradleProperty("asmVersion").get()
val junitVersion = providers.gradleProperty("junitVersion").get()
val graalvmSdkVersion = providers.gradleProperty("graalvmSdkVersion").get()
val fabricApiBaseVersion = providers.gradleProperty("fabricApiBaseVersion").get()
val slf4jVersion = providers.gradleProperty("slf4jVersion").get()

repositories {
    maven("https://maven.fabricmc.net/") {
        name = "Fabric"
        content {
            includeGroup("net.fabricmc")
            includeGroup("net.fabricmc.fabric-api")
        }
    }
    mavenCentral()
}

dependencies {
    // Everything Fabric-related is provided by the server install at bake/run time.
    compileOnly("net.fabricmc:fabric-loader:$fabricLoaderVersion")
    compileOnly("net.fabricmc:sponge-mixin:$spongeMixinVersion")
    compileOnly("org.ow2.asm:asm:$asmVersion")
    compileOnly("org.ow2.asm:asm-tree:$asmVersion")
    compileOnly("org.ow2.asm:asm-commons:$asmVersion")
    // Only for prebake.nativeimage, which only native-image loads.
    compileOnly("org.graalvm.sdk:nativeimage:$graalvmSdkVersion")
    compileOnly("net.fabricmc.fabric-api:fabric-api-base:$fabricApiBaseVersion") {
        isTransitive = false
    }

    testImplementation("net.fabricmc:sponge-mixin:$spongeMixinVersion") { isTransitive = false }
    // The agent's tests patch Fabric's real Knot main classes.
    testImplementation("net.fabricmc:fabric-loader:$fabricLoaderVersion") { isTransitive = false }
    testRuntimeOnly("org.slf4j:slf4j-api:$slf4jVersion")
    testImplementation("org.ow2.asm:asm:$asmVersion")
    testImplementation("org.ow2.asm:asm-tree:$asmVersion")
    testImplementation("org.ow2.asm:asm-commons:$asmVersion")
    testImplementation(platform("org.junit:junit-bom:$junitVersion"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    // Minecraft 1.20.5–1.21.x needs Java 21, 26.x needs Java 25: target the lower one.
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 21
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Xlint:-processing", "-Xlint:-options"))
}

// Classes that need Java 22+ (the Foreign Function API), in META-INF/versions/22 of the multi-release jar. Each one
// replaces a class of the same name in src/main/java, which older Java versions load instead.
val java22 = sourceSets.create("java22") {
    java.setSrcDirs(listOf("src/main/java22"))
    compileClasspath += sourceSets.main.get().output
}

tasks.named<JavaCompile>("compileJava22Java") {
    javaCompiler = javaToolchains.compilerFor { languageVersion = JavaLanguageVersion.of(25) }
    options.release = 22
}

// What runs in the game, next to a loader that is a guest there (prebake.modlist.GuestLoader). A bake puts this jar
// into the game; nothing else has these classes on its class path, and they cannot use the rest of Prebake.
val guest = sourceSets.create("guest") {
    java.setSrcDirs(listOf("src/guest/java"))
    compileClasspath += configurations.compileClasspath.get()
}
dependencies {
    "guestCompileOnly"("org.slf4j:slf4j-api:$slf4jVersion") // the game's log
}
val guestJar = tasks.register<Jar>("guestJar") {
    archiveFileName = "fabric.jar"
    destinationDirectory = layout.buildDirectory.dir("guest/prebake/guest")
    from(guest.output)
}
val guestResource = files(layout.buildDirectory.dir("guest")) { builtBy(guestJar) }

tasks.jar {
    archiveFileName = "prebake.jar"
    from(guestResource)
    into("META-INF/versions/22") { from(java22.output) }
    into("META-INF") { from("LICENSE", "NOTICE") }
    manifest {
        attributes(
            "Main-Class" to "prebake.cli.Main",
            // -javaagent:prebake.jar in a game launch; the bake JVM uses it as -javaagent:prebake.jar=bake.
            "Premain-Class" to "prebake.agent.Agent",
            "Can-Retransform-Classes" to "true", // prebake.neoforge.ModuleGraph
            "Multi-Release" to "true",
            "Implementation-Title" to "Prebake",
            "Implementation-Version" to project.version,
        )
    }
}

sourceSets.test {
    compileClasspath += guest.output
    runtimeClasspath += guest.output + guestResource
}

tasks.test {
    useJUnitPlatform()
}

// The client benchmark mod (bench-mod/, see its README section). Not part of prebake.jar. It compiles against the
// game and Fabric Loader of a client install from scripts/setup-test-client.sh; 26.x is not obfuscated, so no
// remapping is needed. `./gradlew benchMod [-PclientDir=run/client]` puts it in that install's mods folder.
val benchClientDir = providers.gradleProperty("clientDir").orElse("run/client").map { layout.projectDirectory.dir(it) }
val benchModSources = sourceSets.create("benchMod") {
    java.setSrcDirs(listOf("bench-mod/src/main/java"))
    resources.setSrcDirs(listOf("bench-mod/src/main/resources"))
}

dependencies {
    "benchModCompileOnly"(files(benchClientDir.map { dir ->
        fileTree(dir) { include("libraries/**/*.jar", "versions/*/*.jar") }
    }))
}

tasks.named<JavaCompile>("compileBenchModJava") {
    // Minecraft 26.x class files need a Java 25 compiler to read; the mod itself targets 21 like prebake.jar.
    javaCompiler = javaToolchains.compilerFor { languageVersion = JavaLanguageVersion.of(25) }
    options.compilerArgs.add("-Xlint:-classfile")
}

tasks.register<Jar>("benchMod") {
    description = "Builds the client benchmark mod into the mods folder of -PclientDir (default run/client)."
    group = "build"
    from(benchModSources.output)
    archiveFileName = "prebake-bench.jar"
    destinationDirectory = benchClientDir.map { it.dir("mods") }
}
