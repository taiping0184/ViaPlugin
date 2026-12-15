package viaplugin.cache;

/**
 * Result of {@link TransformCache#cleanupExpired(java.time.Duration)}.
 *
 * @param removedEntries   number of expired entries removed
 * @param freedBytes       total payload bytes of the removed entries
 * @param remainingEntries number of entries still present after cleanup
 * @param remainingBytes   total payload bytes still present after cleanup
 */
public record CleanupResult(int removedEntries, long freedBytes, int remainingEntries, long remainingBytes) {
}
