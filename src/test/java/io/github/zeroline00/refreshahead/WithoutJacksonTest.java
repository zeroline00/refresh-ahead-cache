package io.github.zeroline00.refreshahead;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

/**
 * Runs the application in a class loader that really has no Jackson. A filtering class loader is not enough:
 * the classes of the library would still be defined by the loader that can see Jackson.
 */
class WithoutJacksonTest {

    @Test
    void stringCachesWorkAndStructuresSayWhatIsMissing() throws Exception {
        URL[] classpath = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
            .map(File::new)
            .filter(file -> !file.getName().contains("jackson"))
            .map(WithoutJacksonTest::url)
            .toArray(URL[]::new);
        Thread thread = Thread.currentThread();
        ClassLoader original = thread.getContextClassLoader();
        try (var loader = new URLClassLoader(classpath, ClassLoader.getPlatformClassLoader())) {
            thread.setContextClassLoader(loader);
            var run = loader.loadClass(WithoutJacksonApp.class.getName()).getMethod("run");
            run.setAccessible(true);

            assertThat((String) run.invoke(null)).startsWith("text / ").contains("jackson-databind");
        }
        finally {
            thread.setContextClassLoader(original);
        }
    }

    private static URL url(File file) {
        try {
            return file.toURI().toURL();
        }
        catch (MalformedURLException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
