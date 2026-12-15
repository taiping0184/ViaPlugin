package viaplugin.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;

/** Discovery helpers for plugin JARs inside a server's plugins directory. */
public final class PluginFiles {
    private PluginFiles() {
    }

    public static Path pluginsDir() {
        String configured = System.getProperty("viaplugin.pluginsDir");
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured).toAbsolutePath().normalize();
        }
        return Path.of(System.getProperty("user.dir", "."), ViaConstants.PLUGINS_DIR_NAME).toAbsolutePath().normalize();
    }

    public static Path dataDir(Path pluginsDir) {
        return pluginsDir.resolve(ViaConstants.DATA_DIR_NAME);
    }

    public static boolean isViaPluginJar(Path jar) {
        String name = jar.getFileName().toString();
        return name.equals("ViaPlugin.jar") || name.matches("ViaPlugin-[0-9].*\\.jar");
    }

    /** Lists regular plugin JAR files; symlinks and files outside the plugins dir are ignored. */
    public static List<Path> listPluginJars(Path pluginsDir) {
        List<Path> result = new ArrayList<>();
        if (!Files.isDirectory(pluginsDir)) {
            return result;
        }
        try (Stream<Path> stream = Files.list(pluginsDir)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> !Files.isSymbolicLink(p))
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .filter(p -> !isViaPluginJar(p))
                    .filter(p -> {
                        try {
                            return Files.size(p) <= ViaConstants.MAX_PLUGIN_JAR_BYTES;
                        } catch (IOException e) {
                            return false;
                        }
                    })
                    .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                    .forEach(p -> {
                        Path normalized = p.toAbsolutePath().normalize();
                        if (normalized.startsWith(pluginsDir)) {
                            result.add(normalized);
                        }
                    });
        } catch (IOException ignored) {
            // An unreadable plugins directory is reported as an empty list; callers surface it.
        }
        return result;
    }

    /** Finds a plugin by file name (with or without .jar) or by plugin metadata name. */
    public static Optional<Path> findPluginJar(Path pluginsDir, String query, java.util.function.Function<Path, String> metadataNameLookup) {
        if (query == null || query.isBlank()) {
            return Optional.empty();
        }
        String wanted = query.trim();
        String wantedJar = wanted.toLowerCase(Locale.ROOT).endsWith(".jar") ? wanted.toLowerCase(Locale.ROOT) : wanted.toLowerCase(Locale.ROOT) + ".jar";
        List<Path> jars = listPluginJars(pluginsDir);
        for (Path jar : jars) {
            if (jar.getFileName().toString().toLowerCase(Locale.ROOT).equals(wantedJar)) {
                return Optional.of(jar);
            }
        }
        for (Path jar : jars) {
            String metaName = metadataNameLookup.apply(jar);
            if (metaName != null && metaName.equalsIgnoreCase(wanted)) {
                return Optional.of(jar);
            }
        }
        // Last resort: base name without .jar equals the query (handles ViaPlugin-xxx name prefixes).
        for (Path jar : jars) {
            String base = jar.getFileName().toString();
            if (base.toLowerCase(Locale.ROOT).startsWith(wanted.toLowerCase(Locale.ROOT) + "-")) {
                return Optional.of(jar);
            }
        }
        return Optional.empty();
    }

    public static String baseName(Path jar) {
        String name = jar.getFileName().toString();
        return name.toLowerCase(Locale.ROOT).endsWith(".jar") ? name.substring(0, name.length() - 4) : name;
    }
}
