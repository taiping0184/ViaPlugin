package viaplugin.patch;

import java.util.List;

/**
 * One validated local patch definition, with its effective enabled state (patch-file
 * {@code enabled} combined with local persisted overrides).
 *
 * @param id             unique patch id
 * @param description    human-readable description (may be empty)
 * @param plugin         plugin selector
 * @param serverVersions non-empty list of target server version exact strings or glob patterns
 * @param priority       higher priority wins over lower priority for overlapping symbols
 * @param enabled        effective enabled state
 * @param rules          validated rules in declaration order
 * @param sourceFile     file name the patch was loaded from
 */
public record PatchDefinition(
        String id,
        String description,
        PatchPlugin plugin,
        List<String> serverVersions,
        int priority,
        boolean enabled,
        List<PatchRule> rules,
        String sourceFile) {

    public PatchDefinition {
        id = id == null ? "" : id;
        description = description == null ? "" : description;
        serverVersions = serverVersions == null ? List.of() : List.copyOf(serverVersions);
        rules = rules == null ? List.of() : List.copyOf(rules);
        sourceFile = sourceFile == null ? "" : sourceFile;
    }

    /** Return a copy with a different effective enabled state. */
    public PatchDefinition withEnabled(boolean value) {
        return new PatchDefinition(id, description, plugin, serverVersions, priority, value, rules, sourceFile);
    }

    /**
     * Whether this patch is enabled and matches the identity and target server version.
     * Plugin name/version and server versions support exact values and {@code *}/{@code ?}
     * glob patterns; a non-empty {@code plugin.sha256} requires an equal identity SHA-256.
     */
    public boolean matches(PluginIdentity identity, String targetServerVersion) {
        if (!enabled || plugin == null || identity == null) {
            return false;
        }
        if (!PatchManager.globMatches(plugin.name(), identity.name())) {
            return false;
        }
        if (!PatchManager.globMatches(plugin.version(), identity.version())) {
            return false;
        }
        if (!plugin.sha256().isEmpty()) {
            if (identity.sha256() == null || !plugin.sha256().equalsIgnoreCase(identity.sha256())) {
                return false;
            }
        }
        String target = targetServerVersion == null ? "" : targetServerVersion;
        for (String allowed : serverVersions) {
            if ("*".equals(allowed) || PatchManager.globMatches(allowed, target)) {
                return true;
            }
        }
        return false;
    }
}
