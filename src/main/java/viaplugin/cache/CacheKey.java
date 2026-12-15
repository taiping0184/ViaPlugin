package viaplugin.cache;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;

/**
 * Complete identity of one cached transformed class. Every field that can affect the
 * transformed output is part of the key, including the original plugin hash, original
 * class hash, target server version/build, ViaPlugin version, mapping ruleset version,
 * and patch configuration digest.
 *
 * <p>On-disk file names are derived from {@link #id()} (SHA-256 over the canonical key
 * string), so user-controlled values such as class names never become path segments.</p>
 *
 * @param pluginSha256     lowercase SHA-256 of the original plugin JAR
 * @param className        dotted or internal class name (kept as supplied; hashed only)
 * @param classSha256      lowercase SHA-256 of the original class bytes
 * @param targetServer     target server version, e.g. {@code 26.1.2}
 * @param serverBuild      target server build identifier (may be empty)
 * @param pluginVersion    ViaPlugin version
 * @param rulesetVersion   mapping ruleset version
 * @param patchConfigDigest digest of the applied patch configuration (may be empty)
 */
public record CacheKey(
        String pluginSha256,
        String className,
        String classSha256,
        String targetServer,
        String serverBuild,
        String pluginVersion,
        int rulesetVersion,
        String patchConfigDigest) {

    /** Version of the cache key format; part of the hashed identity and stored metadata. */
    public static final int KEY_FORMAT_VERSION = 1;

    public CacheKey {
        pluginSha256 = Objects.requireNonNull(pluginSha256, "pluginSha256");
        className = Objects.requireNonNull(className, "className");
        classSha256 = Objects.requireNonNull(classSha256, "classSha256");
        targetServer = targetServer == null ? "" : targetServer;
        serverBuild = serverBuild == null ? "" : serverBuild;
        pluginVersion = pluginVersion == null ? "" : pluginVersion;
        patchConfigDigest = patchConfigDigest == null ? "" : patchConfigDigest;
        if (pluginSha256.isEmpty() || classSha256.isEmpty()) {
            throw new IllegalArgumentException("pluginSha256 and classSha256 must not be empty");
        }
        if (className.isEmpty()) {
            throw new IllegalArgumentException("className must not be empty");
        }
        if (rulesetVersion < 0) {
            throw new IllegalArgumentException("rulesetVersion must not be negative");
        }
    }

    /** Canonical string hashed to obtain {@link #id()}. Package-private for cache metadata tests. */
    String canonicalString() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("viaplugin-cache-key/").append(KEY_FORMAT_VERSION).append('\n');
        appendField(sb, "pluginSha256", pluginSha256);
        appendField(sb, "className", className);
        appendField(sb, "classSha256", classSha256);
        appendField(sb, "targetServer", targetServer);
        appendField(sb, "serverBuild", serverBuild);
        appendField(sb, "pluginVersion", pluginVersion);
        appendField(sb, "rulesetVersion", String.valueOf(rulesetVersion));
        appendField(sb, "patchConfigDigest", patchConfigDigest);
        return sb.toString();
    }

    private static void appendField(StringBuilder sb, String name, String value) {
        // Length-prefix every value so no combination of field values can collide with another.
        sb.append(name).append('=').append(value.length()).append(':').append(value).append('\n');
    }

    /** SHA-256 hex identifier used for cache file names. Always 64 lowercase hex characters. */
    public String id() {
        return sha256Hex(canonicalString());
    }

    /** Hex-encoded SHA-256 of the UTF-8 bytes of {@code value}. */
    public static String sha256Hex(String value) {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
        return hex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    /** Hex-encoded SHA-256 of {@code bytes}. */
    public static String sha256Hex(byte[] bytes) {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
        return hex(md.digest(bytes));
    }

    static String hex(byte[] digest) {
        char[] hexChars = "0123456789abcdef".toCharArray();
        char[] out = new char[digest.length * 2];
        for (int i = 0; i < digest.length; i++) {
            int v = digest[i] & 0xff;
            out[i * 2] = hexChars[v >>> 4];
            out[i * 2 + 1] = hexChars[v & 0x0f];
        }
        return new String(out);
    }
}
