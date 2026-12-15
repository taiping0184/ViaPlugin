package viaplugin.paper;

import java.lang.reflect.Method;

/**
 * Reflective bridge from the Paper plugin (loaded by Paper's isolated plugin class loader)
 * to the AgentRuntime instance loaded by the JVM system class loader from the javaagent JAR.
 *
 * <p>Paper's application class loader deliberately does not delegate to the system class
 * loader, so a direct static reference would load a second, isolated copy of the agent
 * classes inside the plugin and see no runtime state. Reflection with the system class
 * loader is the supported bridge and is verified by the isolated agent test.</p>
 */
final class AgentBridge {
    private static final String RUNTIME_CLASS = "viaplugin.agent.AgentRuntime";

    private final Object runtime;
    private final Method snapshotJson;
    private final Method pluginJson;
    private final Method clearPluginCache;
    private final Method clearCache;
    private final String error;

    private AgentBridge(Object runtime, Method snapshotJson, Method pluginJson, Method clearPluginCache,
                        Method clearCache, String error) {
        this.runtime = runtime;
        this.snapshotJson = snapshotJson;
        this.pluginJson = pluginJson;
        this.clearPluginCache = clearPluginCache;
        this.clearCache = clearCache;
        this.error = error;
    }

    static AgentBridge connect() {
        try {
            ClassLoader system = ClassLoader.getSystemClassLoader();
            Class<?> type = Class.forName(RUNTIME_CLASS, true, system);
            Method get = type.getMethod("get");
            Object runtime = get.invoke(null);
            if (runtime == null) {
                return new AgentBridge(null, null, null, null, null, "AgentRuntime.get() returned null");
            }
            Class<?> runtimeType = runtime.getClass();
            return new AgentBridge(runtime,
                    runtimeType.getMethod("snapshotJson"),
                    runtimeType.getMethod("pluginJson", String.class),
                    runtimeType.getMethod("clearPluginCache", String.class),
                    runtimeType.getMethod("clearCache"),
                    null);
        } catch (Throwable t) {
            return new AgentBridge(null, null, null, null, null, t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    boolean available() {
        return runtime != null;
    }

    String error() {
        return error;
    }

    String snapshotJson() {
        if (runtime == null) {
            return null;
        }
        try {
            Object value = snapshotJson.invoke(runtime);
            return value instanceof String s ? s : null;
        } catch (Throwable t) {
            return null;
        }
    }

    String pluginJson(String jarName) {
        if (runtime == null) {
            return null;
        }
        try {
            Object value = pluginJson.invoke(runtime, jarName);
            return value instanceof String s ? s : null;
        } catch (Throwable t) {
            return null;
        }
    }

    boolean clearPluginCache(String pluginSha256) {
        if (runtime == null) {
            return false;
        }
        try {
            Object value = clearPluginCache.invoke(runtime, pluginSha256);
            return value instanceof Boolean b && b;
        } catch (Throwable t) {
            return false;
        }
    }

    boolean clearCache() {
        if (runtime == null) {
            return false;
        }
        try {
            Object value = clearCache.invoke(runtime);
            return value instanceof Boolean b && b;
        } catch (Throwable t) {
            return false;
        }
    }
}
