plugins {
    java
}

group = "graalmc"
version = "0.1.0-SNAPSHOT"

val fabricLoaderVersion = providers.gradleProperty("fabricLoaderVersion").get()
val spongeMixinVersion = providers.gradleProperty("spongeMixinVersion").get()
val asmVersion = providers.gradleProperty("asmVersion").get()
val junitVersion = providers.gradleProperty("junitVersion").get()
val graalvmSdkVersion = providers.gradleProperty("graalvmSdkVersion").get()
val fabricApiBaseVersion = providers.gradleProperty("fabricApiBaseVersion").get()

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
    // Only for graalmc.nativeimage, which only native-image loads.
    compileOnly("org.graalvm.sdk:nativeimage:$graalvmSdkVersion")
    compileOnly("net.fabricmc.fabric-api:fabric-api-base:$fabricApiBaseVersion") {
        isTransitive = false
    }

    testImplementation("net.fabricmc:sponge-mixin:$spongeMixinVersion") { isTransitive = false }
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

tasks.jar {
    archiveFileName = "graalmc.jar"
    manifest {
        attributes(
            "Main-Class" to "graalmc.cli.Main",
            "Premain-Class" to "graalmc.baker.DefinedClassRecorder",
            "Implementation-Title" to "GraalMC",
            "Implementation-Version" to project.version,
        )
    }
}

tasks.test {
    useJUnitPlatform()
}

// The client benchmark mod (bench-mod/, see its README section). Not part of graalmc.jar. It compiles against the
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
    // Minecraft 26.x class files need a Java 25 compiler to read; the mod itself targets 21 like graalmc.jar.
    javaCompiler = javaToolchains.compilerFor { languageVersion = JavaLanguageVersion.of(25) }
    options.compilerArgs.add("-Xlint:-classfile")
}

tasks.register<Jar>("benchMod") {
    description = "Builds the client benchmark mod into the mods folder of -PclientDir (default run/client)."
    group = "build"
    from(benchModSources.output)
    archiveFileName = "graalmc-bench.jar"
    destinationDirectory = benchClientDir.map { it.dir("mods") }
}
