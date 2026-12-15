package viaplugin.agent;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import viaplugin.core.Hashing;
import viaplugin.core.ViaConstants;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Agent-side on-disk cache for transformed class bytes.
 *
 * <p>This is deliberately independent from the public {@code viaplugin.cache.TransformCache}
 * management API: the agent runs in the system class loader and only trusts its own cache
 * files. Every entry is content-addressed by a key that includes the original plugin SHA-256,
 * target server, server build, ViaPlugin version, ruleset version, patch-config digest, class
 * name, and original class bytes SHA-256. File names are derived only from hashes.</p>
 */
final class AgentBytecodeCache {
    private static final Gson GSON = new GsonBuilder().create();
    private static final int SCHEMA = 1;
    private final Path root;
    private final long maxBytes;
    private final Object lock = new Object();

    AgentBytecodeCache(Path cacheDir, long maxBytes) {
        this.root = cacheDir.toAbsolutePath().normalize();
        this.maxBytes = Math.max(8L * 1024 * 1024, maxBytes);
    }

    static final class Key {
        final String pluginSha256;
        final String targetServer;
        final String serverBuild;
        final String viaPluginVersion;
        final String rulesetVersion;
        final String patchConfigDigest;
        final String className;
        final String originalClassSha256;
        final String keyHash;

        Key(String pluginSha256, String targetServer, String serverBuild, String viaPluginVersion,
            String rulesetVersion, String patchConfigDigest, String className, String originalClassSha256) {
            this.pluginSha256 = requireHex(pluginSha256, 64);
            this.targetServer = targetServer;
            this.serverBuild = serverBuild;
            this.viaPluginVersion = viaPluginVersion;
            this.rulesetVersion = requireNonEmpty(rulesetVersion);
            this.patchConfigDigest = requireHex(patchConfigDigest, 64);
            this.className = className;
            this.originalClassSha256 = requireHex(originalClassSha256, 64);
            this.keyHash = Hashing.sha256((SCHEMA + "|" + pluginSha256 + "|" + targetServer + "|" + serverBuild
                    + "|" + viaPluginVersion + "|" + rulesetVersion + "|" + patchConfigDigest + "|" + className
                    + "|" + originalClassSha256).getBytes(StandardCharsets.UTF_8));
        }
    }

    private static final class Meta {
        int schema;
        String keyHash;
        String pluginSha256;
        String targetServer;
        String serverBuild;
        String viaPluginVersion;
        String rulesetVersion;
        String patchConfigDigest;
        String className;
        String originalClassSha256;
        String transformedSha256;
        int length;
    }

    private Path entryDir(Key key) {
        if (!key.keyHash.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("invalid cache key");
        }
        Path dir = root.resolve("v1").resolve(key.keyHash.substring(0, 2));
        Path normalized = dir.toAbsolutePath().normalize();
        if (!normalized.startsWith(root)) {
            throw new IllegalArgumentException("cache path escapes root");
        }
        return normalized;
    }

    byte[] get(Key key) {
        synchronized (lock) {
            Path metaPath = entryDir(key).resolve(key.keyHash + ".meta.json");
            Path dataPath = entryDir(key).resolve(key.keyHash + ".bin");
            try {
                if (!Files.isRegularFile(metaPath) || !Files.isRegularFile(dataPath)) {
                    return null;
                }
                if (Files.size(metaPath) > 16 * 1024 || Files.size(dataPath) > ViaConstants.MAX_CLASS_BYTES) {
                    deleteEntry(metaPath, dataPath);
                    return null;
                }
                Meta meta = GSON.fromJson(Files.readString(metaPath, StandardCharsets.UTF_8), Meta.class);
                if (meta == null || meta.schema != SCHEMA || !key.keyHash.equals(meta.keyHash)
                        || !key.pluginSha256.equals(meta.pluginSha256)
                        || !key.targetServer.equals(meta.targetServer)
                        || !key.serverBuild.equals(meta.serverBuild)
                        || !key.viaPluginVersion.equals(meta.viaPluginVersion)
                        || !key.rulesetVersion.equals(meta.rulesetVersion)
                        || !key.patchConfigDigest.equals(meta.patchConfigDigest)
                        || !key.className.equals(meta.className)
                        || !key.originalClassSha256.equals(meta.originalClassSha256)) {
                    deleteEntry(metaPath, dataPath);
                    return null;
                }
                byte[] bytes = Files.readAllBytes(dataPath);
                if (bytes.length != meta.length || !Hashing.sha256(bytes).equals(meta.transformedSha256)) {
                    deleteEntry(metaPath, dataPath);
                    return null;
                }
                return bytes;
            } catch (IOException | RuntimeException e) {
                deleteEntry(metaPath, dataPath);
                return null;
            }
        }
    }

