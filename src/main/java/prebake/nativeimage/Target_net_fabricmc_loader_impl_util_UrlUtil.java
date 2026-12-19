/*
 * Parts of this file are adapted from Fabric Loader's UrlUtil (changed for Prebake):
 *
 * Copyright 2016 FabricMC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package prebake.nativeimage;

import com.oracle.svm.core.annotate.Substitute;
import com.oracle.svm.core.annotate.TargetClass;
import prebake.runtime.RuntimeClassPath;
import java.net.URI;
import java.net.URL;
import java.nio.file.Path;
import net.fabricmc.loader.impl.util.UrlConversionException;
import net.fabricmc.loader.impl.util.UrlUtil;

/**
 * Code source lookups for a native image. Fabric Loader uses them to find its own jar (registered as the
 * {@code fabricloader} mod), the game provider's jar and its libraries; see the package documentation.
 */
@TargetClass(UrlUtil.class)
final class Target_net_fabricmc_loader_impl_util_UrlUtil {
    private Target_net_fabricmc_loader_impl_util_UrlUtil() {
    }

    @Substitute
    public static Path getCodeSource(Class<?> cls) {
        return RuntimeClassPath.locateClass(cls);
    }

    @Substitute
    public static Path getCodeSource(URL url, String localPath) throws UrlConversionException {
        try {
            switch (url.getProtocol()) {
                case "resource" -> {
                    // An embedded resource. The image was built from the class path, so the first entry that has
                    // the file is the one the JVM would have found.
                    Path source = RuntimeClassPath.locate(localPath);
                    if (source == null) throw new UrlConversionException("no class path entry contains " + localPath);
                    return source;
                }
                case "jar" -> {
                    String spec = url.getPath(); // file:/a/b.jar!/local/path
                    int separator = spec.indexOf("!/");
                    if (separator < 0) throw new UrlConversionException("not a jar entry URL: " + url);
                    return Path.of(new URI(spec.substring(0, separator)));
                }
                default -> {
                    // A file in a directory on the class path: the directory is the code source.
                    URI uri = url.toURI();
                    String path = uri.getPath();

                    if (!path.endsWith(localPath)) {
                        throw new UrlConversionException("Could not figure out code source for file '" + localPath + "' in URL '" + url + "'!");
                    }

                    String base = path.substring(0, path.length() - localPath.length());
                    return Path.of(new URI(uri.getScheme(), uri.getUserInfo(), uri.getHost(), uri.getPort(), base, uri.getQuery(), uri.getFragment()));
                }
            }
        } catch (UrlConversionException e) {
            throw e;
        } catch (Exception e) {
            throw new UrlConversionException(e);
        }
    }
}
