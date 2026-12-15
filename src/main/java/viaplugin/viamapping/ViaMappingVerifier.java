package viaplugin.viamapping;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.util.CheckClassAdapter;
import viaplugin.mapping.MappingEngine;
import viaplugin.mapping.RemapResult;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Layered verification for a mapping package. Layers that cannot be executed in the current
 * invocation are reported as SKIPPED with a concrete reason; SKIPPED is never treated as PASS.
 */
public final class ViaMappingVerifier {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public static final class Layer {
        public final String id;
        public final String status;
        public final String detail;

        public Layer(String id, String status, String detail) {
            this.id = id;
            this.status = status;
            this.detail = detail;
        }
    }

    private ViaMappingVerifier() {
    }

    public static List<Layer> verify(Path workspace, String from, String to, Path packDir, List<Path> fixtureJars,
                                      Path integrationSummary) {
        List<Layer> layers = new ArrayList<>();
        MappingPack pack;
        try {
            pack = MappingPack.load(packDir);
        } catch (Exception e) {
            layers.add(new Layer("1-data-integrity", "FAIL", "cannot load pack " + packDir + ": " + e.getMessage()));
            layers.add(new Layer("2-symbol-validation", "SKIPPED", "pack did not load"));
            layers.add(new Layer("3-bytecode-validation", "SKIPPED", "pack did not load"));
            layers.add(new Layer("4-isolated-jvm", "SKIPPED", "pack did not load"));
            layers.add(new Layer("5-real-paper-integration", "SKIPPED", "pack did not load"));
            layers.add(new Layer("6-real-plugin-function", "SKIPPED", "pack did not load"));
            return layers;
        }
        // ---- Layer 1: data integrity
        boolean integrityOk = pack.integrityErrors.isEmpty()
                && pack.formatVersion == 3 && "vpm-3".equals(pack.dataVersion)
                && to.equals(pack.targetVersion) && pack.sources.containsKey(from)
                && pack.targetClasses.size() > 1000;
        String integrityDetail = integrityOk
                ? "metadata/target/source hashes and binary formats valid; target=" + pack.targetVersion
                + " sources=" + pack.sourceVersions + " targetClasses=" + pack.targetClasses.size()
                : "errors=" + pack.integrityErrors + " format=" + pack.formatVersion + " dataVersion=" + pack.dataVersion
                + " target=" + pack.targetVersion + " hasSource=" + pack.sources.containsKey(from);
        layers.add(new Layer("1-data-integrity", integrityOk ? "PASS" : "FAIL", integrityDetail));

        // ---- Layer 2: symbol validation
        MappingAnalyzer.Report analysis = MappingAnalyzer.analyze(pack, List.of());
        MappingAnalyzer.SourceCoverage cov = analysis.coverage.get(from);
        if (cov == null) {
            layers.add(new Layer("2-symbol-validation", "FAIL", "source version " + from + " is absent from the pack"));
        } else {
            boolean symbolOk = cov.classesWithTarget + cov.classesMissingTarget == cov.totalClassMappings
                    && cov.methodsVerified + cov.methodsMissingTarget + cov.methodsOwnerClassMissing == cov.totalMethodMappings
                    && cov.fieldsVerified + cov.fieldsMissingTarget + cov.fieldsOwnerClassMissing == cov.totalFieldMappings;
            String detail = "target symbols resolved for " + cov.classesWithTarget + "/" + cov.totalClassMappings + " classes, "
                    + cov.methodsVerified + "/" + cov.totalMethodMappings + " methods, "
                    + cov.fieldsVerified + "/" + cov.totalFieldMappings + " fields; mapped classes without target="
                    + cov.classesMissingTarget + " (renamed subset=" + cov.renamedClassesMissingTarget
                    + "); missing target members (methods/fields)=" + cov.methodsMissingTarget + "/" + cov.fieldsMissingTarget
                    + "; owner-class missing (methods/fields)=" + cov.methodsOwnerClassMissing + "/" + cov.fieldsOwnerClassMissing
                    + "; candidates=" + cov.candidates + "; unsupported=" + cov.unsupported
                    + " (missing symbols are fail-closed, not runtime rules)";
            layers.add(new Layer("2-symbol-validation", symbolOk ? "PASS" : "FAIL", detail));
        }

        // ---- Layer 3: bytecode validation (remap real fixture classes with the generated pack, then ASM-check)
        List<Path> fixtures = new ArrayList<>();
        if (fixtureJars != null) {
            for (Path p : fixtureJars) if (Files.isRegularFile(p)) fixtures.add(p);
        }
        if (fixtures.isEmpty()) {
            Path built = workspace.resolve("test-fixtures/plugins-built");
            if (Files.isDirectory(built)) {
                try (var s = Files.list(built)) {
                    s.filter(Files::isRegularFile)
                            .filter(p -> p.getFileName().toString().startsWith("legacy-" + from))
                            .filter(p -> p.getFileName().toString().endsWith(".jar"))
                            .sorted().forEach(fixtures::add);
                } catch (IOException ignored) {
                    // none
                }
            }
        }
        if (fixtures.isEmpty()) {
            layers.add(new Layer("3-bytecode-validation", "SKIPPED",
                    "no fixture jar found for source " + from + " (expected test-fixtures/plugins-built/legacy-" + from + "*.jar or --fixture)"));
        } else if (!covValidForBytecode(pack, from)) {
            layers.add(new Layer("3-bytecode-validation", "SKIPPED", "source " + from + " absent from pack"));
        } else {
            try {
                MappingEngine engine = MappingEngine.loadDirectory(packDir);
                if (!engine.hasSourceVersion(from)) {
                    layers.add(new Layer("3-bytecode-validation", "SKIPPED",
                            "MappingEngine loaded from " + packDir + " does not contain source " + from));
                } else {
                    int classes = 0;
                    int transformed = 0;
                    int unchanged = 0;
                    int unsupported = 0;
                    int checkErrors = 0;
                    List<String> failures = new ArrayList<>();
                    for (Path fixture : fixtures) {
                        try (ZipFile zip = new ZipFile(fixture.toFile())) {
                            for (ZipEntry entry : Collections.list(zip.entries())) {
                                if (entry.isDirectory() || !entry.getName().endsWith(".class")) continue;
                                byte[] bytes;
                                try (InputStream in = zip.getInputStream(entry)) {
                                    bytes = in.readNBytes(viaplugin.core.ViaConstants.MAX_CLASS_BYTES + 1);
                                    if (bytes.length > viaplugin.core.ViaConstants.MAX_CLASS_BYTES)
                                        throw new IOException("oversized class");
                                }
                                classes++;
                                RemapResult result = engine.remapClass(bytes, from, true);
                                if (result.status() == RemapResult.Status.TRANSFORMED) transformed++;
                                else if (result.status() == RemapResult.Status.UNCHANGED) unchanged++;
                                else {
                                    unsupported++;
                                    if (failures.size() < 5) {
                                        failures.add(fixture.getFileName() + "!" + entry.getName() + ": " + result.issues());
                                    }
                                }
                                byte[] outBytes = result.bytes();
                                try {
                                    ClassReader reader = new ClassReader(outBytes);
                                    ClassWriter writer = new ClassWriter(0);
                                    reader.accept(new CheckClassAdapter(writer, true), ClassReader.EXPAND_FRAMES);
                                } catch (RuntimeException e) {
                                    checkErrors++;
                                    if (failures.size() < 5) {
                                        failures.add(fixture.getFileName() + "!" + entry.getName() + " ASM: " + e.getMessage());
                                    }
                                }
                            }
                        }
                    }
                    boolean ok = transformed > 0 && checkErrors == 0 && unsupported == 0;
                    String detail = "fixtures=" + fixtures.stream().map(p -> p.getFileName().toString()).toList()
                            + " classes=" + classes + " transformed=" + transformed + " unchanged=" + unchanged
                            + " unsupported=" + unsupported + " asmCheckErrors=" + checkErrors
                            + (failures.isEmpty() ? "" : " failures=" + failures);
                    layers.add(new Layer("3-bytecode-validation", ok ? "PASS" : "FAIL", detail));
                }
            } catch (Exception e) {
                layers.add(new Layer("3-bytecode-validation", "FAIL",
                        e.getClass().getSimpleName() + ": " + e.getMessage()));
            }
        }

        Path results = workspace.resolve("build/test-results");
        String metadata;
        String agent;
        try {
            metadata = MappingPack.sha256(packDir.resolve("metadata.json"));
            agent = MappingPack.sha256(workspace.resolve("build/libs/ViaPlugin.jar"));
        } catch (IOException ex) {
            for (String id : List.of("4-isolated-jvm", "5-real-paper-integration", "6-real-plugin-function"))
                layers.add(new Layer(id, "SKIPPED", "cannot bind evidence: " + ex.getMessage()));
            return layers;
        }
        // Local evidence is a regression record, never a signature or a per-plugin repair claim.
        Path isolated = results.resolve("agentTest/verified-pack.txt");
        try {
            boolean matching = Files.isRegularFile(isolated)
                    && Files.readAllLines(isolated).equals(List.of(metadata, agent));
            layers.add(new Layer("4-isolated-jvm", matching ? "PASS" : "SKIPPED",
                    "agentTest isolated classloader control, shared across sources; matching pack and agent=" + matching));
        } catch (IOException ex) {
            layers.add(new Layer("4-isolated-jvm", "FAIL", ex.toString()));
        }
        Path integration = integrationSummary != null ? integrationSummary : results.resolve("integration/summary.json");
        layers.add(serverEvidence("5-real-paper-integration", integration, metadata, agent, to, from, fixtures));
        layers.add(serverEvidence("6-real-plugin-function", results.resolve("thirdparty/summary-TC.json"),
                metadata, agent, to, null, List.of()));
        return layers;
    }

