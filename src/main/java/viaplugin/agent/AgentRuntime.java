package viaplugin.agent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import viaplugin.core.PluginFiles;
import viaplugin.core.TransformState;
import viaplugin.core.ViaConfig;
import viaplugin.core.ViaConstants;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Agent-side state holder. Loaded by the JVM system class loader from the javaagent JAR.
 *
 * <p>The Paper plugin runs in Paper's isolated class loader hierarchy and cannot link
 * directly against this class; it uses {@code AgentBridge} reflection with the system
 * class loader. All public methods here are therefore part of a small reflective bridge
 * and must remain public and JSON/string based.</p>
 */
public final class AgentRuntime {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static volatile AgentRuntime instance;

    private final Instant startedAt = Instant.now();
    private final Path agentJar;
    private final Path pluginsDir;
    private final Path dataDir;
    private final Path cacheDir;
    private final Path logFile;
    private final ViaConfig config;
    private final TransformState state;
    private final Set<String> startupDisabled;
    private final AtomicLong cacheHits = new AtomicLong();
    private final AtomicLong cacheMisses = new AtomicLong();
    private final Map<String, PluginStats> plugins = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<String> recentLog = new ConcurrentLinkedQueue<>();
    private volatile boolean transformEnabled;

    AgentRuntime(Path agentJar, Path pluginsDir, Path dataDir, ViaConfig config, TransformState state) {
        this.agentJar = agentJar;
        this.pluginsDir = pluginsDir;
        this.dataDir = dataDir;
        this.cacheDir = dataDir.resolve("cache");
        this.logFile = dataDir.resolve("logs").resolve("agent.log");
        this.config = config;
        this.state = state;
        this.startupDisabled = state.disabled();
        this.transformEnabled = config.agentEnabled();
    }

    static void install(AgentRuntime runtime) {
        instance = runtime;
    }

    public static AgentRuntime get() {
        return instance;
    }

    public ViaConfig config() {
        return config;
    }

    public Path agentJar() {
        return agentJar;
    }

    public Path pluginsDir() {
        return pluginsDir;
    }

    public Path dataDir() {
        return dataDir;
    }

    public Path cacheDir() {
        return cacheDir;
    }

    public TransformState state() {
        return state;
    }

    public boolean transformEnabled() {
        return transformEnabled;
    }

    @SuppressWarnings("unused")
    public void setTransformEnabled(boolean enabled) {
        this.transformEnabled = enabled;
    }

    /** True when the jar is a plugin JAR this agent is allowed to transform. */
    public boolean shouldTransform(Path jar) {
        if (!transformEnabled || jar == null) {
            return false;
        }
        Path normalized = jar.toAbsolutePath().normalize();
        if (!normalized.startsWith(pluginsDir)) {
            return false;
        }
        if (agentJar != null && normalized.equals(agentJar.toAbsolutePath().normalize())) {
            return false;
        }
        if (PluginFiles.isViaPluginJar(normalized)) {
            return false;
        }
        String jarName = normalized.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        if (startupDisabled.contains(jarName) || config.disabledPlugins().contains(jarName)) {
            return false;
        }
        return normalized.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar");
    }

    public PluginStats statsFor(String jarName, String pluginSha) {
        return plugins.computeIfAbsent(jarName, key -> new PluginStats(key, pluginSha));
    }

    public void recordCache(boolean hit) {
        if (hit) {
            cacheHits.incrementAndGet();
        } else {
            cacheMisses.incrementAndGet();
        }
    }

