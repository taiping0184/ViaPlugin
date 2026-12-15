package viaplugin.paper;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import viaplugin.core.Hashing;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Safe cache maintenance on the plugin side. Operates only inside
 * {@code plugins/ViaPlugin/cache} and never follows symlinks outside it.
 */
final class CacheFiles {
    private CacheFiles() {
    }

    record Stats(long files, long bytes) {
    }

    static Stats stats(Path cacheDir) {
        Path root = cacheDir.toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            return new Stats(0, 0);
        }
        long[] result = {0, 0};
        try (Stream<Path> stream = Files.walk(root)) {
            stream.filter(Files::isRegularFile).forEach(p -> {
                try {
                    result[0]++;
                    result[1] += Files.size(p);
                } catch (IOException ignored) {
                    // ignore unreadable files in the size report
                }
            });
        } catch (IOException ignored) {
            // return what was counted
        }
        return new Stats(result[0], result[1]);
    }

    /** @return true if the cache directory was cleared safely. */
    static boolean clear(Path dataDir, Path cacheDir) {
        Path root = dataDir.toAbsolutePath().normalize();
        Path cache = cacheDir.toAbsolutePath().normalize();
        if (!cache.startsWith(root) || cache.equals(root)) {
            return false;
        }
        if (!Files.exists(cache)) {
            return true;
        }
        try (Stream<Path> stream = Files.walk(cache)) {
            List<Path> paths = stream.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                Path normalized = p.toAbsolutePath().normalize();
                if (!normalized.startsWith(cache)) {
                    return false;
                }
                Files.deleteIfExists(p);
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Removes cache entries belonging to one original plugin SHA-256 by reading the
     * entry metadata. Used when the agent is not reachable.
     *
     * @return number of entries removed, or -1 on error
     */
    static int deleteByPluginSha(Path dataDir, Path cacheDir, String pluginSha) {
        if (pluginSha == null || !pluginSha.matches("[0-9a-f]{64}")) {
            return -1;
        }
        Path root = dataDir.toAbsolutePath().normalize();
        Path cache = cacheDir.toAbsolutePath().normalize();
        if (!cache.startsWith(root)) {
            return -1;
        }
        if (!Files.isDirectory(cache)) {
            return 0;
        }
        int removed = 0;
        try (Stream<Path> stream = Files.walk(cache)) {
            List<Path> metas = stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".meta.json")).toList();
            for (Path metaPath : metas) {
                if (!metaPath.toAbsolutePath().normalize().startsWith(cache)) {
                    continue;
                }
                try {
                    if (Files.size(metaPath) > 16 * 1024) {
                        continue;
                    }
                    JsonElement parsed = JsonParser.parseString(Files.readString(metaPath, StandardCharsets.UTF_8));
                    if (!parsed.isJsonObject()) {
                        continue;
                    }
                    JsonObject obj = parsed.getAsJsonObject();
                    JsonElement sha = obj.get("pluginSha256");
                    if (sha != null && sha.isJsonPrimitive() && pluginSha.equals(sha.getAsString())) {
                        String name = metaPath.getFileName().toString();
                        String base = name.substring(0, name.length() - ".meta.json".length());
                        Path sibling = metaPath.resolveSibling(base + ".bin");
                        if (sibling.toAbsolutePath().normalize().startsWith(cache)) {
                            Files.deleteIfExists(sibling);
                        }
                        Files.deleteIfExists(metaPath);
                        removed++;
                    }
                } catch (IOException | RuntimeException ignored) {
                    // skip malformed metadata
                }
            }
        } catch (IOException e) {
            return -1;
        }
        return removed;
    }

    static String digestOf(Path file) {
        try {
            return Hashing.sha256(file);
        } catch (IOException e) {
            return null;
        }
    }
}
