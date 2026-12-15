package viaplugin.viamapping;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import viaplugin.core.ViaConstants;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Version/package manifest consumed by ViaInstaller (or any installer implementing the same
 * interface): target detection, package selection, format/code compatibility, SHA-256 verification
 * and offline/rollback planning. The manifest is deterministic (no timestamp).
 */
public final class InstallerManifest {
    public static final String SCHEMA = "via-installer-manifest/v1";
    public static final String INSTALL_PATH = "plugins/ViaPlugin/mappings";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private InstallerManifest() {
    }

    public static JsonObject build(Path packDir, MappingPack pack) throws IOException {
        JsonObject root = new JsonObject();
        root.addProperty("schema", SCHEMA);
        root.addProperty("targetServer", pack.targetVersion);
        root.addProperty("targetBuild", pack.targetBuild == null ? "" : pack.targetBuild);
        root.addProperty("dataVersion", pack.dataVersion);
        root.addProperty("formatVersion", pack.formatVersion);
        root.addProperty("runtimeLoader", "vpm-3");
        root.addProperty("installPath", INSTALL_PATH);
        root.addProperty("codeCompatibility", "ViaPlugin " + ViaConstants.VERSION + " (vpm-3 loader; legacy vpm-2 packages remain readable)");
        root.addProperty("rulesetVersion", ViaConstants.RULESET_VERSION);
        root.addProperty("launcherSha256", ViaConstants.PAPER_LAUNCHER_SHA256);
        root.addProperty("detectedServerCommand", "version");
        root.addProperty("packageFile", "mapping-data");
        root.addProperty("transformerRevision", ViaConstants.TRANSFORMER_REVISION);
        root.addProperty("license", "Code is Apache-2.0; mapping data is GPL-3.0-provenance and must be installed as a separate data pack");
        root.addProperty("offlineInstall", true);
        root.addProperty("rollback", "Keep the previous mappings directory (or its backup) and replace plugins/ViaPlugin/mappings atomically; then restart the server.");

        JsonArray sources = new JsonArray();
        for (String version : pack.sourceVersions) {
            MappingPack.SourceData sd = pack.source(version);
            JsonObject s = new JsonObject();
            s.addProperty("version", version);
            s.addProperty("craftBukkitToken", sd.token == null ? "" : sd.token);
            s.addProperty("resource", sd.resource);
            s.addProperty("sha256", sd.sha256);
            s.addProperty("classes", sd.classes.size());
            s.addProperty("methods", sd.methodCount);
            s.addProperty("fields", sd.fieldCount);
            sources.add(s);
        }
        root.add("supportedSourceVersions", sources);

        JsonArray files = new JsonArray();
        List<Path> regular = new ArrayList<>();
        try (Stream<Path> stream = Files.list(packDir)) {
            stream.filter(InstallerManifest::isPackageFile).sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .forEach(regular::add);
        }
        for (Path file : regular) {
            JsonObject f = new JsonObject();
            f.addProperty("file", file.getFileName().toString());
            f.addProperty("size", Files.size(file));
            f.addProperty("sha256", MappingGenerator.sha256(file));
            files.add(f);
        }
        root.add("files", files);

        JsonObject conflicts = new JsonObject();
        conflicts.addProperty("count", pack.conflicts.size());
        Path conflictsFile = packDir.resolve("conflicts.json");
        if (Files.isRegularFile(conflictsFile)) {
            conflicts.addProperty("resource", "conflicts.json");
            conflicts.addProperty("sha256", MappingGenerator.sha256(conflictsFile));
        }
        root.add("conflicts", conflicts);

        // Installer query helpers (so an installer does not need to parse binary data).
        JsonObject compatibility = new JsonObject();
        compatibility.addProperty("acceptsDataVersion", "vpm-3");
        compatibility.addProperty("acceptsLegacyDataVersion", "vpm-2");
        compatibility.addProperty("installDirectoryMustContain", "metadata.json");
        compatibility.addProperty("sourceVersionSelection", "exact source version or CraftBukkit token; ambiguous tokens (R6) require verified source pin or consensus");
        root.add("installerChecks", compatibility);
        return root;
    }

    private static boolean isPackageFile(Path path) {
        String name = path.getFileName().toString();
        return Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && (name.endsWith(".bin.gz") || name.equals("metadata.json") || name.equals("conflicts.json")
                    || name.equals("LICENSE-GPL-3.0.txt"));
    }

    public static void write(Path packDir, Path outputFile) throws IOException {
        MappingPack pack = MappingPack.load(packDir);
        JsonObject manifest = build(packDir, pack);
        Files.createDirectories(outputFile.toAbsolutePath().normalize().getParent());
        Files.writeString(outputFile, GSON.toJson(manifest) + "\n", StandardCharsets.UTF_8);
    }

    /** Read/validate an installed mapping directory against a manifest's file list (installer use). */
    public static Map<String, Object> validateInstalled(Path dir, JsonObject manifest) throws IOException {
        Map<String, Object> result = new LinkedHashMap<>();
        List<String> errors = new ArrayList<>();
        try {
            // Reconstruct from a runtime-trusted pack. Never resolve a path supplied by the manifest.
            viaplugin.mapping.MappingEngine.loadDirectory(dir);
            MappingPack pack = MappingPack.load(dir);
            errors.addAll(pack.integrityErrors);
            if (!build(dir, pack).equals(manifest)) errors.add("manifest does not match installed pack and runtime");
        } catch (IOException | RuntimeException failure) {
            errors.add("invalid installed package: " + failure.getMessage());
        }
        result.put("valid", errors.isEmpty());
        result.put("errors", errors);
        result.put("installPath", INSTALL_PATH);
        result.put("targetServer", ViaConstants.TARGET_SERVER);
        return result;
    }
}