    public void log(String message) {
        String line = "[" + Instant.now() + "] " + message;
        System.err.println("[ViaPlugin-Agent] " + message);
        recentLog.add(line);
        while (recentLog.size() > 500) {
            recentLog.poll();
        }
        try {
            synchronized (this) {
                Files.createDirectories(logFile.getParent());
                Files.writeString(logFile, line + System.lineSeparator(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        } catch (IOException ignored) {
            // Logging must never break server startup.
        }
    }

    /** Clears the on-disk transform cache entries for one original plugin SHA-256. */
    public boolean clearPluginCache(String pluginSha) {
        if (pluginSha == null || !pluginSha.matches("[0-9a-f]{64}")) {
            return false;
        }
        return AgentBytecodeCache.deleteByPluginSha(cacheDir, pluginSha);
    }

    /** Clears the entire ViaPlugin transform cache directory. */
    public boolean clearCache() {
        return AgentBytecodeCache.clearAll(cacheDir);
    }

    public String snapshotJson() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("agentLoaded", true);
        root.put("version", ViaConstants.VERSION);
        root.put("targetServer", ViaConstants.TARGET_SERVER);
        root.put("rulesetVersion", ViaConstants.RULESET_VERSION);
        root.put("transformerRevision", ViaConstants.TRANSFORMER_REVISION);
        root.put("transformEnabled", transformEnabled);
        root.put("cacheEnabled", config.cacheEnabled());
        root.put("reflectiveClassNamesEnabled", config.rewriteReflectiveClassNames());
        root.put("startedAt", startedAt.toString());
        root.put("agentJar", agentJar == null ? "" : agentJar.toString());
        root.put("pluginsDir", pluginsDir.toString());
        root.put("pluginsDisabledAtStartup", new ArrayList<>(startupDisabled));
        long examined = 0, transformed = 0, unchanged = 0, unsupported = 0, failures = 0, reflective = 0, bytes = 0;
        for (PluginStats stats : plugins.values()) {
            examined += stats.classesExamined.get();
            transformed += stats.classesTransformed.get();
            unchanged += stats.classesUnchanged.get();
            unsupported += stats.classesUnsupported.get();
            failures += stats.transformFailures.get();
            reflective += stats.reflectiveRewrites.get();
            bytes += stats.bytesWritten.get();
        }
        Map<String, Object> counters = new LinkedHashMap<>();
        counters.put("classesExamined", examined);
        counters.put("classesTransformed", transformed);
        counters.put("classesUnchanged", unchanged);
        counters.put("classesUnsupported", unsupported);
        counters.put("transformFailures", failures);
        counters.put("reflectiveStringRewrites", reflective);
        counters.put("transformedBytes", bytes);
        counters.put("cacheHits", cacheHits.get());
        counters.put("cacheMisses", cacheMisses.get());
        root.put("counters", counters);
        Map<String, Object> pluginMap = new LinkedHashMap<>();
        plugins.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(e -> pluginMap.put(e.getKey(), e.getValue().toMap()));
        root.put("plugins", pluginMap);
        return GSON.toJson(root);
    }

    public String pluginJson(String jarName) {
        if (jarName == null) {
            return null;
        }
        String key = jarName.toLowerCase(java.util.Locale.ROOT);
        if (!key.endsWith(".jar")) {
            key = key + ".jar";
        }
        PluginStats stats = plugins.get(key);
        if (stats == null) {
            for (Map.Entry<String, PluginStats> e : plugins.entrySet()) {
                if (e.getKey().equalsIgnoreCase(key)) {
                    stats = e.getValue();
                    break;
                }
            }
        }
        return stats == null ? null : GSON.toJson(stats.toMap());
    }

    /** JSON-serializable per-plugin counters. */
    public static final class PluginStats {
        final String jarName;
        volatile String pluginSha256;
        final AtomicLong classesExamined = new AtomicLong();
        final AtomicLong classesTransformed = new AtomicLong();
        final AtomicLong classesUnchanged = new AtomicLong();
        final AtomicLong classesUnsupported = new AtomicLong();
        final AtomicLong transformFailures = new AtomicLong();
        final AtomicLong cacheHits = new AtomicLong();
        final AtomicLong cacheMisses = new AtomicLong();
        final AtomicLong reflectiveRewrites = new AtomicLong();
        final AtomicLong bytesWritten = new AtomicLong();
        final List<Map<String, Object>> issues = java.util.Collections.synchronizedList(new ArrayList<>());
        final List<String> unsupportedClasses = java.util.Collections.synchronizedList(new ArrayList<>());
        private static final int MAX_RECORDED = 100;

        PluginStats(String jarName, String pluginSha256) {
            this.jarName = jarName;
            this.pluginSha256 = pluginSha256;
        }

        public String jarName() {
            return jarName;
        }

        public String pluginSha256() {
            return pluginSha256;
        }

        void setPluginSha256(String sha) {
            if (sha != null) {
                this.pluginSha256 = sha;
            }
        }

        void addIssue(Map<String, Object> issue, String className) {
            synchronized (issues) {
                if (issues.size() < MAX_RECORDED) {
                    issues.add(issue);
                }
            }
            synchronized (unsupportedClasses) {
                if (unsupportedClasses.size() < MAX_RECORDED && !unsupportedClasses.contains(className)) {
                    unsupportedClasses.add(className);
                }
            }
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("jarName", jarName);
            m.put("pluginSha256", pluginSha256);
            m.put("classesExamined", classesExamined.get());
            m.put("classesTransformed", classesTransformed.get());
            m.put("classesUnchanged", classesUnchanged.get());
            m.put("classesUnsupported", classesUnsupported.get());
            m.put("transformFailures", transformFailures.get());
            m.put("cacheHits", cacheHits.get());
            m.put("cacheMisses", cacheMisses.get());
            m.put("reflectiveStringRewrites", reflectiveRewrites.get());
            m.put("transformedBytes", bytesWritten.get());
            List<Map<String, Object>> copy;
            synchronized (issues) {
                copy = new ArrayList<>(issues);
            }
            m.put("issues", copy);
            return m;
        }
    }
}
