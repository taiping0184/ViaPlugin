package viaplugin.cache;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TransformCacheTest {
    @TempDir
    Path tempDir;

    private static byte[] payload(int size, int seed) {
        byte[] out = new byte[size];
        for (int i = 0; i < size; i++) {
            out[i] = (byte) ((i * 31 + seed) & 0xff);
        }
        return out;
    }

    private static Path pluginJar(Path dir, String name, byte[] content) throws IOException {
        Path p = dir.resolve(name);
        Files.write(p, content);
        return p;
    }

    private static List<String> fileNames(Path dir) throws IOException {
        List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path p : stream) {
                names.add(p.getFileName().toString());
            }
        }
        return names;
    }

    private static void setOldMtime(Path cacheDir, CacheKey key, long millisAgo) throws IOException {
        long t = System.currentTimeMillis() - millisAgo;
        Files.setLastModifiedTime(cacheDir.resolve(key.id() + ".bin"), FileTime.fromMillis(t));
    }

    @Test
    void putGetRoundTripAndStats() throws Exception {
        Path plugin = pluginJar(tempDir, "plugin.jar", payload(200, 1));
        byte[] pluginBytes = Files.readAllBytes(plugin);
        Path cacheDir = tempDir.resolve("cache");
        TransformCache cache = new TransformCache(cacheDir, CacheLimits.defaults());
        byte[] originalClass = payload(30, 2);
        byte[] transformed = payload(300, 3);
        CacheKey key = cache.keyFor(plugin, "com.example.Main", originalClass, "26.1.2", "build-7", "digest-a");

        assertTrue(key.id().matches("^[0-9a-f]{64}$"));
        assertFalse(key.id().contains("com.example"));
        assertEquals("26.1.2", key.targetServer());
        assertEquals("build-7", key.serverBuild());
        assertEquals("digest-a", key.patchConfigDigest());
        assertEquals(viaplugin.core.ViaConstants.VERSION, key.pluginVersion());
        assertEquals(1, key.rulesetVersion());
        assertEquals(CacheKey.sha256Hex(originalClass), key.classSha256());
        assertEquals(CacheKey.sha256Hex(pluginBytes), key.pluginSha256());

        // Fresh cache: miss.
        assertTrue(cache.get(key).isEmpty());
        CacheStats emptyStats = cache.stats();
        assertEquals(0, emptyStats.hits());
        assertEquals(1, emptyStats.misses());
        assertEquals(0, emptyStats.errors());
        assertEquals(0, emptyStats.entries());
        assertEquals(0, emptyStats.bytes());
        assertEquals(0, emptyStats.entryCount());
        assertEquals(0, emptyStats.totalBytes());

        cache.put(key, transformed);
        Optional<byte[]> got = cache.get(key);
        assertTrue(got.isPresent());
        assertArrayEquals(transformed, got.get());

        CacheStats stats = cache.stats();
        assertEquals(1, stats.hits());
        assertEquals(1, stats.misses());
        assertEquals(0, stats.errors());
        assertEquals(1, stats.entries());
        assertEquals(transformed.length, stats.bytes());

        // File names are hash-derived only.
        assertTrue(Files.isRegularFile(cacheDir.resolve(key.id() + ".bin")));
        assertTrue(Files.isRegularFile(cacheDir.resolve(key.id() + ".meta.json")));
        for (String name : fileNames(cacheDir)) {
            assertTrue(name.equals(".lock") || name.matches("^[0-9a-f]{64}\\.(bin|meta\\.json)$"),
                    () -> "unexpected cache file name: " + name);
        }

        // Original plugin file was never modified.
        assertArrayEquals(pluginBytes, Files.readAllBytes(plugin));
        assertEquals(CacheKey.sha256Hex(pluginBytes), CacheKey.sha256Hex(Files.readAllBytes(plugin)));
        cache.close();

        // A new cache instance on the same directory sees the persisted entry.
        TransformCache reopened = new TransformCache(cacheDir, CacheLimits.defaults());
        assertEquals(1, reopened.stats().entries());
        assertEquals(transformed.length, reopened.stats().bytes());
        assertArrayEquals(transformed, reopened.get(key).orElseThrow());
        reopened.close();
    }

    @Test
    void wrongKeyVersionsInvalidateAndNeverHit() throws Exception {
        Path plugin = pluginJar(tempDir, "plugin.jar", payload(100, 1));
        TransformCache cache = new TransformCache(tempDir.resolve("cache"), CacheLimits.defaults());
        byte[] originalClass = payload(20, 2);
        CacheKey base = cache.keyFor(plugin, "com.example.Main", originalClass, "26.1.2", "build-a", "digest-a");
        byte[] transformed = payload(50, 3);
        cache.put(base, transformed);

        // Different patch digest, target server, build, class bytes, plugin hash, plugin version: all different ids.
        CacheKey otherDigest = cache.keyFor(plugin, "com.example.Main", originalClass, "26.1.2", "build-a", "digest-b");
        CacheKey otherServer = cache.keyFor(plugin, "com.example.Main", originalClass, "26.1.3", "build-a", "digest-a");
        CacheKey otherBuild = cache.keyFor(plugin, "com.example.Main", originalClass, "26.1.2", "build-b", "digest-a");
        CacheKey otherClass = cache.keyFor(plugin, "com.example.Other", originalClass, "26.1.2", "build-a", "digest-a");
        CacheKey otherClassBytes = cache.keyFor(plugin, "com.example.Main", payload(21, 2), "26.1.2", "build-a", "digest-a");
        CacheKey otherPlugin = cache.keyForHash("f".repeat(64), "com.example.Main", originalClass, "26.1.2", "build-a", "digest-a");
        CacheKey otherPluginVersion = new CacheKey(base.pluginSha256(), base.className(), base.classSha256(),
                base.targetServer(), base.serverBuild(), "9.9.9", base.rulesetVersion(), base.patchConfigDigest());
        CacheKey otherRuleset = new CacheKey(base.pluginSha256(), base.className(), base.classSha256(),
                base.targetServer(), base.serverBuild(), base.pluginVersion(), 2, base.patchConfigDigest());

        for (CacheKey other : List.of(otherDigest, otherServer, otherBuild, otherClass, otherClassBytes,
                otherPlugin, otherPluginVersion, otherRuleset)) {
            assertNotEquals(base.id(), other.id());
            assertTrue(cache.get(other).isEmpty(), () -> "wrong key must not hit: " + other);
        }
        assertEquals(0, cache.stats().hits());
        assertEquals(1, cache.stats().entries());
        assertEquals(transformed.length, cache.stats().bytes());
        // The original entry is untouched by wrong-key lookups.
        assertArrayEquals(transformed, cache.get(base).orElseThrow());
        assertEquals(1, cache.stats().hits());
    }

    @Test
    void tamperedPayloadIsDetectedDiscardedAndCounted() throws Exception {
        Path plugin = pluginJar(tempDir, "plugin.jar", payload(100, 1));
        Path cacheDir = tempDir.resolve("cache");
        TransformCache cache = new TransformCache(cacheDir, CacheLimits.defaults());
        CacheKey key = cache.keyFor(plugin, "com.example.Main", payload(20, 2), "26.1.2", "b", "d");
        cache.put(key, payload(120, 5));

        Path bin = cacheDir.resolve(key.id() + ".bin");
        byte[] tampered = Files.readAllBytes(bin);
        tampered[10] ^= 0x55;
        Files.write(bin, tampered);

        assertTrue(cache.get(key).isEmpty());
        CacheStats stats = cache.stats();
        assertTrue(stats.errors() >= 1, "corruption must be counted as an error");
        assertEquals(0, stats.hits());
        assertEquals(0, stats.entries());
        assertEquals(0, stats.bytes());
        assertFalse(Files.exists(bin));
        assertFalse(Files.exists(cacheDir.resolve(key.id() + ".meta.json")));
    }

    @Test
    void tamperedMetadataWrongFormatAndPoisonedCopyAreRejected() throws Exception {
        Path plugin = pluginJar(tempDir, "plugin.jar", payload(100, 1));
        Path cacheDir = tempDir.resolve("cache");
        TransformCache cache = new TransformCache(cacheDir, CacheLimits.defaults());
        CacheKey key = cache.keyFor(plugin, "com.example.Main", payload(20, 2), "26.1.2", "b", "d");
        byte[] transformed = payload(90, 7);

        // 1) Tampered payload length in metadata.
        cache.put(key, transformed);
        Path metaPath = cacheDir.resolve(key.id() + ".meta.json");
        String metaText = Files.readString(metaPath, StandardCharsets.UTF_8);
        Files.writeString(metaPath, metaText.replace("\"payloadLength\":" + transformed.length,
                "\"payloadLength\":" + (transformed.length + 1)), StandardCharsets.UTF_8);
        assertTrue(cache.get(key).isEmpty());
        assertEquals(0, cache.stats().entries());
        assertFalse(Files.exists(cacheDir.resolve(key.id() + ".bin")));

        // 2) Unsupported metadata format version.
        cache.put(key, transformed);
        metaText = Files.readString(metaPath, StandardCharsets.UTF_8);
        Files.writeString(metaPath, metaText.replace("\"formatVersion\":1", "\"formatVersion\":2"), StandardCharsets.UTF_8);
        long errorsBefore = cache.stats().errors();
        assertTrue(cache.get(key).isEmpty());
        assertTrue(cache.stats().errors() > errorsBefore);
        assertEquals(0, cache.stats().entries());

        // 3) Cache poisoning attempt: valid payload+metadata copied under a different key's id.
        CacheKey otherKey = cache.keyFor(plugin, "com.example.Main", payload(20, 2), "26.1.2", "b", "other-digest");
        cache.put(key, transformed);
        Files.copy(cacheDir.resolve(key.id() + ".bin"), cacheDir.resolve(otherKey.id() + ".bin"));
        Files.copy(cacheDir.resolve(key.id() + ".meta.json"), cacheDir.resolve(otherKey.id() + ".meta.json"));
        assertTrue(cache.get(otherKey).isEmpty());
        assertFalse(Files.exists(cacheDir.resolve(otherKey.id() + ".bin")));
        assertFalse(Files.exists(cacheDir.resolve(otherKey.id() + ".meta.json")));
        // The legitimate entry is still valid.
        assertArrayEquals(transformed, cache.get(key).orElseThrow());

        // 4) Garbage metadata is rejected without crashing.
        cache.put(key, transformed);
        Files.writeString(metaPath, "{ not valid json", StandardCharsets.UTF_8);
        assertTrue(cache.get(key).isEmpty());
        assertEquals(0, cache.stats().entries());
    }

    @Test
    void userControlledKeyValuesNeverBecomePaths() throws Exception {
        Path plugin = pluginJar(tempDir, "plugin.jar", payload(100, 1));
        Path cacheDir = tempDir.resolve("cache");
        TransformCache cache = new TransformCache(cacheDir, CacheLimits.defaults());
        String nastyClass = "../../../../outside/../evil\\name\u0000";
        CacheKey weird = cache.keyFor(plugin, nastyClass, payload(10, 1), "../../server", "../build", "../../digest");
        assertEquals(nastyClass, weird.className());
        assertTrue(weird.id().matches("^[0-9a-f]{64}$"));
        cache.put(weird, payload(40, 8));
        assertArrayEquals(payload(40, 8), cache.get(weird).orElseThrow());

        assertTrue(fileNames(cacheDir).stream().allMatch(n ->
                n.equals(".lock") || n.matches("^[0-9a-f]{64}\\.(bin|meta\\.json)$")));
        assertFalse(Files.exists(tempDir.resolve("outside")));
        assertFalse(Files.exists(tempDir.resolve("evil\\name")));
        assertFalse(Files.exists(tempDir.resolve("../outside")));
        cache.clear();
        assertEquals(0, cache.stats().entries());
        assertEquals(0, cache.stats().bytes());
    }

    @Test
    void clearDeletesOnlyOwnFilesInsideCacheDir() throws Exception {
        Path cacheDir = tempDir.resolve("cache");
        Files.createDirectories(cacheDir);
        Path keepInside = cacheDir.resolve("keep.txt");
        Files.writeString(keepInside, "user file", StandardCharsets.UTF_8);
        Path outside = tempDir.resolve("outside.txt");
        Files.writeString(outside, "outside file", StandardCharsets.UTF_8);

        Path plugin = pluginJar(tempDir, "plugin.jar", payload(100, 1));
        TransformCache cache = new TransformCache(cacheDir, CacheLimits.defaults());
        CacheKey key1 = cache.keyFor(plugin, "C1", payload(10, 1), "26.1.2", "b", "d");
        CacheKey key2 = cache.keyFor(plugin, "C2", payload(10, 2), "26.1.2", "b", "d");
        cache.put(key1, payload(30, 1));
        cache.put(key2, payload(40, 2));
        assertEquals(2, cache.stats().entries());

        cache.clear();
        CacheStats stats = cache.stats();
        assertEquals(0, stats.entries());
        assertEquals(0, stats.bytes());
        assertFalse(Files.exists(cacheDir.resolve(key1.id() + ".bin")));
        assertFalse(Files.exists(cacheDir.resolve(key2.id() + ".meta.json")));
        assertTrue(Files.exists(keepInside));
        assertEquals("user file", Files.readString(keepInside));
        assertTrue(Files.exists(outside));
        assertEquals("outside file", Files.readString(outside));
        assertTrue(Files.isDirectory(cacheDir));

        // Clearing an empty cache is harmless.
        cache.clear();
        assertEquals(0, cache.stats().entries());
    }

    @Test
    void oversizedEntriesAreRefusedAndLimitsEvictOldest() throws Exception {
        Path plugin = pluginJar(tempDir, "plugin.jar", payload(100, 1));

        // Single entry larger than maxEntryBytes is refused.
        Path smallDir = tempDir.resolve("small-cache");
        TransformCache small = new TransformCache(smallDir, CacheLimits.defaults().withMaxEntryBytes(10).withMaxTotalBytes(100));
        CacheKey bigKey = small.keyFor(plugin, "Big", payload(10, 1), "26.1.2", "b", "d");
        small.put(bigKey, payload(20, 1));
        assertTrue(small.get(bigKey).isEmpty());
        assertTrue(small.stats().errors() >= 1);
        assertEquals(0, small.stats().entries());
        assertEquals(0, small.stats().bytes());

        // Single entry larger than maxTotalBytes is refused even if it fits maxEntryBytes.
        TransformCache tinyTotal = new TransformCache(tempDir.resolve("tiny-total"),
                CacheLimits.defaults().withMaxEntryBytes(500).withMaxTotalBytes(100));
        tinyTotal.put(bigKey, payload(150, 1));
        assertTrue(tinyTotal.get(bigKey).isEmpty());
        assertEquals(0, tinyTotal.stats().entries());
        assertTrue(tinyTotal.stats().errors() >= 1);

        // Total byte limit evicts the oldest entry.
        Path cacheDir = tempDir.resolve("evict-total");
        TransformCache cache = new TransformCache(cacheDir,
                new CacheLimits(100, 100, 10));
        CacheKey k1 = cache.keyFor(plugin, "K1", payload(10, 1), "26.1.2", "b", "d");
        CacheKey k2 = cache.keyFor(plugin, "K2", payload(10, 2), "26.1.2", "b", "d");
        CacheKey k3 = cache.keyFor(plugin, "K3", payload(10, 3), "26.1.2", "b", "d");
        cache.put(k1, payload(40, 1));
        setOldMtime(cacheDir, k1, 60_000);
        cache.put(k2, payload(40, 2));
        setOldMtime(cacheDir, k2, 30_000);
        cache.put(k3, payload(40, 3));
        assertEquals(2, cache.stats().entries());
        assertEquals(80, cache.stats().bytes());
        assertTrue(cache.get(k1).isEmpty(), "oldest entry should have been evicted");
        assertTrue(cache.get(k2).isPresent());
        assertTrue(cache.get(k3).isPresent());

        // Entry count limit evicts as well.
        TransformCache countLimited = new TransformCache(tempDir.resolve("evict-count"),
                new CacheLimits(100, 10_000, 2));
        CacheKey c1 = countLimited.keyFor(plugin, "C1", payload(5, 1), "26.1.2", "b", "d");
        CacheKey c2 = countLimited.keyFor(plugin, "C2", payload(5, 2), "26.1.2", "b", "d");
        CacheKey c3 = countLimited.keyFor(plugin, "C3", payload(5, 3), "26.1.2", "b", "d");
        countLimited.put(c1, payload(10, 1));
        countLimited.put(c2, payload(10, 2));
        countLimited.put(c3, payload(10, 3));
        assertEquals(2, countLimited.stats().entries());
        assertTrue(countLimited.stats().bytes() <= 20);
    }

    @Test
    void cleanupExpiredRemovesOnlyOldEntries() throws Exception {
        Path plugin = pluginJar(tempDir, "plugin.jar", payload(100, 1));
        Path cacheDir = tempDir.resolve("cleanup-cache");
        TransformCache cache = new TransformCache(cacheDir, CacheLimits.defaults());
        CacheKey oldKey = cache.keyFor(plugin, "Old", payload(10, 1), "26.1.2", "b", "d");
        CacheKey newKey = cache.keyFor(plugin, "New", payload(10, 2), "26.1.2", "b", "d");
        cache.put(oldKey, payload(25, 1));
        cache.put(newKey, payload(35, 2));
        setOldMtime(cacheDir, oldKey, 10 * 60_000L);

        CleanupResult result = cache.cleanupExpired(Duration.ofMinutes(5));
        assertEquals(1, result.removedEntries());
        assertEquals(25, result.freedBytes());
        assertEquals(1, result.remainingEntries());
        assertEquals(35, result.remainingBytes());
        assertTrue(cache.get(oldKey).isEmpty());
        assertArrayEquals(payload(35, 2), cache.get(newKey).orElseThrow());

        CleanupResult rest = cache.cleanupExpired(Duration.ZERO);
        assertEquals(1, rest.removedEntries());
        assertEquals(35, rest.freedBytes());
        assertEquals(0, rest.remainingEntries());
        assertEquals(0, rest.remainingBytes());
        assertEquals(0, cache.stats().entries());
        assertThrows(IllegalArgumentException.class, () -> cache.cleanupExpired(Duration.ofSeconds(-1)));
    }

    @Test
    void cacheDirectoryMustNotBeAFile() throws Exception {
        Path file = tempDir.resolve("not-a-dir");
        Files.writeString(file, "x", StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> new TransformCache(file, CacheLimits.defaults()));
        assertThrows(IllegalArgumentException.class, () -> new CacheLimits(0, 10, 1));
        assertThrows(IllegalArgumentException.class, () -> new CacheLimits(10, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new CacheLimits(10, 10, 0));
    }

    @Test
    void concurrentAccessIsThreadSafe() throws Exception {
        Path cacheDir = tempDir.resolve("concurrent-cache");
        TransformCache cache = new TransformCache(cacheDir, new CacheLimits(4096, 1024 * 1024, 1000));
        int threads = 4;
        int perThread = 12;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        AtomicBoolean failed = new AtomicBoolean(false);
        for (int t = 0; t < threads; t++) {
            final int thread = t;
            futures.add(pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        String className = "com.example.T" + thread + "C" + i;
                        byte[] original = payload(16, thread * 100 + i);
                        CacheKey key = cache.keyForHash("a".repeat(64), className, original,
                                "26.1.2", "build", "digest");
                        byte[] transformed = payload(64 + i, thread * 100 + i + 7);
                        cache.put(key, transformed);
                        Optional<byte[]> got = cache.get(key);
                        if (got.isEmpty() || !Arrays.equals(transformed, got.get())) {
                            failed.set(true);
                        }
                    }
                } catch (Exception e) {
                    failed.set(true);
                }
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get(30, TimeUnit.SECONDS);
        }
        pool.shutdownNow();
        assertFalse(failed.get(), "concurrent put/get failed");
        CacheStats stats = cache.stats();
        assertEquals(threads * perThread, stats.entries());
        assertEquals(0, stats.errors());
        assertEquals(threads * perThread, stats.hits());
        cache.close();
        cache.close(); // idempotent
    }
}
