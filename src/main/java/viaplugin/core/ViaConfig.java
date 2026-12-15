package viaplugin.core;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Configuration shared by the Java agent and the Paper plugin.
 *
 * <p>Both sides load the same {@code plugins/ViaPlugin/config.yml}; the loader has no
 * dependency on Paper so it is safe to use during {@code premain}.</p>
 */
public final class ViaConfig {
    private final boolean agentEnabled;
    private final boolean cacheEnabled;
    private final int cacheMaxMb;
    private final boolean rewriteReflectiveClassNames;
    private final boolean logChanges;
    private final String language;
    private final Set<String> disabledPlugins;

    private ViaConfig(boolean agentEnabled, boolean cacheEnabled, int cacheMaxMb,
                      boolean rewriteReflectiveClassNames, boolean logChanges,
                      String language, Set<String> disabledPlugins) {
        this.agentEnabled = agentEnabled;
        this.cacheEnabled = cacheEnabled;
        this.cacheMaxMb = cacheMaxMb;
        this.rewriteReflectiveClassNames = rewriteReflectiveClassNames;
        this.logChanges = logChanges;
        this.language = language;
        this.disabledPlugins = Set.copyOf(disabledPlugins);
    }

    public static ViaConfig defaults() {
        return new ViaConfig(true, true, 256, true, false, "zh", Set.of());
    }

    /**
     * Loads config from {@code dataDir/config.yml}. Missing or malformed files fall back to
     * defaults for the affected field and never throw (the agent must not break server startup).
     */
    @SuppressWarnings("unchecked")
    public static ViaConfig load(Path dataDir) {
        Path file = dataDir.resolve("config.yml");
        if (!Files.isRegularFile(file)) {
            return defaults();
        }
        try {
            if (Files.size(file) > 256 * 1024) {
                return defaults();
            }
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            options.setMaxAliasesForCollections(20);
            options.setCodePointLimit(256 * 1024);
            Yaml yaml = new Yaml(new SafeConstructor(options));
            Object root;
            try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                root = yaml.load(reader);
            }
            if (!(root instanceof Map<?, ?> map)) {
                return defaults();
            }
            Map<String, Object> agent = section(map, "agent");
            Map<String, Object> plugins = section(map, "plugins");
            boolean enabled = bool(agent, "enabled", true);
            boolean cache = bool(agent, "cache", true);
            int maxMb = clampInt(agent, "cache-max-mb", 256, 8, 4096);
            boolean reflect = bool(agent, "rewrite-reflective-class-names", true);
            boolean log = bool(agent, "log-changes", false);
            String language = string(map, "language", "zh");
            Set<String> disabled = new LinkedHashSet<>();
            Object rawDisabled = plugins.get("disabled");
            if (rawDisabled instanceof List<?> list) {
                for (Object item : list) {
                    if (item != null) {
                        disabled.add(String.valueOf(item).toLowerCase(Locale.ROOT));
                    }
                }
            }
            return new ViaConfig(enabled, cache, maxMb, reflect, log, language, disabled);
        } catch (IOException | RuntimeException e) {
            return defaults();
        }
    }

    private static Map<String, Object> section(Map<?, ?> map, String key) {
        Object value = map.get(key);
        if (value instanceof Map<?, ?> nested) {
            Map<String, Object> result = new java.util.LinkedHashMap<>();
            for (Map.Entry<?, ?> e : nested.entrySet()) {
                if (e.getKey() != null) {
                    result.put(String.valueOf(e.getKey()), e.getValue());
                }
            }
            return result;
        }
        return Map.of();
    }

    private static boolean bool(Map<?, ?> map, String key, boolean fallback) {
        Object value = map.get(key);
        return value instanceof Boolean b ? b : fallback;
    }

    private static int clampInt(Map<?, ?> map, String key, int fallback, int min, int max) {
        Object value = map.get(key);
        if (value instanceof Number n) {
            return Math.max(min, Math.min(max, n.intValue()));
        }
        return fallback;
    }

    private static String string(Map<?, ?> map, String key, String fallback) {
        Object value = map.get(key);
        if (value == null) {
            return fallback;
        }
        String s = String.valueOf(value).trim().toLowerCase(Locale.ROOT);
        return s.isEmpty() ? fallback : s;
    }

    public boolean agentEnabled() {
        return agentEnabled;
    }

    public boolean cacheEnabled() {
        return cacheEnabled;
    }

    public int cacheMaxMb() {
        return cacheMaxMb;
    }

    public boolean rewriteReflectiveClassNames() {
        return rewriteReflectiveClassNames;
    }

    public boolean logChanges() {
        return logChanges;
    }

    public String language() {
        return language;
    }

    public Set<String> disabledPlugins() {
        return disabledPlugins;
    }

    public ViaConfig withDisabledPlugins(Set<String> names) {
        return new ViaConfig(agentEnabled, cacheEnabled, cacheMaxMb, rewriteReflectiveClassNames,
                logChanges, language, names);
    }

    public String toYaml() {
        List<String> disabled = new ArrayList<>(disabledPlugins);
        StringBuilder sb = new StringBuilder();
        sb.append("# ViaPlugin configuration\n");
        sb.append("# language: zh (Simplified Chinese) or en (English)\n");
        sb.append("language: ").append(language).append('\n');
        sb.append("agent:\n");
        sb.append("  enabled: ").append(agentEnabled).append('\n');
        sb.append("  cache: ").append(cacheEnabled).append('\n');
        sb.append("  cache-max-mb: ").append(cacheMaxMb).append('\n');
        sb.append("  rewrite-reflective-class-names: ").append(rewriteReflectiveClassNames).append('\n');
        sb.append("  log-changes: ").append(logChanges).append('\n');
        sb.append("plugins:\n");
        if (disabled.isEmpty()) {
            sb.append("  disabled: []\n");
        } else {
            sb.append("  disabled:\n");
            for (String name : disabled) {
                sb.append("    - ").append(name).append('\n');
            }
        }
        return sb.toString();
    }
}
