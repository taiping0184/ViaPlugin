package viaplugin.scan;

/**
 * Description of a nested/embedded JAR found inside a scanned plugin JAR.
 *
 * @param name       entry path of the nested JAR inside its parent (possibly containing further {@code !/} segments)
 * @param sha256     lowercase SHA-256 of the nested JAR bytes, or {@code null} if reading was refused by a limit
 * @param sizeBytes  size of the nested JAR entry in bytes (declared size if it was not read)
 * @param depth      1 for a JAR directly inside the plugin, 2 for a JAR inside that JAR, ...
 * @param entryCount number of zip entries inspected in the nested JAR
 * @param classCount number of class files scanned in the nested JAR (not counting deeper nested JARs)
 * @param scanned    {@code true} if the nested JAR was actually decompressed and inspected
 * @param note       non-empty explanation when the nested JAR was skipped, truncated, or malformed
 */
public record NestedJarInfo(
        String name,
        String sha256,
        long sizeBytes,
        int depth,
        int entryCount,
        int classCount,
        boolean scanned,
        String note) {
    public NestedJarInfo {
        name = name == null ? "" : name;
        note = note == null ? "" : note;
    }
}
