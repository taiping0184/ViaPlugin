package viaplugin.patch;

/**
 * Identity of a plugin being considered for patch matching.
 *
 * @param name   plugin name (matched against the patch's {@code plugin.name} exact or glob)
 * @param version plugin version (matched against {@code plugin.version} exact or glob)
 * @param sha256 optional SHA-256 of the plugin JAR; required to match a patch that pins {@code plugin.sha256}
 */
public record PluginIdentity(String name, String version, String sha256) {
}
