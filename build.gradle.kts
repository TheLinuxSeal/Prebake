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
