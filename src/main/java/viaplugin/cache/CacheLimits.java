package viaplugin.cache;

/**
 * Size limits for {@link TransformCache}.
 *
 * @param maxEntryBytes maximum payload size of a single transformed-class entry in bytes
 * @param maxTotalBytes maximum total payload bytes stored in the cache; oldest entries are evicted to stay within this
 * @param maxEntries    maximum number of entries stored in the cache
 */
public record CacheLimits(long maxEntryBytes, long maxTotalBytes, int maxEntries) {
    public CacheLimits {
        if (maxEntryBytes <= 0) {
            throw new IllegalArgumentException("maxEntryBytes must be positive");
        }
        if (maxTotalBytes <= 0) {
            throw new IllegalArgumentException("maxTotalBytes must be positive");
        }
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
    }

    /** Default limits: 16 MiB per class, 512 MiB total, 100000 entries. */
    public static CacheLimits defaults() {
        return new CacheLimits(16L * 1024 * 1024, 512L * 1024 * 1024, 100_000);
    }

    public CacheLimits withMaxEntryBytes(long value) {
        return new CacheLimits(value, maxTotalBytes, maxEntries);
    }

    public CacheLimits withMaxTotalBytes(long value) {
        return new CacheLimits(maxEntryBytes, value, maxEntries);
    }

    public CacheLimits withMaxEntries(int value) {
        return new CacheLimits(maxEntryBytes, maxTotalBytes, value);
    }
}
