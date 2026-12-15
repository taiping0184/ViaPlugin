package viaplugin.cache;

/**
 * Snapshot of cache counters.
 *
 * @param hits    successful {@code get} calls returning verified bytes
 * @param misses  {@code get} calls that found no entry
 * @param errors  corruption, tampering, refused writes, and I/O errors
 * @param entries number of cached entries currently present
 * @param bytes   total payload bytes of cached entries currently present
 */
public record CacheStats(long hits, long misses, long errors, int entries, long bytes) {
    /** Number of entries currently present (alias for {@link #entries()}). */
    public int entryCount() {
        return entries;
    }

    /** Total payload bytes currently present (alias for {@link #bytes()}). */
    public long totalBytes() {
        return bytes;
    }
}
