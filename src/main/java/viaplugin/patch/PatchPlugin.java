package viaplugin.patch;

/**
 * Plugin selector of a patch.
 *
 * @param name    plugin name pattern (exact or {@code *}/{@code ?} glob); never empty
 * @param version plugin version pattern (exact or glob); defaults to {@code *}
 * @param sha256  optional lowercase SHA-256 pin of the plugin JAR; empty means "any"
 */
public record PatchPlugin(String name, String version, String sha256) {
    public PatchPlugin {
        name = name == null ? "" : name;
        version = version == null || version.isBlank() ? "*" : version;
        sha256 = sha256 == null ? "" : sha256.toLowerCase(java.util.Locale.ROOT);
    }
}
