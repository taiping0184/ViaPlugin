package viaplugin.scan;

import java.util.regex.Pattern;

/**
 * Recognizes string constants that look like old Minecraft/Bukkit version literals.
 * Kept deliberately narrow (1.7 - 1.21 and legacy {@code v1_21_R5}-style tokens) to
 * reduce false positives on arbitrary numeric strings.
 */
final class VersionHints {
    private static final Pattern OLD_MC_VERSION = Pattern.compile(
            "(?i)^v?(?:1\\.(?:[7-9]|1\\d|2[0-1])(?:\\.\\d{1,2})?|\\d{1,2}_\\d{1,2}_R\\d+)(?:-[A-Za-z0-9._-]+)?$");
    private static final Pattern R0_VERSION = Pattern.compile(
            "(?i)^v?1\\.[0-9]{1,2}(?:\\.[0-9]{1,2})?(?:-R[0-9]+(?:-SNAPSHOT)?)$");

    private VersionHints() {
    }

    static boolean isVersionLike(String s) {
        if (s == null || s.isEmpty() || s.length() > 80) {
            return false;
        }
        return OLD_MC_VERSION.matcher(s).matches() || R0_VERSION.matcher(s).matches();
    }
}
