package viaplugin.agent.harness;

import java.net.URL;
import java.net.URLClassLoader;

/**
 * Minimal stand-in for Paper's plugin class loader. Its parent is the simulated server
 * loader, not the system loader, mirroring Paper's isolated class loader hierarchy.
 */
public final class PluginClassLoader extends URLClassLoader {
    static {
        ClassLoader.registerAsParallelCapable();
    }

    public PluginClassLoader(URL[] urls, ClassLoader parent) {
        super(urls, parent);
    }
}
