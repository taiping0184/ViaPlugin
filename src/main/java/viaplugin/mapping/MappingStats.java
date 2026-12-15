package viaplugin.mapping;

/**
 * Statistics about the loaded mapping data and remapping activity of an engine instance.
 *
 * @param dataVersion bundled mapping data version
 * @param targetClassCount classes in the 26.1.2 target index (server + paper-api + hierarchy closure)
 * @param targetMethodCount methods declared by indexed target classes
 * @param targetFieldCount fields declared by indexed target classes
 * @param sourceClassCount1111 source classes (spigot names) in the 1.21.11 mapping
 * @param sourceMethodCount1111 method mapping entries in the 1.21.11 mapping
 * @param sourceFieldCount1111 field mapping entries in the 1.21.11 mapping
 * @param sourceClassCount112 source classes (spigot names) in the 1.21.8 mapping
 * @param sourceMethodCount112 method mapping entries in the 1.21.8 mapping
 * @param sourceFieldCount112 field mapping entries in the 1.21.8 mapping
 * @param remapCalls number of {@code remapClass} calls
 * @param transformedClasses classes returned as TRANSFORMED
 * @param unchangedClasses classes returned as UNCHANGED
 * @param unsupportedClasses classes returned as UNSUPPORTED
 * @param referenceChanges total number of changed references reported across transformed classes
 */
public record MappingStats(String dataVersion, int targetClassCount, long targetMethodCount, long targetFieldCount,
        int sourceClassCount1111, long sourceMethodCount1111, long sourceFieldCount1111,
        int sourceClassCount112, long sourceMethodCount112, long sourceFieldCount112,
        long remapCalls, long transformedClasses, long unchangedClasses, long unsupportedClasses,
        long referenceChanges, java.util.Map<String, SourceCounts> sources) {

    /** Per-source-version mapping entry counts. */
    public record SourceCounts(int classes, long methods, long fields) {
    }
}
