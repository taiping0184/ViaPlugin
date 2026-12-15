package viaplugin.scan;

import viaplugin.core.ViaConstants;

/**
 * Safety limits applied while scanning an untrusted plugin JAR.
 *
 * <p>Defaults derive from {@link ViaConstants}. Use the {@code with*} methods to derive
 * tighter limits (e.g. in tests) while keeping the remaining defaults.</p>
 *
 * @param maxJarBytes           maximum plugin JAR file size
 * @param maxZipEntries         maximum number of entries in the plugin JAR (and in each nested JAR)
 * @param maxUncompressedBytes  maximum sum of declared/actual uncompressed bytes for the plugin JAR
 * @param maxClassBytes         maximum size of a single class file
 * @param maxCompressionRatio   maximum uncompressed/compressed ratio per entry (e.g. 100 for 100:1)
 * @param maxNestedDepth        maximum nested-JAR depth (1 = JAR directly inside plugin, 2 = JAR inside that JAR, ...)
 * @param maxNestedJarBytes     maximum size of a single nested JAR entry
 * @param maxNestedTotalBytes   maximum total decompressed bytes consumed by nested JAR scanning
 * @param maxMetadataBytes      maximum size of a {@code plugin.yml} / {@code paper-plugin.yml} descriptor
 */
public record ScanLimits(
        long maxJarBytes,
        int maxZipEntries,
        long maxUncompressedBytes,
        int maxClassBytes,
        int maxCompressionRatio,
        int maxNestedDepth,
        long maxNestedJarBytes,
        long maxNestedTotalBytes,
        int maxMetadataBytes) {

    public static final int DEFAULT_MAX_NESTED_DEPTH = 2;
    public static final long DEFAULT_MAX_NESTED_JAR_BYTES = 64L * 1024 * 1024;
    public static final long DEFAULT_MAX_NESTED_TOTAL_BYTES = 256L * 1024 * 1024;
    public static final int DEFAULT_MAX_METADATA_BYTES = 1024 * 1024;
    public static final int DEFAULT_MAX_COMPRESSION_RATIO = 100;

    public ScanLimits {
        if (maxJarBytes <= 0) {
            throw new IllegalArgumentException("maxJarBytes must be positive");
        }
        if (maxZipEntries <= 0) {
            throw new IllegalArgumentException("maxZipEntries must be positive");
        }
        if (maxUncompressedBytes <= 0) {
            throw new IllegalArgumentException("maxUncompressedBytes must be positive");
        }
        if (maxClassBytes <= 0) {
            throw new IllegalArgumentException("maxClassBytes must be positive");
        }
        if (maxCompressionRatio <= 0) {
            throw new IllegalArgumentException("maxCompressionRatio must be positive");
        }
        if (maxNestedDepth < 0) {
            throw new IllegalArgumentException("maxNestedDepth must not be negative");
        }
        if (maxNestedJarBytes <= 0) {
            throw new IllegalArgumentException("maxNestedJarBytes must be positive");
        }
        if (maxNestedTotalBytes < 0) {
            throw new IllegalArgumentException("maxNestedTotalBytes must not be negative");
        }
        if (maxMetadataBytes <= 0) {
            throw new IllegalArgumentException("maxMetadataBytes must be positive");
        }
    }

    /** Default limits derived from {@link ViaConstants}. */
    public static ScanLimits defaults() {
        return new ScanLimits(
                ViaConstants.MAX_PLUGIN_JAR_BYTES,
                ViaConstants.MAX_ZIP_ENTRIES,
                ViaConstants.MAX_ZIP_UNCOMPRESSED_BYTES,
                ViaConstants.MAX_CLASS_BYTES,
                DEFAULT_MAX_COMPRESSION_RATIO,
                DEFAULT_MAX_NESTED_DEPTH,
                DEFAULT_MAX_NESTED_JAR_BYTES,
                DEFAULT_MAX_NESTED_TOTAL_BYTES,
                DEFAULT_MAX_METADATA_BYTES);
    }

    public ScanLimits withMaxJarBytes(long value) {
        return new ScanLimits(value, maxZipEntries, maxUncompressedBytes, maxClassBytes, maxCompressionRatio,
                maxNestedDepth, maxNestedJarBytes, maxNestedTotalBytes, maxMetadataBytes);
    }

    public ScanLimits withMaxZipEntries(int value) {
        return new ScanLimits(maxJarBytes, value, maxUncompressedBytes, maxClassBytes, maxCompressionRatio,
                maxNestedDepth, maxNestedJarBytes, maxNestedTotalBytes, maxMetadataBytes);
    }

    public ScanLimits withMaxUncompressedBytes(long value) {
        return new ScanLimits(maxJarBytes, maxZipEntries, value, maxClassBytes, maxCompressionRatio,
                maxNestedDepth, maxNestedJarBytes, maxNestedTotalBytes, maxMetadataBytes);
    }

    public ScanLimits withMaxClassBytes(int value) {
        return new ScanLimits(maxJarBytes, maxZipEntries, maxUncompressedBytes, value, maxCompressionRatio,
                maxNestedDepth, maxNestedJarBytes, maxNestedTotalBytes, maxMetadataBytes);
    }

    public ScanLimits withMaxCompressionRatio(int value) {
        return new ScanLimits(maxJarBytes, maxZipEntries, maxUncompressedBytes, maxClassBytes, value,
                maxNestedDepth, maxNestedJarBytes, maxNestedTotalBytes, maxMetadataBytes);
    }

    public ScanLimits withMaxNestedDepth(int value) {
        return new ScanLimits(maxJarBytes, maxZipEntries, maxUncompressedBytes, maxClassBytes, maxCompressionRatio,
                value, maxNestedJarBytes, maxNestedTotalBytes, maxMetadataBytes);
    }

    public ScanLimits withMaxNestedJarBytes(long value) {
        return new ScanLimits(maxJarBytes, maxZipEntries, maxUncompressedBytes, maxClassBytes, maxCompressionRatio,
                maxNestedDepth, value, maxNestedTotalBytes, maxMetadataBytes);
    }

    public ScanLimits withMaxNestedTotalBytes(long value) {
        return new ScanLimits(maxJarBytes, maxZipEntries, maxUncompressedBytes, maxClassBytes, maxCompressionRatio,
                maxNestedDepth, maxNestedJarBytes, value, maxMetadataBytes);
    }

    public ScanLimits withMaxMetadataBytes(int value) {
        return new ScanLimits(maxJarBytes, maxZipEntries, maxUncompressedBytes, maxClassBytes, maxCompressionRatio,
                maxNestedDepth, maxNestedJarBytes, maxNestedTotalBytes, value);
    }
}
