package viaplugin.agent;

import viaplugin.core.PluginFiles;
import viaplugin.core.TransformState;
import viaplugin.core.ViaConfig;
import viaplugin.core.ViaConstants;

import java.io.File;
import java.lang.instrument.Instrumentation;
import java.net.URI;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * JVM agent entry point.
 *
 * <p>Installation: {@code java -javaagent:plugins/ViaPlugin.jar -jar paper-26.1.2.jar nogui}.
 * The agent prepares bytecode transformation before Paper's main method starts, so plugin
 * classes are converted before their class loaders define them. The same JAR is also the
 * Paper plugin (plugin.yml + ViaPluginPlugin) used for management commands.</p>
 */
public final class ViaAgent {
    private static volatile Instrumentation instrumentation;
    private static volatile PluginClassTransformer transformer;

    private ViaAgent() {
    }

    public static void premain(String agentArgs, Instrumentation inst) {
        start(agentArgs, inst);
    }

    public static void agentmain(String agentArgs, Instrumentation inst) {
        start(agentArgs, inst);
    }

    private static synchronized void start(String agentArgs, Instrumentation inst) {
        instrumentation = inst;
        if (transformer != null) {
            return;
        }
        try {
            if (Boolean.getBoolean("viaplugin.agent.disabled") || "true".equalsIgnoreCase(option(agentArgs, "disabled"))) {
                System.err.println("[ViaPlugin-Agent] Agent transformation disabled by configuration.");
                return;
            }
            Path agentJar = locateAgentJar();
            Path pluginsDir = resolvePluginsDir(agentArgs, agentJar);
            Path dataDir = resolveDataDir(agentArgs, pluginsDir);
            ViaConfig config = ViaConfig.load(dataDir);
            TransformState state = TransformState.load(dataDir);
            if (!config.agentEnabled()) {
                System.err.println("[ViaPlugin-Agent] Agent disabled via config.yml (agent.enabled=false). Plugins will load unmodified.");
            }
            Set<String> sanitized = new LinkedHashSet<>();
            for (String name : new LinkedHashSet<String>() {{
                addAll(config.disabledPlugins());
                addAll(state.disabled());
            }}) {
                String clean = sanitizePluginName(name);
                if (clean != null) {
                    sanitized.add(clean);
                }
            }
            ViaConfig effectiveConfig = config.withDisabledPlugins(sanitized);
            AgentRuntime runtime = new AgentRuntime(agentJar, pluginsDir, dataDir, effectiveConfig, state);
            AgentRuntime.install(runtime);
            PluginClassTransformer t = new PluginClassTransformer(runtime);
            transformer = t;
            inst.addTransformer(t, false);
            runtime.log("ViaPlugin agent " + ViaConstants.VERSION + " active for Paper " + ViaConstants.TARGET_SERVER
                    + "; pluginsDir=" + pluginsDir + "; cache=" + effectiveConfig.cacheEnabled()
                    + " (" + effectiveConfig.cacheMaxMb() + " MB); disabled=" + sanitized);
        } catch (Throwable t) {
            // Never prevent the server from booting because the compatibility agent failed to initialize.
            System.err.println("[ViaPlugin-Agent] Initialization failed; server will continue without transformations: "
                    + t.getClass().getName() + ": " + t.getMessage());
        }
    }

    private static Path locateAgentJar() {
        try {
            URI uri = ViaAgent.class.getProtectionDomain().getCodeSource().getLocation().toURI();
            Path p = Path.of(uri).toAbsolutePath().normalize();
            return p;
        } catch (Exception e) {
            return null;
        }
    }

    private static Path resolvePluginsDir(String args, Path agentJar) {
        String arg = option(args, "pluginsDir");
        if (arg != null && !arg.isBlank()) {
            return Path.of(arg).toAbsolutePath().normalize();
        }
        String prop = System.getProperty("viaplugin.pluginsDir");
        if (prop != null && !prop.isBlank()) {
            return Path.of(prop).toAbsolutePath().normalize();
        }
        if (agentJar != null && agentJar.getParent() != null
                && agentJar.getParent().getFileName() != null
                && agentJar.getParent().getFileName().toString().equalsIgnoreCase("plugins")) {
            return agentJar.getParent();
        }
        return PluginFiles.pluginsDir();
    }

    private static Path resolveDataDir(String args, Path pluginsDir) {
        String arg = option(args, "dataDir");
        if (arg != null && !arg.isBlank()) {
            return Path.of(arg).toAbsolutePath().normalize();
        }
        String prop = System.getProperty("viaplugin.dataDir");
        if (prop != null && !prop.isBlank()) {
            return Path.of(prop).toAbsolutePath().normalize();
        }
        return PluginFiles.dataDir(pluginsDir);
    }

    private static String option(String args, String key) {
        if (args == null || args.isBlank()) {
            return null;
        }
        for (String part : args.split("[,;]")) {
            int eq = part.indexOf('=');
            if (eq > 0 && part.substring(0, eq).trim().equalsIgnoreCase(key)) {
                return part.substring(eq + 1).trim();
            }
        }
        return null;
    }

    private static String sanitizePluginName(String raw) {
        if (raw == null) {
            return null;
        }
        String name = raw.trim().toLowerCase(Locale.ROOT);
        if (name.isEmpty() || name.length() > 200 || name.contains("/") || name.contains("\\") || name.contains("..")) {
            return null;
        }
        if (!name.endsWith(".jar")) {
            name = name + ".jar";
        }
        return name;
    }
}
