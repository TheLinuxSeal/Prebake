/**
 * Build-time support for compiling a baked server with GraalVM native-image ({@code graalmc native}).
 *
 * <p>Only native-image loads these classes: it picks up the {@code @TargetClass} substitutions on its class path
 * (graalmc.jar is on it, see {@code graalmc native}). On the JVM nothing refers to them, so the GraalVM SDK they
 * compile against need not be present.
 *
 * <p>The substitutions answer "which jar does this class or resource come from?". On the JVM, Fabric Loader asks
 * the class's protection domain or a resource URL. In a native image the protection domain points to the
 * executable, class files are not resources, and resource URLs ({@code resource:/...}) carry no origin, so these
 * look the name up on the class path the image was built from instead ({@link graalmc.runtime.RuntimeClassPath}).
 */
package graalmc.nativeimage;
