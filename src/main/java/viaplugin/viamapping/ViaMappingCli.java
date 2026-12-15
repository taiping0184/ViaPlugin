package viaplugin.viamapping;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import viaplugin.viadev.ReferenceScanner;
import viaplugin.viadev.ViaDevEngine;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Standalone ViaMapping CLI (also packaged as ViaMapping.jar). Offline-first, non-interactive,
 * deterministic, with JSON/Markdown output and meaningful exit codes.
 */
public final class ViaMappingCli {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().serializeNulls().create();
    private static final double DEFAULT_SOURCE_WEIGHT = 1.0;

    private ViaMappingCli() {
    }

    public static void main(String[] args) {
        int code = run(args);
        if (code != 0) System.exit(code);
    }

    public static int run(String[] args) {
        try {
            Args a = Args.parse(args);
            String cmd = a.command == null ? "help" : a.command.toLowerCase(Locale.ROOT);
            if (cmd.equals("help") || cmd.equals("--help") || cmd.equals("-h")) {
                printHelp();
                return 0;
            }
            if (cmd.equals("--version") || cmd.equals("version")) {
                System.out.println("ViaMapping " + viaplugin.core.ViaConstants.VERSION);
                return 0;
            }
            switch (cmd) {
                case "versions":
                    return versions(a);
                case "fetch":
                    return fetch(a);
                case "generate":
                    return generate(a);
                case "diff":
                    return diff(a);
                case "verify":
                    return verify(a);
                case "coverage":
                    return coverage(a);
                case "diagnose":
                    return diagnose(a);
                case "update":
                    return update(a);
                case "manifest":
                    return manifest(a);
                default:
                    System.err.println("ViaMapping: unknown command '" + cmd + "'");
                    printHelp();
                    return 2;
            }
        } catch (UsageException e) {
            System.err.println("ViaMapping: " + e.getMessage());
            return 2;
        } catch (Throwable e) {
            System.err.println("ViaMapping error: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            if (e instanceof IOException && e.getCause() != null) {
                System.err.println("  cause: " + e.getCause());
            }
            return 1;
        }
    }

    // ------------------------------------------------------------------ commands

