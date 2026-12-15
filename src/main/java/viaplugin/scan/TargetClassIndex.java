package viaplugin.scan;

import viaplugin.core.ViaConstants;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Read-only index of class names present in the target Paper server JAR. The index is
 * used to distinguish target NMS/API names from legacy or missing ones. If the jar is
 * not available the scanner degrades gracefully to heuristics plus unverified warnings.
 */
public final class TargetClassIndex {
    private static final String DEFAULT_RELATIVE_JAR =
            ".cache/paper-bootstrap-26.1.2/versions/26.1.2/paper-26.1.2.jar";
    private static final String PROPERTY = "viaplugin.scan.targetJar";
    private static final Map<CacheKey, TargetClassIndex> CACHE = new ConcurrentHashMap<>();

    private final Path jarPath;
    private final Set<String> classNames;
    private final boolean available;

    private TargetClassIndex(Path jarPath, Set<String> classNames, boolean available) {
        this.jarPath = jarPath;
        this.classNames = classNames;
        this.available = available;
    }

    /** Resolve the default target server jar path (system property first, then project-relative cache path). */
    public static Path defaultTargetJar() {
        String override = System.getProperty(PROPERTY);
        if (override != null && !override.isBlank()) {
            return Paths.get(override).toAbsolutePath().normalize();
        }
        return Paths.get(DEFAULT_RELATIVE_JAR).toAbsolutePath().normalize();
    }

    /**
     * Load (or reuse a cached) class index for the given jar. Returns {@code null} when
     * the jar does not exist or cannot be read; never throws and never modifies the jar.
     */
    public static TargetClassIndex load(Path targetJar) {
        if (targetJar == null) {
            return null;
        }
        try {
            Path abs = targetJar.toAbsolutePath().normalize();
            if (!Files.isRegularFile(abs)) {
                return null;
            }
            long size = Files.size(abs);
            long mtime = Files.getLastModifiedTime(abs).toMillis();
            // The Paper server jar contains server/CraftBukkit classes but not the Bukkit/Paper API
            // classes (those ship as paper-api under libraries/). Index them too so API classes are
            // not falsely reported as missing by the scanner on a real server.
            List<Path> apiJars = findApiJars(abs);
            StringBuilder apiSignature = new StringBuilder();
            for (Path apiJar : apiJars) {
                try {
                    apiSignature.append(apiJar).append(':').append(Files.size(apiJar)).append(':')
                            .append(Files.getLastModifiedTime(apiJar).toMillis()).append(';');
                } catch (IOException ignored) {
                    // ignore unreadable optional API jar
                }
            }
            CacheKey key = new CacheKey(abs.toString(), size, mtime, apiSignature.toString());
            TargetClassIndex cached = CACHE.get(key);
            if (cached != null) {
                return cached;
            }
            Set<String> names = readClassNames(abs);
            for (Path apiJar : apiJars) {
                try {
                    names.addAll(readClassNames(apiJar));
                } catch (IOException | RuntimeException ignored) {
                    // The server index alone is still useful; API checks may be less complete.
                }
            }
            TargetClassIndex index = new TargetClassIndex(abs, Set.copyOf(names), true);
            CACHE.put(key, index);
            return index;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * Locates paper-api JAR(s) belonging to the running Paper installation without any
     * network access. Supports an explicit {@code viaplugin.scan.apiJar} override and the
     * standard {@code libraries/io/papermc/paper/paper-api/...} layout next to the server
     * jar's root directory. Missing API jars simply skip API-completeness checks.
     */
    private static List<Path> findApiJars(Path targetJar) {
        LinkedHashSet<Path> result = new LinkedHashSet<>();
        String override = System.getProperty("viaplugin.scan.apiJar");
        if (override != null && !override.isBlank()) {
            try {
                Path p = Paths.get(override).toAbsolutePath().normalize();
                if (Files.isRegularFile(p)) {
                    result.add(p);
                }
            } catch (RuntimeException ignored) {
                // invalid override -> ignore
            }
        }
        List<Path> roots = new ArrayList<>();
        Path dir = targetJar.getParent();
        for (int i = 0; i < 4 && dir != null; i++) {
            roots.add(dir);
            dir = dir.getParent();
        }
        for (Path root : roots) {
            for (String child : new String[]{"libraries", "lib", "versions"}) {
                Path libs = root.resolve(child);
                if (!Files.isDirectory(libs)) {
                    continue;
                }
                try (Stream<Path> stream = Files.walk(libs, 8)) {
                    stream.filter(Files::isRegularFile)
                            .filter(p -> {
                                String name = p.getFileName().toString();
                                return name.startsWith("paper-api-") && name.endsWith(".jar");
                            })
                            .sorted()
                            .forEach(result::add);
                } catch (IOException | RuntimeException ignored) {
                    // best effort
                }
            }
        }
        return new ArrayList<>(result);
    }

    private static Set<String> readClassNames(Path jar) throws IOException {
        Set<String> names = new HashSet<>(32768);
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                if (!name.endsWith(".class")) {
                    continue;
                }
                // Multi-release overlays: use the base class name.
                if (name.startsWith("META-INF/versions/")) {
                    int slash = name.indexOf('/', "META-INF/versions/".length());
                    if (slash > 0) {
                        name = name.substring(slash + 1);
                    }
                }
                if (name.startsWith("/") || name.contains("..")) {
                    continue;
                }
                String dotted = name.substring(0, name.length() - ".class".length()).replace('/', '.');
                if (dotted.equals("module-info") || dotted.endsWith(".module-info")) {
                    continue;
                }
                names.add(dotted);
            }
        }
        return names;
    }

    /** {@code true} if the target jar index was loaded successfully. */
    public boolean available() {
        return available;
    }

    /** Whether the target server contains the given dotted class name (including nested {@code $} names). */
    public boolean contains(String dottedClassName) {
        return available && dottedClassName != null && classNames.contains(dottedClassName);
    }

    /** Number of indexed classes. */
    public int size() {
        return classNames.size();
    }

    /** Absolute path of the indexed target jar. */
    public Path jarPath() {
        return jarPath;
    }

    /** Human-readable description used in the scan report. */
    public String description() {
        return "loaded " + jarPath + " (" + classNames.size() + " classes)";
    }

    private record CacheKey(String path, long size, long mtime, String apiSignature) {
    }

    /** Helper for tests/logging: target server version this index is intended for. */
    public static String targetVersion() {
        return ViaConstants.TARGET_SERVER;
    }

    @Override
    public String toString() {
        return "TargetClassIndex[" + jarPath + ", " + classNames.size() + " classes, available=" + available + "]";
    }

    /** Keep Locale import used on all JDKs (class names are compared as-is). */
    static String normalizeForDisplay(String name) {
        return name == null ? "" : name.toLowerCase(Locale.ROOT);
    }
}