    void put(Key key, byte[] transformed) {
        if (transformed == null || transformed.length == 0 || transformed.length > ViaConstants.MAX_CLASS_BYTES) {
            return;
        }
        synchronized (lock) {
            try {
                Path dir = entryDir(key);
                Files.createDirectories(dir);
                if (totalBytes() + transformed.length > maxBytes) {
                    evictOldest(transformed.length);
                }
                Meta meta = new Meta();
                meta.schema = SCHEMA;
                meta.keyHash = key.keyHash;
                meta.pluginSha256 = key.pluginSha256;
                meta.targetServer = key.targetServer;
                meta.serverBuild = key.serverBuild;
                meta.viaPluginVersion = key.viaPluginVersion;
                meta.rulesetVersion = key.rulesetVersion;
                meta.patchConfigDigest = key.patchConfigDigest;
                meta.className = key.className;
                meta.originalClassSha256 = key.originalClassSha256;
                meta.transformedSha256 = Hashing.sha256(transformed);
                meta.length = transformed.length;
                Path dataTmp = Files.createTempFile(dir, key.keyHash + "-", ".bin.tmp");
                Files.write(dataTmp, transformed);
                move(dataTmp, dir.resolve(key.keyHash + ".bin"));
                Path metaTmp = Files.createTempFile(dir, key.keyHash + "-", ".meta.tmp");
                Files.writeString(metaTmp, GSON.toJson(meta), StandardCharsets.UTF_8);
                move(metaTmp, dir.resolve(key.keyHash + ".meta.json"));
            } catch (IOException | RuntimeException ignored) {
                // A cache write failure must never fail plugin class loading.
            }
        }
    }

    private static void move(Path tmp, Path target) throws IOException {
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private long totalBytes() {
        if (!Files.isDirectory(root.resolve("v1"))) {
            return 0;
        }
        try (Stream<Path> stream = Files.walk(root.resolve("v1"))) {
            return stream.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (IOException e) {
                    return 0;
                }
            }).sum();
        } catch (IOException e) {
            return 0;
        }
    }

    private void evictOldest(long needed) {
        List<Path> files = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(root.resolve("v1"))) {
            stream.filter(Files::isRegularFile).forEach(files::add);
        } catch (IOException e) {
            return;
        }
        files.sort(Comparator.comparingLong(p -> {
            try {
                return Files.getLastModifiedTime(p).toMillis();
            } catch (IOException e) {
                return 0L;
            }
        }));
        long remaining = totalBytes() + needed - maxBytes;
        for (Path p : files) {
            if (remaining <= 0) {
                break;
            }
            try {
                long size = Files.size(p);
                Files.deleteIfExists(p);
                remaining -= size;
            } catch (IOException ignored) {
                // best-effort eviction
            }
        }
    }

    private static void deleteEntry(Path meta, Path data) {
        try {
            Files.deleteIfExists(meta);
            Files.deleteIfExists(data);
        } catch (IOException ignored) {
            // ignore
        }
    }

    static boolean deleteByPluginSha(Path cacheDir, String pluginSha) {
        Path root = cacheDir.toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            return false;
        }
        boolean deleted = false;
        try (Stream<Path> stream = Files.walk(root)) {
            List<Path> metaFiles = stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".meta.json")).toList();
            for (Path metaPath : metaFiles) {
                try {
                    if (Files.size(metaPath) > 16 * 1024) {
                        continue;
                    }
                    Meta meta = GSON.fromJson(Files.readString(metaPath, StandardCharsets.UTF_8), Meta.class);
                    if (meta != null && pluginSha.equals(meta.pluginSha256)) {
                        String base = metaPath.getFileName().toString().replace(".meta.json", "");
                        Files.deleteIfExists(metaPath);
                        Files.deleteIfExists(metaPath.resolveSibling(base + ".bin"));
                        deleted = true;
                    }
                } catch (IOException | RuntimeException ignored) {
                    // skip malformed cache metadata
                }
            }
        } catch (IOException e) {
            return false;
        }
        return deleted;
    }

    static boolean clearAll(Path cacheDir) {
        Path root = cacheDir.toAbsolutePath().normalize();
        if (!Files.exists(root)) {
            return true;
        }
        if (!root.startsWith(cacheDir.toAbsolutePath().normalize())) {
            return false;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            List<Path> paths = stream.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                if (!p.equals(root) && !p.toAbsolutePath().normalize().startsWith(root)) {
                    return false;
                }
                Files.deleteIfExists(p);
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static String requireHex(String value, int length) {
        if (value == null || value.length() != length || !value.matches("[0-9a-f]+")) {
            throw new IllegalArgumentException("invalid sha256 value");
        }
        return value;
    }

    private static String requireNonEmpty(String value) {
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("empty value");
        }
        return value;
    }

    String describe() {
        return String.format(Locale.ROOT, "AgentBytecodeCache[root=%s,maxBytes=%d]", root, maxBytes);
    }
}