    private static int versions(Args a) throws Exception {
        Path workspace = workspace(a);
        boolean json = a.flag("json");
        Map<String, Object> status = PaperResources.localStatusMap(workspace);
        if (json) {
            System.out.println(GSON.toJson(status));
            return 0;
        }
        System.out.println("Paper version catalog (verified via PaperMC Fill API v3; cached under " + workspace.resolve(".cache") + "):");
        System.out.println(String.format("%-10s %-7s %-7s %-7s %-10s %s", "VERSION", "BUILD", "CHANNEL", "JAVA", "LOCAL", "TOKEN/RESOURCES"));
        for (Object o : (List<?>) status.get("local")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) o;
            PaperResources.LocalResource r = (PaperResources.LocalResource) m.get("local");
            System.out.printf("%-10s %-7s %-7s %-7s %-10s token=%s api=%s reobf=%s%n",
                    m.get("version"), m.get("build"), m.get("channel"), "j" + m.get("javaRequirement"),
                    r.status(), r.serverJar() ? inferToken(workspace, (String) m.get("version")) : "-",
                    r.apiJar() ? "yes" : "no", r.reobfTiny() ? "yes" : "no");
        }
        System.out.println("Verified absent from official Paper builds: " + status.get("absentVersions"));
        return 0;
    }

    private static String inferToken(Path workspace, String version) {
        try {
            PaperResources.LocalResource r = PaperResources.inspect(workspace, version);
            if (!r.bootstrapped()) return "-";
            MappingPack pack = MappingPack.load(workspace.resolve("src/main/resources/mappings"));
            for (String v : pack.sourceVersions) {
                if (v.equals(version)) return pack.source(v).token == null ? "-" : pack.source(v).token;
            }
            // For known P0 mapping versions, expose the token recorded in metadata.
            JsonObject meta = JsonParser.parseString(Files.readString(workspace.resolve("src/main/resources/mappings/metadata.json"), StandardCharsets.UTF_8)).getAsJsonObject();
            if (meta.has("sources")) {
                for (JsonElement e : meta.getAsJsonArray("sources")) {
                    JsonObject s = e.getAsJsonObject();
                    if (s.get("version").getAsString().equals(version)) {
                        return s.has("craftBukkitToken") && !s.get("craftBukkitToken").isJsonNull()
                                ? s.get("craftBukkitToken").getAsString() : "-";
                    }
                }
            }
        } catch (Exception ignored) {
            // optional display
        }
        return "-";
    }

    private static int fetch(Args a) throws Exception {
        Path workspace = workspace(a);
        String version = a.require("version");
        boolean offline = a.flag("offline");
        PaperResources.LocalResource r = PaperResources.fetch(workspace, version, offline);
        if (a.flag("json")) {
            System.out.println(GSON.toJson(r));
        } else {
            System.out.println("fetch " + version + ": status=" + r.status() + " bootstrapped=" + r.bootstrapped()
                    + " server=" + r.serverJarPath() + " api=" + r.apiJarPath() + " reobf=" + r.reobfPath());
            if (r.serverJar()) System.out.println("  serverSha256=" + r.serverJarSha256());
            if (r.reobfTiny()) System.out.println("  reobfSha256=" + r.reobfSha256());
            System.out.println("  resource manifest: " + workspace.resolve(".cache/viamapping/resources/" + version + ".json"));
        }
        return 0;
    }

    private static int generate(Args a) throws Exception {
        Path workspace = workspace(a);
        String to = a.require("to");
        List<String> from = a.values("from");
        if (from.isEmpty()) throw new UsageException("generate requires --from <version[,version...]>");
        boolean offline = a.flag("offline");
        Path output = a.path("output", workspace.resolve("build/viamapping/pack"));
        for (String v : from) PaperResources.fetch(workspace, v, offline);
        PaperResources.fetch(workspace, to, offline);
        List<MappingGenerator.SourceSpec> specs = new ArrayList<>();
        for (String v : from) {
            specs.add(new MappingGenerator.SourceSpec(v, PaperResources.bootstrapDir(workspace, v)));
        }
        long start = System.currentTimeMillis();
        MappingGenerator.Result result = MappingGenerator.generate(to, PaperResources.bootstrapDir(workspace, to), specs, output);
        long elapsed = System.currentTimeMillis() - start;
        MappingPack pack = MappingPack.load(output);
        List<Path> pluginJars = pluginJars(workspace, a);
        MappingAnalyzer.Report analysis = MappingAnalyzer.analyze(pack, pluginJars);
        Path reportDir = a.path("report-dir", workspace.resolve("build/viamapping/analysis/" + to));
        writeAnalysis(reportDir, to, pack, analysis, pluginJars);
        Path manifestOut = a.path("manifest-output", workspace.resolve("build/viamapping/installer-manifest-" + to + ".json"));
        InstallerManifest.write(output, manifestOut);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("command", "generate");
        summary.put("target", to);
        summary.put("sources", from);
        summary.put("output", output.toString());
        summary.put("dataVersion", result.dataVersion());
        summary.put("formatVersion", result.formatVersion());
        summary.put("elapsedMs", elapsed);
        summary.put("targetClasses", result.targetClasses());
        summary.put("sourceInfo", result.sources());
        summary.put("conflicts", result.conflicts());
        summary.put("conflictsByKind", result.conflictsByKind());
        summary.put("analysisSummary", MappingAnalyzer.toJson(analysis, pack).get("summary"));
        summary.put("reportDir", reportDir.toString());
        summary.put("installerManifest", manifestOut.toString());
        if (a.flag("json")) {
            System.out.println(GSON.toJson(summary));
        } else {
            System.out.printf("generate: %s -> %s sources=%s targetClasses=%d conflicts=%d %s elapsedMs=%d%n",
                    from, to, from, result.targetClasses(), result.conflicts(), result.conflictsByKind(), elapsed);
            for (MappingGenerator.SourceInfo si : result.sources()) {
                System.out.printf("  %-8s token=%s classes=%d methods=%d fields=%d missingClass=%d missingMethods=%d "
                                + "missingFields=%d ownerMissingMethods=%d ownerMissingFields=%d%n",
                        si.version(), si.craftBukkitToken(), si.classes(), si.methods(), si.fields(),
                        si.renamedClassesMissingTarget(), si.methodsMissingTarget(), si.fieldsMissingTarget(),
                        si.methodsOwnerClassMissing(), si.fieldsOwnerClassMissing());
            }
            System.out.println("  package=" + output + " analysis=" + reportDir + " manifest=" + manifestOut);
        }
        return 0;
    }

    private static int coverage(Args a) throws Exception {
        Path workspace = workspace(a);
        Path packDir = resolvePack(a, workspace);
        String from = a.value("from");
        String to = a.value("to");
        MappingPack pack = MappingPack.load(packDir);
        if (to != null && !to.equals(pack.targetVersion)) {
            throw new UsageException("pack target is " + pack.targetVersion + " but --to is " + to);
        }
        if (from != null && !pack.sources.containsKey(from)) {
            throw new UsageException("source " + from + " is absent from pack " + packDir + " (available: " + pack.sourceVersions + ")");
        }
        MappingAnalyzer.Report report = MappingAnalyzer.analyze(pack, pluginJars(workspace, a));
        Map<String, Object> json = MappingAnalyzer.toJson(report, pack);
        if (a.flag("json")) {
            writeOrPrint(a, json, null);
            return 0;
        }
        String md = MappingAnalyzer.toMarkdown(report, pack);
        Path out = a.pathOpt("output");
        if (a.flag("md") || (out != null && out.toString().endsWith(".md"))) {
            if (out != null) {
                Files.createDirectories(out.toAbsolutePath().getParent());
                Files.writeString(out, md, StandardCharsets.UTF_8);
                System.out.println("wrote " + out);
            } else {
                System.out.println(md);
            }
            return 0;
        }
        System.out.println("coverage: pack=" + packDir + " target=" + pack.targetVersion + " sources=" + pack.sourceVersions);
        for (MappingAnalyzer.SourceCoverage c : report.coverage.values()) {
            System.out.printf("  %-8s token=%-8s classes=%d/%d methods=%d/%d fields=%d/%d ownerMissing(m/f)=%d/%d "
                            + "missing(c/m/f)=%d/%d/%d candidates=%d unsupported=%d conflicts=%d coverage=%.4f%n",
                    c.version, c.token, c.classesWithTarget, c.totalClassMappings, c.methodsVerified, c.totalMethodMappings,
                    c.fieldsVerified, c.totalFieldMappings, c.methodsOwnerClassMissing, c.fieldsOwnerClassMissing,
                    c.classesMissingTarget, c.methodsMissingTarget, c.fieldsMissingTarget, c.candidates, c.unsupported,
                    c.conflicts, c.symbolMappingCoverage());
        }
        System.out.printf("  candidates=%d unsupported=%d conflicts=%d (token-alias=%d) pluginMissingRefs=%d%n",
                ((Number) ((Map<?, ?>) json.get("summary")).get("candidates")).intValue(),
                ((Number) ((Map<?, ?>) json.get("summary")).get("unsupportedSymbols")).intValue(),
                report.totalConflicts, report.tokenAliasConflicts,
                ((Number) ((Map<?, ?>) json.get("summary")).get("pluginMissingReferences")).intValue());
        System.out.println("  note: symbolMappingCoverage is a symbol statistic, not a plugin compatibility rate; candidates are not runtime rules.");
        if (out != null) {
            Files.createDirectories(out.toAbsolutePath().getParent());
            Files.writeString(out, GSON.toJson(json), StandardCharsets.UTF_8);
            System.out.println("  wrote " + out);
        }
        return 0;
    }

    private static int verify(Args a) throws Exception {
        Path workspace = workspace(a);
        String from = a.require("from");
        String to = a.require("to");
        Path packDir = resolvePack(a, workspace);
        List<Path> fixtures = new ArrayList<>();
        for (String f : a.values("fixture")) fixtures.add(Path.of(f));
        Path integration = a.pathOpt("integration-summary");
        List<ViaMappingVerifier.Layer> layers = ViaMappingVerifier.verify(workspace, from, to, packDir, fixtures, integration);
        Map<String, Object> result = ViaMappingVerifier.toMap(from, to, packDir, layers);
        boolean anyFail = layers.stream().anyMatch(l -> l.status.equals("FAIL"));
        if (a.flag("json")) {
            System.out.println(GSON.toJson(result));
        } else {
            System.out.println("verify " + from + " -> " + to + " pack=" + packDir + " status=" + result.get("status"));
            for (ViaMappingVerifier.Layer l : layers) {
                System.out.println("  [" + l.status + "] " + l.id + ": " + l.detail);
            }
        }
        Path out = a.pathOpt("output");
        if (out != null) {
            Files.createDirectories(out.toAbsolutePath().getParent());
            Files.writeString(out, GSON.toJson(result), StandardCharsets.UTF_8);
        }
        return anyFail ? 1 : 0;
    }

    private static int diff(Args a) throws Exception {
        Path workspace = workspace(a);
        String from = a.require("from");
        String to = a.require("to");
        boolean offline = a.flag("offline");
        PaperResources.fetch(workspace, from, offline);
        PaperResources.fetch(workspace, to, offline);
        ViaDevEngine.PaperInput fromInput = ViaDevEngine.resolvePaperInput(PaperResources.bootstrapDir(workspace, from), null);
        ViaDevEngine.PaperInput toInput = ViaDevEngine.resolvePaperInput(PaperResources.bootstrapDir(workspace, to), null);
        ViaDevEngine.Report report = ViaDevEngine.analyze(fromInput, toInput, List.of(), List.of());
        Map<String, Object> json = ViaDevEngine.toJsonMap(report);
        Path out = a.pathOpt("output");
        if (out == null && !a.flag("json")) out = workspace.resolve("build/viamapping/diff-" + safe(from) + "-to-" + safe(to) + ".json");
        if (out != null) {
            Files.createDirectories(out.toAbsolutePath().getParent());
            Files.writeString(out, ViaDevEngine.toJson(report), StandardCharsets.UTF_8);
        }
        if (a.flag("json")) {
            System.out.println(GSON.toJson(json));
        } else {
            System.out.printf("diff: %s -> %s changes=%d byType=%s byCategory=%s output=%s%n",
                    from, to, report.diff.changes.size(), report.diff.countsByType, report.diff.countsByCategory, out);
        }
        return 0;
    }

    private static int diagnose(Args a) throws Exception {
        Path workspace = workspace(a);
        Path plugin = Path.of(a.require("plugin")).toAbsolutePath().normalize();
        if (!Files.isRegularFile(plugin)) throw new UsageException("plugin jar not found: " + plugin);
        Path packDir = resolvePack(a, workspace);
        String to = a.value("to");
        MappingPack pack = MappingPack.load(packDir);
        if (to != null && !to.equals(pack.targetVersion)) {
            throw new UsageException("pack target is " + pack.targetVersion + " but --to is " + to);
        }
        SourceDetection detection = detectSource(pack, plugin, a.value("source"));
        MappingAnalyzer.Report analysis = MappingAnalyzer.analyze(pack, List.of(plugin));
        List<String> versions = detection.selectedVersions;
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("tool", "ViaMapping");
        report.put("schema", "via-mapping-diagnose/v1");
        report.put("plugin", plugin.toString());
        report.put("pack", packDir.toString());
        report.put("targetServer", pack.targetVersion);
        Map<String, Object> det = new LinkedHashMap<>();
        det.put("selectedVersions", versions);
        det.put("confidence", detection.confidence);
        det.put("evidence", detection.evidence);
        det.put("ambiguous", detection.ambiguous);
        if (detection.allCandidates != null) det.put("candidateVersions", detection.allCandidates);
        report.put("sourceDetection", det);
        List<Map<String, Object>> resolvedSummary = new ArrayList<>();
        List<ReferenceScanner.Ref> refs;
        try {
            refs = ReferenceScanner.scanJar(plugin);
        } catch (IOException e) {
            refs = List.of();
        }
        List<String> verifyVersions = versions.isEmpty() ? pack.sourceVersions : versions;
        for (String version : verifyVersions) {
            RefStats stats = countReferences(pack, version, refs);
            Map<String, Object> m = new LinkedHashMap<>(stats.toMap());
            m.put("version", version);
            resolvedSummary.add(m);
        }
        report.put("referenceStats", resolvedSummary);
        List<Map<String, Object>> missing = new ArrayList<>();
        for (MappingAnalyzer.PluginUsage u : analysis.pluginUsage) {
            if (!verifyVersions.contains(u.sourceVersion())) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sourceVersion", u.sourceVersion());
            m.put("kind", u.kind());
            m.put("owner", u.owner());
            m.put("name", u.name());
            m.put("descriptor", u.descriptor());
            m.put("targetOwner", u.targetOwner());
            m.put("targetName", u.targetName());
            m.put("targetDescriptor", u.targetDescriptor());
            m.put("referenceCount", u.referenceCount());
            m.put("confidence", u.confidence().name());
            m.put("evidence", u.evidence());
            missing.add(m);
        }
        report.put("missingSymbols", missing);
        Map<String, Object> json = MappingAnalyzer.toJson(analysis, pack);
        report.put("analysisSummary", json.get("summary"));
        List<Map<String, Object>> relevantCandidates = new ArrayList<>();
        for (MappingAnalyzer.Candidate c : analysis.candidates) {
            if (!verifyVersions.contains(c.sourceVersion())) continue;
            if (refs.stream().anyMatch(r -> r.owner().replace('.', '/').equals(c.sourceOwner())
                    && (r.name().equals(c.sourceName()) || r.name().equals(c.targetName())))) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("sourceVersion", c.sourceVersion());
                m.put("kind", c.kind());
                m.put("sourceOwner", c.sourceOwner());
                m.put("sourceName", c.sourceName());
                m.put("sourceDescriptor", c.sourceDescriptor());
                m.put("mappedTargetOwner", c.targetOwner());
                m.put("mappedTargetName", c.targetName());
                m.put("mappedTargetDescriptor", c.targetDescriptor());
                m.put("confidence", c.confidence().name());
                m.put("evidence", c.evidence());
                m.put("alternatives", c.alternatives());
                m.put("runtimeRule", false);
                relevantCandidates.add(m);
            }
        }
        report.put("candidates", relevantCandidates);
        report.put("note", "Candidates are diagnostic only and are not inserted into the runtime mapping package.");
        Path out = a.pathOpt("output");
        if (out != null) {
            Files.createDirectories(out.toAbsolutePath().getParent());
            Files.writeString(out, GSON.toJson(report), StandardCharsets.UTF_8);
        }
        if (a.flag("json")) {
            System.out.println(GSON.toJson(report));
        } else {
            System.out.println("diagnose: plugin=" + plugin.getFileName() + " target=" + pack.targetVersion
                    + " source=" + versions + " confidence=" + detection.confidence + " ambiguous=" + detection.ambiguous);
            System.out.println("  evidence=" + detection.evidence);
            for (Map<String, Object> s : resolvedSummary) System.out.println("  refs " + s);
            System.out.println("  missingSymbols=" + missing.size() + " candidates=" + relevantCandidates.size());
            for (int i = 0; i < Math.min(15, missing.size()); i++) System.out.println("    missing: " + missing.get(i));
            for (int i = 0; i < Math.min(15, relevantCandidates.size()); i++) System.out.println("    candidate: " + relevantCandidates.get(i));
            if (out != null) System.out.println("  wrote " + out);
        }
        return 0;
    }

    private static int update(Args a) throws Exception {
        Path workspace = workspace(a);
        String target = a.require("target");
        boolean offline = a.flag("offline");
        PaperResources.LocalResource targetRes = PaperResources.fetch(workspace, target, offline);
        String previous = a.value("previous");
        if (previous == null) {
            List<String> cached = new ArrayList<>();
            for (PaperResources.VersionEntry e : PaperResources.catalog()) {
                if (e.version().equals(target)) continue;
                PaperResources.LocalResource r = PaperResources.inspect(workspace, e.version());
                if (r.bootstrapped() && isTargetLike(e.version()) && MappingGenerator.compareVersions(e.version(), target) < 0) {
                    cached.add(e.version());
                }
            }
            cached.sort(MappingGenerator::compareVersions);
            if (cached.isEmpty()) {
                throw new UsageException("update: no previous bootstrapped target version found; pass --previous <version>");
            }
            previous = cached.get(cached.size() - 1);
        }
        PaperResources.fetch(workspace, previous, offline);
        ViaDevEngine.PaperInput prevInput = ViaDevEngine.resolvePaperInput(PaperResources.bootstrapDir(workspace, previous), null);
        ViaDevEngine.PaperInput targetInput = ViaDevEngine.resolvePaperInput(PaperResources.bootstrapDir(workspace, target), null);
        ViaDevEngine.Report report = ViaDevEngine.analyze(prevInput, targetInput, List.of(), List.of());
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("command", "update");
        summary.put("target", target);
        summary.put("previous", previous);
        summary.put("targetResources", targetRes);
        summary.put("changes", report.diff.changes.size());
        summary.put("byType", report.diff.countsByType);
        summary.put("byCategory", report.diff.countsByCategory);
        summary.put("removedClasses", report.diff.removedClasses.size());
        summary.put("addedClasses", report.diff.addedClasses.size());
        summary.put("note", "Target analysis is complete; generating runtime source->target mappings for a new target "
                + "requires source mapping evidence and validation (not guessed from target diff alone). "
                + "Existing vpm-3 runtime packs remain pinned to their validated target.");
        Path out = a.pathOpt("output");
        if (out == null) out = workspace.resolve("build/viamapping/update-" + safe(target) + ".json");
        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.writeString(out, GSON.toJson(summary), StandardCharsets.UTF_8);
        if (a.flag("json")) {
            System.out.println(GSON.toJson(summary));
        } else {
            System.out.printf("update: %s -> %s changes=%d byType=%s byCategory=%s output=%s%n",
                    previous, target, report.diff.changes.size(), report.diff.countsByType, report.diff.countsByCategory, out);
        }
        return 0;
    }

    private static int manifest(Args a) throws Exception {
        Path workspace = workspace(a);
        Path packDir = resolvePack(a, workspace);
        MappingPack pack = MappingPack.load(packDir);
        String to = a.value("to");
        if (to != null && !to.equals(pack.targetVersion)) throw new UsageException("pack target " + pack.targetVersion + " != " + to);
        Path installed = a.pathOpt("validate");
        if (installed != null) {
            var result = InstallerManifest.validateInstalled(packDir,
                    JsonParser.parseString(Files.readString(installed)).getAsJsonObject());
            System.out.println(GSON.toJson(result));
            return Boolean.TRUE.equals(result.get("valid")) ? 0 : 1;
        }
        Path out = a.path("output", workspace.resolve("build/viamapping/installer-manifest-" + pack.targetVersion + ".json"));
        InstallerManifest.write(packDir, out);
        JsonObject manifest = JsonParser.parseString(Files.readString(out, StandardCharsets.UTF_8)).getAsJsonObject();
        if (a.flag("json")) {
            System.out.println(GSON.toJson(manifest));
        } else {
            System.out.println("manifest: schema=" + manifest.get("schema") + " target=" + manifest.get("targetServer")
                    + " dataVersion=" + manifest.get("dataVersion") + " sources=" + manifest.getAsJsonArray("supportedSourceVersions").size()
                    + " output=" + out);
        }
        return 0;
    }

    // ------------------------------------------------------------------ helpers

    private static void writeAnalysis(Path dir, String target, MappingPack pack, MappingAnalyzer.Report report, List<Path> plugins) throws IOException {
        Files.createDirectories(dir);
        Map<String, Object> json = MappingAnalyzer.toJson(report, pack);
        Files.writeString(dir.resolve("analysis.json"), GSON.toJson(json), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("analysis.md"), MappingAnalyzer.toMarkdown(report, pack), StandardCharsets.UTF_8);
        // Per-source candidate and conflict slices for AI/automation consumers.
        for (String version : pack.sourceVersions) {
            List<Map<String, Object>> cands = new ArrayList<>();
            for (MappingAnalyzer.Candidate c : report.candidates) {
                if (!c.sourceVersion().equals(version)) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("kind", c.kind());
                m.put("sourceOwner", c.sourceOwner());
                m.put("sourceName", c.sourceName());
                m.put("sourceDescriptor", c.sourceDescriptor());
                m.put("mappedTargetOwner", c.targetOwner());
                m.put("mappedTargetName", c.targetName());
                m.put("mappedTargetDescriptor", c.targetDescriptor());
                m.put("category", c.category().name());
                m.put("confidence", c.confidence().name());
                m.put("evidence", c.evidence());
                m.put("alternatives", c.alternatives());
                m.put("runtimeRule", false);
                cands.add(m);
            }
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("schema", "via-mapping-candidates/v1");
            root.put("sourceVersion", version);
            root.put("targetServer", pack.targetVersion);
            root.put("count", cands.size());
            root.put("note", "Diagnostic candidates only; never inserted into runtime mapping packages.");
            root.put("candidates", cands);
            Files.writeString(dir.resolve("candidates-" + version + ".json"), GSON.toJson(root), StandardCharsets.UTF_8);
        }
    }

    private static Path resolvePack(Args a, Path workspace) throws IOException {
        Path explicit = a.pathOpt("pack");
        if (explicit != null) {
            if (!Files.isRegularFile(explicit.resolve("metadata.json"))) {
                throw new UsageException("mapping pack not found (no metadata.json): " + explicit);
            }
            return explicit.toAbsolutePath().normalize();
        }
        Path built = workspace.resolve("build/viamapping/pack");
        if (Files.isRegularFile(built.resolve("metadata.json"))) return built.toAbsolutePath().normalize();
        Path embedded = workspace.resolve("src/main/resources/mappings");
        if (Files.isRegularFile(embedded.resolve("metadata.json"))) return embedded.toAbsolutePath().normalize();
        throw new UsageException("no mapping pack found; run `generate --from ... --to ... --output <dir>` or pass --pack");
    }

    private static Path workspace(Args a) {
        Path w = a.path("workspace", Path.of("."));
        String cacheDir = a.value("cache-dir");
        if (cacheDir != null && cacheDir.endsWith(".cache")) {
            w = Path.of(cacheDir).toAbsolutePath().normalize().getParent();
        }
        return w.toAbsolutePath().normalize();
    }

    private static List<Path> pluginJars(Path workspace, Args a) throws IOException {
        if (a.flag("no-plugins")) return List.of();
        List<Path> jars = new ArrayList<>();
        List<String> dirs = a.values("plugins");
        if (dirs.isEmpty()) {
            dirs = List.of(workspace.resolve("test-fixtures/plugins-thirdparty").toString(),
                    workspace.resolve("test-fixtures/plugins-built").toString());
        }
        for (String d : dirs) {
            Path p = Path.of(d);
            if (Files.isDirectory(p)) {
                try (Stream<Path> s = Files.list(p)) {
                    s.filter(Files::isRegularFile).filter(x -> x.getFileName().toString().endsWith(".jar"))
                            .filter(x -> !x.getFileName().toString().startsWith("legacy-") || d.contains("thirdparty"))
                            .sorted().forEach(jars::add);
                }
            } else if (Files.isRegularFile(p) && p.toString().endsWith(".jar")) {
                jars.add(p);
            }
        }
        return jars;
    }

    private static void writeOrPrint(Args a, Map<String, Object> json, String md) throws IOException {
        Path out = a.pathOpt("output");
        String text = json != null ? GSON.toJson(json) : md;
        if (out != null) {
            Files.createDirectories(out.toAbsolutePath().getParent());
            Files.writeString(out, text, StandardCharsets.UTF_8);
            System.out.println("wrote " + out);
        } else {
            System.out.println(text);
        }
    }

    private static boolean isTargetLike(String version) {
        return version.startsWith("26.");
    }

    private static String safe(String s) {
        return s.replaceAll("[^A-Za-z0-9._+-]", "_");
    }

    // ------------------------------------------------------------------ platform/source detection

    private record DetectionRaw(String apiVersion, Set<String> tokens) {
    }

    private static DetectionRaw readPluginClues(Path jar) throws IOException {
        String apiVersion = null;
        Set<String> tokens = new TreeSet<>();
        Pattern tokenPattern = Pattern.compile("org[./]bukkit[./]craftbukkit[./](v[0-9A-Za-z_]+)[./]");
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            int scanned = 0;
            for (ZipEntry entry : java.util.Collections.list(zip.entries())) {
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if (name.equals("plugin.yml") || name.equals("paper-plugin.yml")) {
                    try (InputStream in = zip.getInputStream(entry)) {
                        String yml = new String(in.readNBytes(65536), StandardCharsets.UTF_8);
                        Matcher mv = Pattern.compile("(?m)^\\s*api-version:\\s*['\"]?([0-9][0-9A-Za-z._-]*)['\"]?\\s*$").matcher(yml);
                        if (mv.find()) apiVersion = mv.group(1);
                    }
                    continue;
                }
                if (!name.endsWith(".class") || scanned >= 6000) continue;
                scanned++;
                try (InputStream in = zip.getInputStream(entry)) {
                    byte[] bytes = in.readNBytes(4 * 1024 * 1024);
                    Matcher m = tokenPattern.matcher(new String(bytes, StandardCharsets.ISO_8859_1));
                    while (m.find()) tokens.add(m.group(1));
                }
            }
        }
        return new DetectionRaw(apiVersion, tokens);
    }

    private static final class SourceDetection {
        List<String> selectedVersions = new ArrayList<>();
        List<String> allCandidates = new ArrayList<>();
        String confidence = "UNKNOWN";
        List<String> evidence = new ArrayList<>();
        boolean ambiguous;
    }

    private static SourceDetection detectSource(MappingPack pack, Path plugin, String explicit) throws IOException {
        SourceDetection d = new SourceDetection();
        if (explicit != null) {
            if (!pack.sources.containsKey(explicit)) throw new UsageException("--source " + explicit + " is not in pack");
            d.selectedVersions.add(explicit);
            d.confidence = "EXPLICIT";
            d.evidence.add("explicit --source " + explicit);
            return d;
        }
        DetectionRaw raw = readPluginClues(plugin);
        if (raw.apiVersion != null && pack.sources.containsKey(raw.apiVersion)) {
            d.selectedVersions.add(raw.apiVersion);
            d.confidence = "PLUGIN_METADATA";
            d.evidence.add("plugin.yml api-version=" + raw.apiVersion + " matches an exact source version");
            return d;
        }
        Set<String> tokenVersions = new TreeSet<>(MappingGenerator::compareVersions);
        for (String token : raw.tokens) {
            for (String version : pack.sourceVersions) {
                if (token.equals(pack.source(version).token)) tokenVersions.add(version);
            }
        }
        if (!raw.tokens.isEmpty() && !tokenVersions.isEmpty()) {
            d.evidence.add("CraftBukkit tokens in plugin classes: " + raw.tokens + " -> " + tokenVersions);
            if (tokenVersions.size() == 1) {
                d.selectedVersions.add(tokenVersions.iterator().next());
                d.confidence = "BYTECODE_TOKEN";
                return d;
            }
            // R6 aliases 1.21.9 and 1.21.10: distinguish by how many plugin references resolve in each mapping.
            List<ReferenceScanner.Ref> refs = ReferenceScanner.scanJar(plugin);
            Map<String, Integer> scores = new LinkedHashMap<>();
            for (String v : tokenVersions) scores.put(v, countReferences(pack, v, refs).mappedResolved);
            int best = scores.values().stream().mapToInt(Integer::intValue).max().orElse(0);
            List<String> winners = scores.entrySet().stream().filter(e -> e.getValue() == best).map(Map.Entry::getKey).toList();
            d.evidence.add("token-alias candidates " + tokenVersions + " reference-resolution scores=" + scores);
            d.allCandidates = new ArrayList<>(tokenVersions);
            if (winners.size() == 1 && best > 0) {
                d.selectedVersions.add(winners.get(0));
                d.confidence = "BYTECODE_TOKEN_PLUS_SYMBOL_EVIDENCE";
            } else {
                d.selectedVersions.addAll(tokenVersions);
                d.confidence = "AMBIGUOUS";
                d.ambiguous = true;
                d.evidence.add("token alias cannot be resolved from symbols alone; pass --source explicitly or set an exact api-version");
            }
            return d;
        }
        d.selectedVersions.addAll(pack.sourceVersions);
        d.allCandidates = new ArrayList<>(pack.sourceVersions);
        d.confidence = "UNKNOWN";
        d.ambiguous = true;
        d.evidence.add("no exact plugin metadata or CraftBukkit token reference found; all source versions are candidates");
        return d;
    }

    private static final class RefStats {
        int total;
        int otherReferences;
        int mappedResolved;
        int mappedMissingTarget;
        int mappedOwnerMissing;
        int exactTargetIdentity;
        int unmapped;
        int ambiguous;

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("legacyNamespaceReferences", total);
            m.put("otherNamespaceReferences", otherReferences);
            m.put("mappedResolved", mappedResolved);
            m.put("mappedMissingTarget", mappedMissingTarget);
            m.put("mappedOwnerMissing", mappedOwnerMissing);
            m.put("exactTargetIdentity", exactTargetIdentity);
            m.put("legacyUnmapped", unmapped);
            m.put("ambiguous", ambiguous);
            m.put("note", "Counts are for legacy namespace references (net/minecraft/*, org/bukkit/craftbukkit/*) only; "
                    + "Bukkit API/JDK/plugin references are in otherNamespaceReferences. Static reference counts are not a "
                    + "runtime functional pass.");
            return m;
        }
    }

    private static RefStats countReferences(MappingPack pack, String version, List<ReferenceScanner.Ref> refs) {
        RefStats st = new RefStats();
        MappingPack.SourceData sd = pack.source(version);
        if (sd == null) return st;
        for (ReferenceScanner.Ref ref : refs) {
            if (!ref.refType().equals("CLASS") && !ref.refType().equals("METHOD") && !ref.refType().equals("FIELD")) continue;
            String owner = ref.owner().replace('.', '/');
            if (!owner.startsWith("net/minecraft/") && !owner.startsWith("org/bukkit/craftbukkit/")) {
                // 26.1.2 unversioned Mojang names are also valid target namespace; count separately as other.
                if (pack.hasTargetClass(owner) && owner.startsWith("net/minecraft/")) {
                    // unreachable due to prefix test above, kept for clarity
                }
                st.otherReferences++;
                continue;
            }
            st.total++;
            MappingPack.SourceClass sc = sd.classes.get(owner);
            if (ref.refType().equals("CLASS")) {
                if (sc != null) {
                    if (pack.hasTargetClass(sc.mojang)) st.mappedResolved++;
                    else st.mappedMissingTarget++;
                } else if (pack.hasTargetClass(owner)) st.exactTargetIdentity++;
                else st.unmapped++;
                continue;
            }
            boolean method = ref.refType().equals("METHOD");
            MappingPack.SourceClass direct = sc;
            // Walk source hierarchy for inherited members.
            ArrayDeque<String> work = new ArrayDeque<>();
            Set<String> seen = new HashSet<>();
            work.push(owner);
            MappingPack.SourceMember found = null;
            String mappedOwner = null;
            while (!work.isEmpty() && found == null) {
                String cur = work.pop();
                if (!seen.add(cur)) continue;
                MappingPack.SourceClass curClass = sd.classes.get(cur);
                if (curClass != null) {
                    for (MappingPack.SourceMember m : method ? curClass.methods : curClass.fields) {
                        if (m.spigotName().equals(ref.name()) && m.spigotDescriptor().equals(ref.descriptor())) {
                            found = m;
                            mappedOwner = curClass.mojang;
                            break;
                        }
                    }
                    if (found != null) break;
                }
                String[] h = sd.hierarchy.get(cur);
                if (h != null) {
                    if (h[0] != null && !h[0].isEmpty()) work.push(h[0]);
                    for (int i = 1; i < h.length; i++) if (h[i] != null && !h[i].isEmpty()) work.push(h[i]);
                }
            }
            if (found != null) {
                if (!pack.hasTargetClass(mappedOwner)) {
                    st.mappedOwnerMissing++;
                } else if (pack.hasTargetMember(mappedOwner, found.targetName(), found.targetDescriptor(), method)) {
                    st.mappedResolved++;
                } else {
                    st.mappedMissingTarget++;
                }
            } else if (sc != null) {
                st.unmapped++;
            } else if (pack.hasTargetClass(owner)) {
                st.exactTargetIdentity++;
            } else {
                st.unmapped++;
            }
        }
        return st;
    }

    // ------------------------------------------------------------------ args

    private static final class UsageException extends RuntimeException {
        UsageException(String message) {
            super(message);
        }
    }

    private static final class Args {
        String command;
        final Map<String, String> single = new LinkedHashMap<>();
        final Map<String, List<String>> multi = new LinkedHashMap<>();
        final Set<String> flags = new LinkedHashSet<>();

        static Args parse(String[] argv) {
            Args a = new Args();
            if (argv.length == 0) return a;
            int i = 0;
            if (!argv[0].startsWith("-")) {
                a.command = argv[0];
                i = 1;
            }
            while (i < argv.length) {
                String raw = argv[i];
                String key;
                String val = null;
                if (raw.startsWith("--") && raw.contains("=")) {
                    int eq = raw.indexOf('=');
                    key = raw.substring(2, eq);
                    val = raw.substring(eq + 1);
                } else if (raw.startsWith("--")) {
                    key = raw.substring(2);
                } else {
                    throw new UsageException("unexpected argument: " + raw);
                }
                if (val == null && (key.equals("json") || key.equals("md") || key.equals("offline") || key.equals("verbose")
                        || key.equals("no-plugins") || key.equals("help"))) {
                    a.flags.add(key);
                    i++;
                    continue;
                }
                if (val == null) {
                    if (i + 1 >= argv.length) throw new UsageException("missing value for --" + key);
                    val = argv[++i];
                }
                i++;
                if (key.equals("from") || key.equals("plugins") || key.equals("fixture") || key.equals("jar")
                        || key.equals("source-dir")) {
                    for (String v : val.split(",")) {
                        if (!v.isBlank()) a.multi.computeIfAbsent(key, k -> new ArrayList<>()).add(v.trim());
                    }
                } else {
                    a.single.put(key, val);
                }
            }
            return a;
        }

        boolean flag(String name) {
            return flags.contains(name);
        }

        String value(String name) {
            String v = single.get(name);
            if (v == null && multi.containsKey(name) && !multi.get(name).isEmpty()) {
                return multi.get(name).get(0);
            }
            return v;
        }

        String require(String name) throws UsageException {
            String v = value(name);
            if (v == null || v.isBlank()) throw new UsageException("missing required --" + name);
            return v;
        }

        List<String> values(String name) {
            return multi.getOrDefault(name, List.of());
        }

        Path path(String name, Path def) {
            String v = single.get(name);
            return v == null || v.isBlank() ? def : Path.of(v);
        }

        Path pathOpt(String name) {
            String v = single.get(name);
            return v == null || v.isBlank() ? null : Path.of(v);
        }
    }

    private static void printHelp() {
        System.out.println("ViaMapping " + viaplugin.core.ViaConstants.VERSION + " - automated cross-version mapping infrastructure");
        System.out.println();
        System.out.println("Usage: java -jar ViaMapping.jar <command> [options]");
        System.out.println("  versions   [--json] [--workspace DIR]");
        System.out.println("  fetch      --version <v> [--offline] [--json] [--workspace DIR]");
        System.out.println("  generate   --from <v1,v2,...> --to <v> [--offline] [--output DIR] [--report-dir DIR] [--plugins DIR] [--json]");
        System.out.println("  diff       --from <v> --to <v> [--offline] [--json] [--output FILE]");
        System.out.println("  verify     --from <v> --to <v> [--pack DIR] [--fixture JAR] [--integration-summary FILE] [--json] [--output FILE]");
        System.out.println("  coverage   [--from <v>] [--to <v>] [--pack DIR] [--plugins DIR] [--json] [--md] [--output FILE]");
        System.out.println("  diagnose   --plugin <jar> [--from <v>] [--to <v>] [--source <v>] [--pack DIR] [--json] [--output FILE]");
        System.out.println("  update     --target <v> [--previous <v>] [--offline] [--json] [--output FILE]");
        System.out.println("  manifest   [--pack DIR] [--validate MANIFEST] [--to <v>] [--output FILE] [--json]");
        System.out.println();
        System.out.println("Global options: --workspace DIR (default .), --cache-dir <...>/.cache, --offline, --verbose");
        System.out.println("Exit codes: 0 success, 1 error/verification failure, 2 usage.");
        System.out.println("Mapping packages are deterministic; no timestamp is embedded. Candidates are diagnostics and never runtime rules.");
        System.out.println("Version resources are read from <workspace>/.cache/paper-bootstrap-<version>; only missing resources are fetched.");
    }
}