    private static Layer serverEvidence(String id, Path path, String digest, String agent, String to,
            String from, List<Path> fixtures) {
        if (!Files.isRegularFile(path)) return new Layer(id, "SKIPPED", "missing " + path);
        try {
            JsonObject root = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
            JsonObject group = root;
            if (from != null) {
                group = null;
                for (var entry : root.getAsJsonArray("groupResults")) {
                    if ("C".equals(entry.getAsJsonObject().get("group").getAsString())) group = entry.getAsJsonObject();
                }
                if (group == null) return new Layer(id, "SKIPPED", "no C group");
            }
            if (!group.has("mappingSha256") || !digest.equals(group.get("mappingSha256").getAsString())
                    || !group.has("agentSha256") || !agent.equals(group.get("agentSha256").getAsString())
                    || !to.equals(group.get("serverVersion").getAsString()))
                return new Layer(id, "SKIPPED", "unbound or stale evidence " + path);
            if (from != null) {
                String fixture = "legacy-" + from + "-nms.jar";
                String probe = "[VIAPLUGIN-PROBE] legacy-" + from + "-nms=ok";
                boolean found = false;
                for (Path jar : fixtures) {
                    if (jar.getFileName().toString().equals(fixture)
                            && MappingPack.sha256(jar).equals(group.getAsJsonObject("fixtureHashes").get(fixture).getAsString()))
                        found = true;
                }
                if (!found) return new Layer(id, "SKIPPED", "no matching fixture " + fixture);
                boolean observed = false;
                for (var line : group.getAsJsonArray("probeOk")) observed |= line.getAsString().endsWith(probe);
                boolean pass = group.get("viaPluginAgent").getAsBoolean() && observed
                        && "PASS".equals(group.get("status").getAsString()) && "PASS".equals(root.get("status").getAsString());
                return new Layer(id, pass ? "PASS" : "FAIL", "C group, matching agent, pack and fixture; " + probe);
            }
            boolean pass = "TC".equals(group.get("group").getAsString()) && group.get("viaPlugin").getAsBoolean()
                    && "COMPLETED".equals(group.get("status").getAsString()) && group.get("serverStarted").getAsBoolean()
                    && "0".equals(group.get("serverExitCode").getAsString());
            java.util.Set<String> checks = new java.util.HashSet<>();
            for (var check : group.getAsJsonArray("functionalChecks")) {
                var c = check.getAsJsonObject();
                pass &= "PASS".equals(c.get("status").getAsString()) && checks.add(c.get("id").getAsString());
            }
            pass &= checks.containsAll(List.of("viaversion-command", "viaversion-list", "viabackwards-protocols",
                    "viarewind-protocols", "placeholderapi-version", "chunky-chunk-generation", "skript-script-command",
                    "tab-command", "vault-info", "worldedit-version", "worldedit-block-edit", "skinsrestorer-command-help"));
            return new Layer(id, pass ? "PASS" : "FAIL", "TC target regression only, checks=" + checks.size()
                    + "; does not prove a source-specific fix or native A/B/C");
        } catch (IOException | RuntimeException e) {
            return new Layer(id, "FAIL", path + " " + e);
        }
    }

    private static boolean covValidForBytecode(MappingPack pack, String from) {
        return pack.sources.containsKey(from);
    }

    public static Map<String, Object> toMap(String from, String to, Path packDir, List<Layer> layers) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("tool", "ViaMapping");
        root.put("schema", "via-mapping-verify/v1");
        root.put("from", from);
        root.put("to", to);
        root.put("pack", packDir.toAbsolutePath().normalize().toString());
        List<Map<String, Object>> list = new ArrayList<>();
        boolean anyFail = false;
        for (Layer l : layers) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", l.id);
            m.put("status", l.status);
            m.put("detail", l.detail);
            list.add(m);
            if (l.status.equals("FAIL")) anyFail = true;
        }
        root.put("layers", list);
        root.put("status", anyFail ? "FAIL" : layers.stream().allMatch(l -> l.status.equals("PASS")) ? "PASS" : "PASS_WITH_SKIPPED");
        return root;
    }
}
