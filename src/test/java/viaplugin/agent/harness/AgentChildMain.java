package viaplugin.agent.harness;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Child JVM entry point for the isolated javaagent test. This class is packaged into a
 * harness JAR that contains NO ViaPlugin main classes, so the agent's classes are loaded
 * exclusively by the JVM system class loader from the javaagent JAR. The bridge to the
 * agent runtime is intentionally reflective, exactly like the Paper plugin's AgentBridge.
 */
public final class AgentChildMain {
    private AgentChildMain() {
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> opts = parse(args);
        Path targetJar = Path.of(opts.get("target-jar")).toAbsolutePath().normalize();
        Path pluginJar = Path.of(opts.get("plugin-jar")).toAbsolutePath().normalize();
        String mode = opts.getOrDefault("mode", "with-agent");
        try {
            if (mode.equals("no-agent")) {
                runNoAgent(targetJar, pluginJar);
            } else {
                runWithAgent(targetJar, pluginJar);
            }
        } catch (Throwable t) {
            System.out.println("CHILD_FAILED=" + t);
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    private static void runNoAgent(Path targetJar, Path pluginJar) throws Exception {
        URLClassLoader targetLoader = new URLClassLoader(new URL[]{targetJar.toUri().toURL()},
                ClassLoader.getPlatformClassLoader());
        PluginClassLoader pluginLoader = new PluginClassLoader(new URL[]{pluginJar.toUri().toURL()}, targetLoader);
        try {
            Class<?> legacy = Class.forName("testplugin.LegacyPlugin", true, pluginLoader);
            Method run = legacy.getMethod("run");
            Object result = run.invoke(null);
            System.out.println("NO_AGENT_UNEXPECTED_SUCCESS=" + result);
            pluginLoader.close();
            System.exit(2);
        } catch (Throwable expected) {
            Throwable cause = expected instanceof InvocationTargetException ite && ite.getCause() != null ? ite.getCause() : expected;
            String text = cause.toString();
            if (text.contains("NoClassDefFoundError") || text.contains("ClassNotFoundException")) {
                System.out.println("NO_AGENT_FAILED_AS_EXPECTED=" + text);
            } else {
                System.out.println("NO_AGENT_FAILED_UNEXPECTED_REASON=" + text);
                cause.printStackTrace(System.out);
                pluginLoader.close();
                System.exit(3);
            }
        }
        pluginLoader.close();
    }

    private static void runWithAgent(Path targetJar, Path pluginJar) throws Exception {
        URLClassLoader targetLoader = new URLClassLoader(new URL[]{targetJar.toUri().toURL()},
                ClassLoader.getPlatformClassLoader());

        // 1. First load: remapped and written to the cache.
        String first = runLegacy(targetJar, pluginJar, targetLoader);
        if (!"legacy:ok".equals(first)) {
            throw new IllegalStateException("Legacy plugin returned " + first);
        }
        System.out.println("RESULT_LEGACY=" + first);

        // 2. Second isolated loader over the same plugin JAR: cache hit, same behavior.
        String second = runLegacy(targetJar, pluginJar, targetLoader);
        if (!"legacy:ok".equals(second)) {
            throw new IllegalStateException("Second legacy load returned " + second);
        }
        System.out.println("RESULT_LEGACY_SECOND=" + second);

        // 3. Reflection-only class: no class/member remapping, only legacy class-name string rewrite.
        PluginClassLoader reflectionLoader = new PluginClassLoader(new URL[]{pluginJar.toUri().toURL()}, targetLoader);
        Class<?> reflective = Class.forName("testplugin.ReflectivePlugin", true, reflectionLoader);
        String reflected = String.valueOf(reflective.getMethod("run").invoke(null));
        if (!"reflection:net.minecraft.nbt.CompoundTag".equals(reflected)) {
            throw new IllegalStateException("Reflection plugin returned " + reflected);
        }
        System.out.println("RESULT_REFLECTION=" + reflected);
        reflectionLoader.close();

        // 4. Plugin class with no legacy references must be left unchanged.
        PluginClassLoader plainLoader = new PluginClassLoader(new URL[]{pluginJar.toUri().toURL()}, targetLoader);
        Class<?> plain = Class.forName("testplugin.PlainPlugin", true, plainLoader);
        String plainResult = String.valueOf(plain.getMethod("run").invoke(null));
        if (!"plain:ok".equals(plainResult)) {
            throw new IllegalStateException("Plain plugin returned " + plainResult);
        }
        System.out.println("RESULT_PLAIN=" + plainResult);
        plainLoader.close();

        // 5. Concurrent class loading from multiple isolated plugin loaders.
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<String>> futures = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            futures.add(pool.submit((Callable<String>) () -> runLegacy(targetJar, pluginJar, targetLoader)));
        }
        boolean threadsOk = true;
        for (Future<String> f : futures) {
            String r = f.get();
            if (!"legacy:ok".equals(r)) {
                threadsOk = false;
                System.out.println("THREAD_BAD_RESULT=" + r);
            }
        }
        pool.shutdownNow();
        if (!threadsOk) {
            throw new IllegalStateException("Concurrent loads failed");
        }
        System.out.println("RESULT_THREADS=ok");

        // 6. Read the agent runtime snapshot via the system class loader (same bridge the Paper plugin uses).
        Class<?> runtimeClass = Class.forName("viaplugin.agent.AgentRuntime", true, ClassLoader.getSystemClassLoader());
        Object runtime = runtimeClass.getMethod("get").invoke(null);
        if (runtime == null) {
            throw new IllegalStateException("AgentRuntime.get() returned null");
        }
        String json = String.valueOf(runtimeClass.getMethod("snapshotJson").invoke(runtime));
        System.out.println("SNAPSHOT=" + json.replace('\n', ' ').replace('\r', ' '));
        System.out.println("CHILD_OK");
    }

    private static String runLegacy(Path targetJar, Path pluginJar, ClassLoader parent) throws Exception {
        PluginClassLoader loader = new PluginClassLoader(new URL[]{pluginJar.toUri().toURL()}, parent);
        try {
            Class<?> legacy = Class.forName("testplugin.LegacyPlugin", true, loader);
            return String.valueOf(legacy.getMethod("run").invoke(null));
        } finally {
            loader.close();
        }
    }

    private static Map<String, String> parse(String[] args) {
        Map<String, String> map = new HashMap<>();
        for (int i = 0; i + 1 < args.length; i += 2) {
            map.put(args[i].replaceFirst("^--", ""), args[i + 1]);
        }
        return map;
    }
}
