package viaplugin.cache;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import viaplugin.core.ViaConstants;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Disk-backed cache of transformed class bytes.
 *
 * <p>Safety properties:</p>
 * <ul>
 *   <li>File names are derived only from {@link CacheKey#id()} (SHA-256 hex), never from
 *       user-controlled values such as class names or plugin names.</li>
 *   <li>Each entry consists of {@code <id>.bin} and {@code <id>.meta.json}. Metadata records
 *       the full key, payload length, and payload SHA-256; reads recompute the hash and
 *       discard (delete) any entry that does not verify.</li>
 *   <li>Writes go to temporary files in the cache directory, are flushed, then atomically
 *       renamed into place. Original plugin files are never touched or overwritten.</li>
 *   <li>Symbolic links are never followed for cache entries or the cache directory itself.
 *       {@link #clear()} only deletes our own entry/temp files whose resolved parent is the
 *       configured cache directory.</li>
 *   <li>Cross-thread access is serialized with an in-JVM lock; cross-process/instance
 *       mutations are serialized with an OS file lock ({@code .lock} in the cache dir).</li>
 *   <li>The payload-size budget is enforced by evicting the oldest entries (by payload file
 *       mtime); an entry larger than the limits is refused and counted as an error.</li>
 * </ul>
 *
 * <p>All public methods are thread-safe. {@link #close()} is idempotent and only releases
 * in-memory state; the cache directory remains usable for later instances.</p>
 */
public final class TransformCache implements Closeable {
    private static final Logger LOG = Logger.getLogger("viaplugin.cache");
    private static final Gson GSON = new Gson();
    private static final Pattern HEX64 = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern BIN_NAME = Pattern.compile("^[0-9a-f]{64}\\.bin$");
    private static final Pattern ENTRY_FILE = Pattern.compile("^[0-9a-f]{64}\\.(?:bin|meta\\.json)$");
    private static final int MAX_META_BYTES = 64 * 1024;
    /** Per-directory JVM locks, used together with the OS file lock to avoid overlapping-lock exceptions. */
    private static final ConcurrentHashMap<String, ReentrantLock> JVM_LOCKS = new ConcurrentHashMap<>();

    private final Path cacheDir;
    private final Path lockPath;
    private final CacheLimits limits;
    private final Map<String, Long> entrySizes = new HashMap<>();
    private final Map<Path, PluginHash> pluginHashCache = new HashMap<>();
    private long totalBytes;
    private long hits;
    private long misses;
    private long errors;

    /**
     * Create or open a transform cache.
     *
     * @param cacheDir cache directory; created if absent. Must not be a symbolic link or a regular file.
     * @param limits   size limits; must not be null
     * @throws IllegalArgumentException if {@code cacheDir} is a symlink or not a directory
     * @throws UncheckedIOException     if the directory cannot be created/read
     */
    public TransformCache(Path cacheDir, CacheLimits limits) {
        this.limits = Objects.requireNonNull(limits, "limits");
        Path abs = Objects.requireNonNull(cacheDir, "cacheDir").toAbsolutePath().normalize();
        try {
            if (Files.isSymbolicLink(abs)) {
                throw new IllegalArgumentException("cacheDir must not be a symbolic link: " + abs);
            }
            if (Files.exists(abs, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isDirectory(abs, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalArgumentException("cacheDir is not a directory: " + abs);
                }
            } else {
                Files.createDirectories(abs);
            }
            if (Files.isSymbolicLink(abs)) {
                throw new IllegalArgumentException("cacheDir must not be a symbolic link: " + abs);
            }
            abs = abs.toRealPath();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not create cache directory: " + abs, e);
        }
        if (Files.isSymbolicLink(abs)) {
            throw new IllegalArgumentException("cacheDir must not be a symbolic link: " + abs);
        }
        this.cacheDir = abs;
        this.lockPath = abs.resolve(".lock");
        synchronized (this) {
            recountLocked();
        }
    }

    // ------------------------------------------------------------------ key creation

    /**
     * Build a {@link CacheKey} for a plugin class. The plugin JAR SHA-256 is computed once
     * and cached in memory keyed by path, size, and mtime; the class SHA-256 is computed
     * from {@code originalClassBytes}. The original files are only read, never modified.
     *
     * @param pluginJar          plugin JAR path (must be a readable regular file)
     * @param className          class name (hashed as part of the key, never used as a path)
     * @param originalClassBytes original untransformed class bytes (must not be null)
     * @param targetServer       target server version, e.g. {@code 26.1.2}
     * @param serverBuild        target server build identifier
     * @param patchConfigDigest  digest of the applied patch configuration
     * @return cache key including ViaPlugin version and mapping ruleset version
     */
    public CacheKey keyFor(Path pluginJar, String className, byte[] originalClassBytes,
                           String targetServer, String serverBuild, String patchConfigDigest) {
        Objects.requireNonNull(pluginJar, "pluginJar");
        Objects.requireNonNull(className, "className");
        Objects.requireNonNull(originalClassBytes, "originalClassBytes");
        String pluginSha = pluginSha256(pluginJar);
        return keyForHash(pluginSha, className, originalClassBytes, targetServer, serverBuild, patchConfigDigest);
    }

    /**
     * Build a {@link CacheKey} from a precomputed plugin SHA-256 (for callers that already
     * hash the plugin JAR). Same validation and hashing as {@link #keyFor}.
     */
    public CacheKey keyForHash(String pluginSha256, String className, byte[] originalClassBytes,
                               String targetServer, String serverBuild, String patchConfigDigest) {
        Objects.requireNonNull(pluginSha256, "pluginSha256");
        Objects.requireNonNull(className, "className");
        Objects.requireNonNull(originalClassBytes, "originalClassBytes");
        if (pluginSha256.isEmpty()) {
            throw new IllegalArgumentException("pluginSha256 must not be empty");
        }
        if (className.isEmpty()) {
            throw new IllegalArgumentException("className must not be empty");
        }
        String classSha = CacheKey.sha256Hex(originalClassBytes);
        return new CacheKey(
                pluginSha256,
                className,
                classSha,
                targetServer == null ? "" : targetServer,
                serverBuild == null ? "" : serverBuild,
                ViaConstants.VERSION,
                ViaConstants.RULESET_VERSION,
                patchConfigDigest == null ? "" : patchConfigDigest);
    }

    // ------------------------------------------------------------------ get/put

    /**
     * Read a cached entry. Returns bytes only when metadata matches the key, the recorded
     * payload length matches the file, and the recomputed SHA-256 matches; otherwise the
     * entry is discarded and {@code Optional.empty()} is returned while {@code errors}
     * (and {@code misses}) are incremented.
     */
    public synchronized Optional<byte[]> get(CacheKey key) {
        Objects.requireNonNull(key, "key");
        return withLock(() -> doGet(key), Optional.empty());
    }

    /**
     * Store transformed class bytes under the key. Oversized entries or writes that cannot
     * be made to fit are refused (counted in {@code errors}, no exception). Existing entries
     * for other keys are evicted oldest-first when needed. Writes are atomic (temp files +
     * atomic move) and never touch original plugin files.
     */
    public synchronized void put(CacheKey key, byte[] transformedBytes) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(transformedBytes, "transformedBytes");
        withLock(() -> {
            doPut(key, transformedBytes);
            return null;
        }, null);
    }

    private Optional<byte[]> doGet(CacheKey key) {
        String id = key.id();
        Path dataPath = entryPath(id, ".bin");
        Path metaPath = entryPath(id, ".meta.json");
        boolean dataExists = Files.exists(dataPath, LinkOption.NOFOLLOW_LINKS);
        boolean metaExists = Files.exists(metaPath, LinkOption.NOFOLLOW_LINKS);
        if (!dataExists && !metaExists) {
            misses++;
            return Optional.empty();
        }
        if (!isSafeRegularFile(dataPath) || !isSafeRegularFile(metaPath)) {
            corrupt(id);
            return Optional.empty();
        }
        try {
            long metaSize = Files.size(metaPath);
            if (metaSize <= 0 || metaSize > MAX_META_BYTES) {
                corrupt(id);
                return Optional.empty();
            }
            JsonElement parsed = JsonParser.parseString(new String(Files.readAllBytes(metaPath), StandardCharsets.UTF_8));
            if (!parsed.isJsonObject()) {
                corrupt(id);
                return Optional.empty();
            }
            JsonObject meta = parsed.getAsJsonObject();
            if (!metadataMatches(meta, key)) {
                corrupt(id);
                return Optional.empty();
            }
            JsonElement lengthElement = meta.get("payloadLength");
            JsonElement shaElement = meta.get("payloadSha256");
            if (lengthElement == null || shaElement == null || !lengthElement.isJsonPrimitive()
                    || !shaElement.isJsonPrimitive() || !shaElement.getAsJsonPrimitive().isString()) {
                corrupt(id);
                return Optional.empty();
            }
            long expectedLength = lengthElement.getAsLong();
            if (expectedLength < 0 || expectedLength > limits.maxEntryBytes()) {
                corrupt(id);
                return Optional.empty();
            }
            long actualSize = Files.size(dataPath);
            if (actualSize != expectedLength) {
                corrupt(id);
                return Optional.empty();
            }
            byte[] bytes = Files.readAllBytes(dataPath);
            if (bytes.length != expectedLength) {
                corrupt(id);
                return Optional.empty();
            }
            String actualSha = CacheKey.sha256Hex(bytes);
            if (!actualSha.equalsIgnoreCase(shaElement.getAsString())) {
                corrupt(id);
                return Optional.empty();
            }
            hits++;
            updateTracking(id, bytes.length);
            try {
                Files.setLastModifiedTime(dataPath, FileTime.fromMillis(System.currentTimeMillis()));
            } catch (IOException ignored) {
                // LRU touch is best-effort only.
            }
            return Optional.of(bytes);
        } catch (IOException | RuntimeException e) {
            corrupt(id);
            return Optional.empty();
        }
    }

    private void corrupt(String id) {
        discardEntry(id);
        removeTracking(id);
        misses++;
        errors++;
        LOG.log(Level.FINE, () -> "Discarded corrupted transform cache entry " + id);
    }

    private void doPut(CacheKey key, byte[] bytes) {
        if (bytes.length > limits.maxEntryBytes() || bytes.length > limits.maxTotalBytes()) {
            errors++;
            LOG.log(Level.FINE, () -> "Refused transform cache entry larger than configured limits: " + bytes.length + " bytes");
            return;
        }
        String id = key.id();
        Path dataPath = entryPath(id, ".bin");
        Path metaPath = entryPath(id, ".meta.json");
        boolean existingData = isSafeRegularFile(dataPath);
        boolean existingMeta = isSafeRegularFile(metaPath);
        boolean replacing = existingData && existingMeta;
        if (!replacing) {
            // Remove incomplete pairs, symlinks, or planted files before replacing.
            discardEntry(id);
            removeTracking(id);
        } else {
            // Refresh tracking from disk in case the entry was modified externally.
            try {
                long actual = Files.size(dataPath);
                Long tracked = entrySizes.get(id);
                if (tracked == null) {
                    entrySizes.put(id, actual);
                    totalBytes += actual;
                } else if (tracked != actual) {
                    totalBytes += actual - tracked;
                    entrySizes.put(id, actual);
                }
            } catch (IOException e) {
                discardEntry(id);
                removeTracking(id);
                replacing = false;
            }
        }

        String payloadSha = CacheKey.sha256Hex(bytes);
        JsonObject meta = new JsonObject();
        meta.addProperty("formatVersion", CacheKey.KEY_FORMAT_VERSION);
        meta.addProperty("pluginSha256", key.pluginSha256());
        meta.addProperty("className", key.className());
        meta.addProperty("classSha256", key.classSha256());
        meta.addProperty("targetServer", key.targetServer());
        meta.addProperty("serverBuild", key.serverBuild());
        meta.addProperty("pluginVersion", key.pluginVersion());
        meta.addProperty("rulesetVersion", key.rulesetVersion());
        meta.addProperty("patchConfigDigest", key.patchConfigDigest());
        meta.addProperty("payloadSha256", payloadSha);
        meta.addProperty("payloadLength", bytes.length);
        meta.addProperty("createdAtEpochMillis", System.currentTimeMillis());
        byte[] metaBytes = GSON.toJson(meta).getBytes(StandardCharsets.UTF_8);
        if (metaBytes.length > MAX_META_BYTES) {
            errors++;
            return;
        }

        long existingContribution = replacing ? entrySizes.getOrDefault(id, 0L) : 0L;
        int attempts = entrySizes.size() + 4;
        while (needsEviction(existingContribution, replacing, bytes.length)) {
            if (attempts-- <= 0) {
                errors++;
                LOG.warning("Refusing transform cache write: unable to evict enough entries to stay within limits");
                return;
            }
            long evicted = evictOldestExcept(id);
            if (evicted < 0) {
                errors++;
                LOG.warning("Refusing transform cache write: no evictable entries and cache limits would be exceeded");
                return;
            }
        }

        String nonce = UUID.randomUUID().toString().replace("-", "");
        Path tmpData = cacheDir.resolve(".tmp-" + id + "-" + nonce + ".bin");
        Path tmpMeta = cacheDir.resolve(".tmp-" + id + "-" + nonce + ".meta.json");
        boolean dataMoved = false;
        try {
            if (!cacheDir.equals(tmpData.getParent()) || !cacheDir.equals(tmpMeta.getParent())) {
                throw new IOException("temporary cache path escapes cache directory");
            }
            writeFileSynced(tmpData, bytes);
            writeFileSynced(tmpMeta, metaBytes);
            if (Files.isSymbolicLink(dataPath) || Files.isSymbolicLink(metaPath)) {
                discardEntry(id);
                removeTracking(id);
            }
            atomicMoveReplace(tmpData, dataPath);
            dataMoved = true;
            atomicMoveReplace(tmpMeta, metaPath);
        } catch (IOException | RuntimeException e) {
            bestEffortDelete(tmpData);
            bestEffortDelete(tmpMeta);
            if (dataMoved) {
                // Do not leave a new payload next to old/missing metadata.
                discardEntry(id);
                removeTracking(id);
            }
            errors++;
            LOG.log(Level.FINE, "Transform cache write failed for entry " + id, e);
            return;
        }
        updateTracking(id, bytes.length);
    }

    private boolean needsEviction(long existingContribution, boolean replacing, long newBytes) {
        boolean totalExceeded = totalBytes - existingContribution + newBytes > limits.maxTotalBytes();
        long countAfter = entrySizes.size() - (replacing ? 1L : 0L) + 1L;
        return totalExceeded || countAfter > limits.maxEntries();
    }

    /** Evict the least-recently-used entry other than {@code keepId}; returns its payload bytes or -1 if none. */
    private long evictOldestExcept(String keepId) {
        String victim = null;
        long oldest = Long.MAX_VALUE;
        for (String id : new ArrayList<>(entrySizes.keySet())) {
            if (id.equals(keepId)) {
                continue;
            }
            Path dp = entryPath(id, ".bin");
            Path mp = entryPath(id, ".meta.json");
            if (!isSafeRegularFile(dp) || !isSafeRegularFile(mp)) {
                removeTracking(id);
                continue;
            }
            long mtime;
            try {
                mtime = Files.getLastModifiedTime(dp).toMillis();
            } catch (IOException e) {
                removeTracking(id);
                continue;
            }
            if (victim == null || mtime < oldest || (mtime == oldest && id.compareTo(victim) < 0)) {
                victim = id;
                oldest = mtime;
            }
        }
        if (victim == null) {
            return -1;
        }
        long removed = removeTracking(victim);
        discardEntry(victim);
        return Math.max(removed, 0);
    }

    // ------------------------------------------------------------------ stats/clear/cleanup

    /** Current cache statistics snapshot. */
    public synchronized CacheStats stats() {
        return new CacheStats(hits, misses, errors, entrySizes.size(), totalBytes);
    }

    /**
     * Remove all cache entries and temporary files, but only regular files/symlinks whose
     * resolved parent is exactly the configured cache directory and whose names match our
     * hash/temp patterns. Unrelated files in the directory and the lock file are kept.
     * Cumulative hit/miss/error counters are preserved; entry/byte counters reset to zero.
     */
    public synchronized void clear() {
        withLock(() -> {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(cacheDir)) {
                for (Path p : stream) {
                    String name = p.getFileName().toString();
                    if (name.equals(".lock")) {
                        continue;
                    }
                    boolean ours = ENTRY_FILE.matcher(name).matches() || name.startsWith(".tmp-");
                    if (!ours) {
                        continue;
                    }
                    Path resolved = p.toAbsolutePath().normalize();
                    if (!cacheDir.equals(resolved.getParent()) || !resolved.startsWith(cacheDir)) {
                        continue;
                    }
                    bestEffortDelete(resolved);
                }
            }
            entrySizes.clear();
            totalBytes = 0;
            return null;
        }, null);
    }

    /**
     * Remove entries whose payload file was last modified at or before
     * {@code now - maxAge}. Expired temporary files are also removed. Never follows symlinks
     * and never deletes outside the cache directory.
     *
     * @param maxAge non-negative maximum age
     * @return counts of removed entries and freed payload bytes
     */
    public synchronized CleanupResult cleanupExpired(Duration maxAge) {
        Objects.requireNonNull(maxAge, "maxAge");
        if (maxAge.isNegative()) {
            throw new IllegalArgumentException("maxAge must not be negative");
        }
        CleanupResult fallback = new CleanupResult(0, 0, entrySizes.size(), totalBytes);
        return withLock(() -> {
            long now = System.currentTimeMillis();
            long maxMillis;
            try {
                maxMillis = maxAge.toMillis();
            } catch (ArithmeticException e) {
                maxMillis = Long.MAX_VALUE;
            }
            long cutoff;
            try {
                cutoff = Math.subtractExact(now, maxMillis);
            } catch (ArithmeticException e) {
                cutoff = Long.MIN_VALUE;
            }
            int removed = 0;
            long freed = 0;
            Set<String> ids = new LinkedHashSet<>(entrySizes.keySet());
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(cacheDir, "*.bin")) {
                for (Path p : stream) {
                    String name = p.getFileName().toString();
                    if (BIN_NAME.matcher(name).matches()) {
                        ids.add(name.substring(0, 64));
                    }
                }
            } catch (IOException e) {
                // Directory listing failure is handled by the outer lock wrapper.
                throw e;
            }
            for (String id : ids) {
                Path dp = entryPath(id, ".bin");
                Path mp = entryPath(id, ".meta.json");
                if (!isSafeRegularFile(dp) || !isSafeRegularFile(mp)) {
                    // Clean up planted symlinks or incomplete pairs; never follow symlinks.
                    if (Files.isSymbolicLink(dp)) {
                        bestEffortDelete(dp);
                    }
                    if (Files.isSymbolicLink(mp)) {
                        bestEffortDelete(mp);
                    }
                    if (!isSafeRegularFile(dp) && !Files.isSymbolicLink(dp)) {
                        removeTracking(id);
                    } else if (!isSafeRegularFile(mp) && !Files.isSymbolicLink(mp)) {
                        removeTracking(id);
                    }
                    continue;
                }
                long mtime;
                try {
                    mtime = Files.getLastModifiedTime(dp).toMillis();
                } catch (IOException e) {
                    continue;
                }
                if (mtime <= cutoff) {
                    long size = entrySizes.getOrDefault(id, 0L);
                    if (size == 0) {
                        try {
                            size = Files.size(dp);
                        } catch (IOException ignored) {
                            size = 0;
                        }
                    }
                    removeTracking(id);
                    bestEffortDelete(dp);
                    bestEffortDelete(mp);
                    removed++;
                    freed += size;
                }
            }
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(cacheDir, ".tmp-*")) {
                for (Path p : stream) {
                    try {
                        if (Files.getLastModifiedTime(p).toMillis() <= cutoff && (isSafeRegularFile(p) || Files.isSymbolicLink(p))) {
                            bestEffortDelete(p);
                        }
                    } catch (IOException ignored) {
                        // Best-effort temp cleanup.
                    }
                }
            } catch (IOException ignored) {
                // Best-effort temp cleanup.
            }
            return new CleanupResult(removed, freed, entrySizes.size(), totalBytes);
        }, fallback);
    }

    /** Release in-memory caches. Idempotent; no open file handles are retained between operations. */
    @Override
    public synchronized void close() {
        synchronized (pluginHashCache) {
            pluginHashCache.clear();
        }
    }

    // ------------------------------------------------------------------ internals

    @FunctionalInterface
    private interface IoAction<T> {
        T run() throws IOException;
    }

    private <T> T withLock(IoAction<T> action, T onIoError) {
        ReentrantLock jvmLock = JVM_LOCKS.computeIfAbsent(cacheDir.toString(), k -> new ReentrantLock());
        jvmLock.lock();
        try {
            if (Files.isSymbolicLink(lockPath)) {
                errors++;
                LOG.warning("Refusing cache operation: lock file is a symbolic link: " + lockPath);
                return onIoError;
            }
            try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                FileLock fileLock = null;
                try {
                    try {
                        fileLock = channel.lock();
                    } catch (OverlappingFileLockException ignored) {
                        // Another cache instance in this JVM holds the OS lock; the JVM lock above still serializes this path.
                        fileLock = null;
                    }
                    return action.run();
                } catch (IOException e) {
                    errors++;
                    LOG.log(Level.FINE, "Transform cache I/O error", e);
                    return onIoError;
                } finally {
                    if (fileLock != null) {
                        try {
                            fileLock.release();
                        } catch (IOException ignored) {
                            // Channel close releases the lock as well.
                        }
                    }
                }
            } catch (IOException e) {
                errors++;
                LOG.log(Level.FINE, "Transform cache lock/open error", e);
                return onIoError;
            }
        } finally {
            jvmLock.unlock();
        }
    }

    private void recountLocked() {
        entrySizes.clear();
        totalBytes = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(cacheDir, "*.bin")) {
            for (Path p : stream) {
                String name = p.getFileName().toString();
                if (!BIN_NAME.matcher(name).matches() || !isSafeRegularFile(p)) {
                    continue;
                }
                String id = name.substring(0, 64);
                Path meta = cacheDir.resolve(id + ".meta.json");
                if (!isSafeRegularFile(meta)) {
                    continue;
                }
                try {
                    long size = Files.size(p);
                    entrySizes.put(id, size);
                    totalBytes += size;
                } catch (IOException ignored) {
                    // Ignore unreadable entries; they are not counted.
                }
            }
        } catch (IOException ignored) {
            // Empty/unreadable directory behaves as an empty cache.
        }
    }

    private void updateTracking(String id, long newSize) {
        Long prev = entrySizes.put(id, newSize);
        if (prev == null) {
            totalBytes += newSize;
        } else if (prev != newSize) {
            totalBytes += newSize - prev;
        }
    }

    private long removeTracking(String id) {
        Long old = entrySizes.remove(id);
        if (old != null) {
            totalBytes -= old;
            return old;
        }
        return -1;
    }

    private Path entryPath(String id, String suffix) {
        if (id == null || !HEX64.matcher(id).matches()) {
            throw new IllegalArgumentException("invalid cache entry id");
        }
        Path p = cacheDir.resolve(id + suffix).normalize();
        if (!cacheDir.equals(p.getParent()) || !p.startsWith(cacheDir)) {
            throw new IllegalStateException("refusing cache path outside cacheDir");
        }
        return p;
    }

    private void discardEntry(String id) {
        bestEffortDelete(entryPath(id, ".bin"));
        bestEffortDelete(entryPath(id, ".meta.json"));
    }

    private static boolean isSafeRegularFile(Path p) {
        try {
            if (Files.isSymbolicLink(p)) {
                return false;
            }
            BasicFileAttributes attrs = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attrs.isRegularFile();
        } catch (IOException e) {
            return false;
        }
    }

    private static void bestEffortDelete(Path p) {
        try {
            if (Files.isSymbolicLink(p)) {
                Files.deleteIfExists(p);
                return;
            }
            if (isSafeRegularFile(p)) {
                Files.deleteIfExists(p);
            }
        } catch (IOException ignored) {
            // Deletion is best-effort; errors surface as later cache misses or stats.
        }
    }

    private static void writeFileSynced(Path path, byte[] data) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(data);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }
    }

    private static void atomicMoveReplace(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean metadataMatches(JsonObject meta, CacheKey key) {
        if (!meta.has("formatVersion") || !meta.get("formatVersion").isJsonPrimitive()) {
            return false;
        }
        if (meta.get("formatVersion").getAsInt() != CacheKey.KEY_FORMAT_VERSION) {
            return false;
        }
        return key.pluginSha256().equals(str(meta, "pluginSha256"))
                && key.className().equals(str(meta, "className"))
                && key.classSha256().equals(str(meta, "classSha256"))
                && key.targetServer().equals(str(meta, "targetServer"))
                && key.serverBuild().equals(str(meta, "serverBuild"))
                && key.pluginVersion().equals(str(meta, "pluginVersion"))
                && meta.has("rulesetVersion") && meta.get("rulesetVersion").isJsonPrimitive()
                && meta.get("rulesetVersion").getAsInt() == key.rulesetVersion()
                && key.patchConfigDigest().equals(str(meta, "patchConfigDigest"));
    }

    private static String str(JsonObject obj, String name) {
        JsonElement e = obj.get(name);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) {
            return null;
        }
        return e.getAsString();
    }

    private String pluginSha256(Path pluginJar) {
        Path abs = pluginJar.toAbsolutePath().normalize();
        try {
            BasicFileAttributes attrs = Files.readAttributes(abs, BasicFileAttributes.class);
            if (!attrs.isRegularFile()) {
                throw new IllegalArgumentException("Plugin JAR is not a regular file: " + abs);
            }
            long size = attrs.size();
            long mtime = attrs.lastModifiedTime().toMillis();
            synchronized (pluginHashCache) {
                PluginHash cached = pluginHashCache.get(abs);
                if (cached != null && cached.sizeBytes == size && cached.mtimeMillis == mtime) {
                    return cached.sha256;
                }
            }
            String sha = sha256File(abs);
            synchronized (pluginHashCache) {
                pluginHashCache.put(abs, new PluginHash(size, mtime, sha));
            }
            return sha;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not hash plugin JAR: " + abs, e);
        }
    }

    private static String sha256File(Path file) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
        try (var in = Files.newInputStream(file)) {
            byte[] buf = new byte[16 * 1024];
            int r;
            while ((r = in.read(buf)) != -1) {
                md.update(buf, 0, r);
            }
        }
        return CacheKey.hex(md.digest());
    }

    private record PluginHash(long sizeBytes, long mtimeMillis, String sha256) {
    }

    /** Test/diagnostic accessor: absolute cache directory. */
    public Path cacheDir() {
        return cacheDir;
    }
}
