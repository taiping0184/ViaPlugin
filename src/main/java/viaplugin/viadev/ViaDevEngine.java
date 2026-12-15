package viaplugin.viadev;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import viaplugin.core.ViaConstants;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * ViaDev developer migration assistant: diffs two real Paper versions, locates affected plugin
 * symbols in JARs and source trees, proposes evidence-based replacements and renders JSON,
 * Markdown, SARIF and a migration patch preview. Everything is offline and version labels come
 * from the supplied inputs, not from hardcoded Minecraft/Paper versions.
 */
public final class ViaDevEngine {
    public static final String TOOL_NAME = "ViaDev";
    private static final int MAX_AFFECTED_PER_INPUT = 5000;
    private static final int MAX_SOURCE_FINDINGS = 5000;
    private static final Gson PRETTY_GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private ViaDevEngine() {
    }

    public record PaperInput(String label, List<Path> jars) {
    }

    public record AffectedReference(String pluginClass, int line, String refType, String owner, String name,
                                    String descriptor, VersionDiff.SymbolChange change, VersionDiff.Suggestion suggestion) {
        public String confidence() {
            return suggestion == null ? "NONE" : suggestion.confidence();
        }

        public String evidence() {
            return suggestion == null ? "no evidence-based replacement candidate; manual migration required" : suggestion.evidence();
        }
    }

    public record SourceFinding(String file, int line, String text, VersionDiff.SymbolChange change,
                                VersionDiff.Suggestion suggestion, String note) {
    }

    public record InputAnalysis(String kind, String path, String error, boolean truncated, List<AffectedReference> affected,
                                List<ReferenceScanner.Ref> lookupRisks) {
    }

    public record PatchPreview(String diff, int changedFiles, int replacements, boolean applied) {
    }

    public static final class Report {
        public final String generatedAt = Instant.now().toString();
        public final PaperInput from;
        public final PaperInput to;
        public final VersionDiff.Result diff;
        public final List<InputAnalysis> inputs;
        public final List<SourceFinding> sourceFindings;
        public final boolean sourceFindingsTruncated;
        public final PatchPreview patchPreview;
        public final List<String> limitations;

        Report(PaperInput from, PaperInput to, VersionDiff.Result diff, List<InputAnalysis> inputs,
               List<SourceFinding> sourceFindings, boolean sourceFindingsTruncated, PatchPreview patchPreview,
               List<String> limitations) {
            this.from = from;
            this.to = to;
            this.diff = diff;
            this.inputs = inputs;
            this.sourceFindings = sourceFindings;
            this.sourceFindingsTruncated = sourceFindingsTruncated;
            this.patchPreview = patchPreview;
            this.limitations = limitations;
        }

        public int affectedCount() {
            int n = 0;
            for (InputAnalysis in : inputs) {
                n += in.affected().size();
            }
            return n;
        }
    }

    /** Resolves a bootstrap directory, patched server jar, or direct Paper jar to a label and jar list. */
    public static PaperInput resolvePaperInput(Path input, Path extraApi) throws IOException {
        Path abs = input.toAbsolutePath().normalize();
        // Shared resource cache resolution: accept a version label such as "26.1.2" or "26.3" when
        // ViaMapping's bootstrap cache (or the legacy bootstrap cache) has the version.
        if (!Files.exists(abs) && input.getNameCount() == 1 && input.toString().matches("[0-9][0-9A-Za-z._-]*")) {
            Path cached = Path.of(".cache", "viamapping-resources", input.toString());
            Path legacy = Path.of(".cache", "paper-bootstrap-" + input);
            if (Files.isDirectory(legacy)) {
                abs = legacy.toAbsolutePath().normalize();
            } else if (Files.isDirectory(cached)) {
                abs = cached.toAbsolutePath().normalize();
            }
        }
        List<Path> jars = new ArrayList<>();
        Path server = null;
        String label;
        if (Files.isDirectory(abs)) {
            Path versionsDir = abs.resolve("versions");
            if (Files.isDirectory(versionsDir)) {
                try (Stream<Path> stream = Files.walk(versionsDir, 3)) {
                    server = stream.filter(Files::isRegularFile)
                            .filter(p -> p.getFileName().toString().matches("paper-.+\\.jar"))
                            .max(Comparator.comparing(p -> p.getFileName().toString()))
                            .orElse(null);
                }
            }
            if (server == null && Files.isRegularFile(abs.resolve("paper.jar"))) {
                server = abs.resolve("paper.jar");
            }
            if (server == null) {
                throw new IOException("No Paper server jar found under " + abs + " (expected versions/<version>/paper-<version>.jar)");
            }
            jars.add(server);
            Path api = extraApi;
            if (api == null) {
                Path libs = abs.resolve("libraries");
                if (Files.isDirectory(libs)) {
                    try (Stream<Path> stream = Files.walk(libs, 8)) {
                        api = stream.filter(Files::isRegularFile)
                                .filter(p -> p.getFileName().toString().matches("paper-api-.+\\.jar"))
                                .max(Comparator.comparing(p -> p.getFileName().toString()))
                                .orElse(null);
                    }
                }
            }
            if (api != null && Files.isRegularFile(api)) {
                jars.add(api.toAbsolutePath().normalize());
            }
            String fileName = server.getFileName().toString();
            label = fileName.matches("paper-.+\\.jar") ? fileName.substring(6, fileName.length() - 4) : abs.getFileName().toString();
        } else if (Files.isRegularFile(abs)) {
            server = abs;
            jars.add(server);
            if (extraApi != null && Files.isRegularFile(extraApi)) {
                jars.add(extraApi.toAbsolutePath().normalize());
            }
            String fileName = abs.getFileName().toString();
            label = fileName.endsWith(".jar") ? fileName.substring(0, fileName.length() - 4) : fileName;
        } else {
            throw new IOException("Input path does not exist: " + abs);
        }
        return new PaperInput(label, List.copyOf(jars));
    }

    public static Report analyze(PaperInput from, PaperInput to, List<Path> pluginJars, List<Path> sourceRoots) throws IOException {
        SignatureIndex source = SignatureIndex.load(from.jars());
        SignatureIndex target = SignatureIndex.load(to.jars());
        VersionDiff.Result diff = VersionDiff.compute(source, target);

        List<InputAnalysis> inputAnalyses = new ArrayList<>();
        for (Path jar : pluginJars) {
            inputAnalyses.add(analyzeJar(jar, diff));
        }

        List<SourceFinding> sourceFindings = new ArrayList<>();
        boolean sourceTruncated = false;
        if (!sourceRoots.isEmpty()) {
            List<Path> files = collectJavaFiles(sourceRoots);
            Map<String, List<VersionDiff.SymbolChange>> bySimpleOwner = groupBySimpleOwner(diff.changes);
            outer:
            for (Path file : files) {
                List<String> lines;
                try {
                    if (Files.size(file) > 1_500_000) {
                        continue;
                    }
                    lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                } catch (IOException | RuntimeException e) {
                    continue;
                }
                String text = String.join("\n", lines);
                for (Map.Entry<String, List<VersionDiff.SymbolChange>> group : bySimpleOwner.entrySet()) {
                    String simpleOwner = group.getKey();
                    if (!text.contains(simpleOwner)) {
                        continue;
                    }
                    for (int i = 0; i < lines.size(); i++) {
                        String line = lines.get(i);
                        for (VersionDiff.SymbolChange change : group.getValue()) {
                            boolean matched = sourceLineMatches(line, text, change);
                            if (!matched) {
                                continue;
                            }
                            VersionDiff.Suggestion suggestion = VersionDiff.suggest(diff, change);
                            sourceFindings.add(new SourceFinding(file.toString(), i + 1, line.trim(),
                                    change, suggestion, "heuristic textual match"));
                            if (sourceFindings.size() >= MAX_SOURCE_FINDINGS) {
                                sourceTruncated = true;
                                break outer;
                            }
                        }
                    }
                }
            }
        }
        sourceFindings.sort(Comparator.comparing(SourceFinding::file).thenComparingInt(SourceFinding::line)
                .thenComparing(f -> f.change().key()));
        PatchPreview preview = buildPatchPreview(sourceFindings, sourceRoots);
        List<String> limitations = List.of(
                "The version diff covers classes, methods, fields and class hierarchy in the supplied server/API jars; classes from unlisted transitive libraries are not indexed.",
                "Member diagnostics follow a unique indexed source declaration. Lookup sites require runtime review and are excluded from affected counts. Generated code and unindexed ancestors remain unverified.",
                "Replacement suggestions are evidence-based heuristics (unique same simple name, or same member name in the target class), not semantic equivalence guarantees; review every suggestion.",
                "Source findings are textual heuristics with file/line locations; the patch preview only covers fully-qualified class package moves where the simple name is unchanged and is never applied automatically.",
                "Version labels are derived from the supplied inputs; no Minecraft or Paper version is hardcoded by ViaDev."
        );
        return new Report(from, to, diff, inputAnalyses, sourceFindings, sourceTruncated, preview, limitations);
    }

    private static InputAnalysis analyzeJar(Path jar, VersionDiff.Result diff) {
        Path abs = jar.toAbsolutePath().normalize();
        try {
            List<ReferenceScanner.Ref> refs = ReferenceScanner.scanJar(abs);
            var lookups = refs.stream().filter(ViaDevEngine::lookupRisk).distinct().limit(MAX_AFFECTED_PER_INPUT + 1L).toList();
            boolean truncated = lookups.size() > MAX_AFFECTED_PER_INPUT;
            if (truncated) lookups = lookups.subList(0, MAX_AFFECTED_PER_INPUT);
            Map<String, AffectedReference> unique = new LinkedHashMap<>();
            for (ReferenceScanner.Ref ref : refs) {
                VersionDiff.SymbolChange change = match(ref, diff);
                if (change == null) {
                    continue;
                }
                String key = ref.pluginClass() + "|" + ref.line() + "|" + ref.refType() + "|" + ref.owner() + "|"
                        + ref.name() + "|" + ref.descriptor() + "|" + change.key();
                if (unique.containsKey(key)) {
                    continue;
                }
                if (unique.size() >= MAX_AFFECTED_PER_INPUT) {
                    List<AffectedReference> list = new ArrayList<>(unique.values());
                    list.sort(Comparator.comparing(AffectedReference::pluginClass).thenComparingInt(AffectedReference::line)
                            .thenComparing(AffectedReference::owner).thenComparing(AffectedReference::name));
                    return new InputAnalysis("jar", abs.toString(), null, true, list, lookups);
                }
                VersionDiff.Suggestion suggestion = VersionDiff.suggest(diff, change);
                unique.put(key, new AffectedReference(ref.pluginClass(), ref.line(), ref.refType(), ref.owner(),
                        ref.name(), ref.descriptor(), change, suggestion));
            }
            List<AffectedReference> list = new ArrayList<>(unique.values());
            list.sort(Comparator.comparing(AffectedReference::pluginClass).thenComparingInt(AffectedReference::line)
                    .thenComparing(AffectedReference::owner).thenComparing(AffectedReference::name));
            return new InputAnalysis("jar", abs.toString(), null, truncated, list, lookups);
        } catch (IOException | RuntimeException e) {
            return new InputAnalysis("jar", abs.toString(), e.getClass().getSimpleName() + ": " + e.getMessage(), false, List.of(), List.of());
        }
    }

    private static boolean lookupRisk(ReferenceScanner.Ref ref) {
        if (!"METHOD".equals(ref.refType())) return false;
        return switch (ref.owner()) {
            case "java.lang.Class" -> switch (ref.name()) {
                case "forName", "getMethod", "getDeclaredMethod", "getField", "getDeclaredField",
                        "getMethods", "getDeclaredMethods", "getFields", "getDeclaredFields" -> true;
                default -> false;
            };
            case "java.lang.ClassLoader" -> ref.name().equals("loadClass");
            case "java.lang.invoke.MethodHandles$Lookup" -> ref.name().startsWith("find");
            default -> false;
        };
    }

    // Follow only exact JVM signatures. A declaration shadows its ancestors on each path.
    private static String declaringOwner(SignatureIndex index, ReferenceScanner.Ref ref) {
        if (ref.name().startsWith("<") || !index.classes().containsKey(ref.owner())) return ref.owner();
        var work = new java.util.ArrayDeque<String>();
        var seen = new java.util.HashSet<String>();
        work.add(ref.owner());
        String match = null;
        while (!work.isEmpty()) {
            String name = work.remove();
            if (!seen.add(name)) continue;
            var info = index.classes().get(name);
            if (info == null) continue;
            boolean declares = "METHOD".equals(ref.refType())
                    ? info.methods.containsKey(ref.name() + ref.descriptor())
                    : info.fields.containsKey(ref.name() + ":" + ref.descriptor());
            if (declares) {
                if (match != null) return ref.owner();
                match = name;
            } else {
                if (info.superName != null) work.add(info.superName);
                work.addAll(info.interfaces);
            }
        }
        return match == null ? ref.owner() : match;
    }

    private static VersionDiff.SymbolChange match(ReferenceScanner.Ref ref, VersionDiff.Result diff) {
        if ("CLASS".equals(ref.refType())) {
            return diff.removedClassByClass.get(ref.owner());
        }
        VersionDiff.SymbolChange removedClass = diff.removedClassByClass.get(ref.owner());
        if (removedClass != null) {
            return removedClass;
        }
        String owner = declaringOwner(diff.source, ref);
        if (!owner.equals(ref.owner()) && diff.removedClassByClass.containsKey(owner))
            return diff.removedClassByClass.get(owner);
        if ("METHOD".equals(ref.refType())) {
            List<VersionDiff.SymbolChange> list = diff.methodChangesByKey.get(owner + "#" + ref.name() + ref.descriptor());
            return list == null || list.isEmpty() ? null : list.get(0);
        }
        if ("FIELD".equals(ref.refType())) {
            List<VersionDiff.SymbolChange> list = diff.fieldChangesByKey.get(owner + "#" + ref.name() + ":" + ref.descriptor());
            return list == null || list.isEmpty() ? null : list.get(0);
        }
        return null;
    }

    private static Map<String, List<VersionDiff.SymbolChange>> groupBySimpleOwner(List<VersionDiff.SymbolChange> changes) {
        Map<String, List<VersionDiff.SymbolChange>> map = new LinkedHashMap<>();
        for (VersionDiff.SymbolChange c : changes) {
            if (c.changeType().equals("CLASS_HIERARCHY_CHANGED")) {
                continue;
            }
            String simple = VersionDiff.simpleName(c.className());
            map.computeIfAbsent(simple, k -> new ArrayList<>()).add(c);
        }
        return map;
    }

    private static boolean sourceLineMatches(String line, String fileText, VersionDiff.SymbolChange change) {
        String simpleClass = VersionDiff.simpleName(change.className());
        boolean qualified = line.contains(change.className());
        boolean imported = fileText.contains("import " + change.className() + ";");
        String pkg = change.className().contains(".") ? change.className().substring(0, change.className().lastIndexOf('.')) : "";
        boolean samePackage = !pkg.isEmpty() && fileText.contains("package " + pkg + ";");
        boolean simpleWord = Pattern.compile("\\b" + Pattern.quote(simpleClass) + "\\b").matcher(line).find();
        if (change.changeType().equals("REMOVED_CLASS")) {
            return qualified || (simpleWord && (imported || samePackage || fileText.contains("import " + pkg + ".*;")));
        }
        String member = change.memberName();
        boolean memberWord = Pattern.compile("\\b" + Pattern.quote(member) + "\\b").matcher(line).find();
        if (!memberWord) {
            return false;
        }
        if (line.contains(change.className() + "." + member)) {
            return true;
        }
        if ((imported || samePackage) && !simpleWord) {
            // The receiver variable's static type is usually not on the line; the file importing the owner is the best textual signal.
            return true;
        }
        return simpleWord;
    }

    private static List<Path> collectJavaFiles(List<Path> roots) {
        List<Path> files = new ArrayList<>();
        for (Path root : roots) {
            Path abs = root.toAbsolutePath().normalize();
            if (Files.isRegularFile(abs) && abs.toString().endsWith(".java")) {
                files.add(abs);
                continue;
            }
            if (!Files.isDirectory(abs)) {
                continue;
            }
            try (Stream<Path> stream = Files.walk(abs)) {
                stream.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".java"))
                        .filter(p -> {
                            String s = p.toString().replace('\\', '/');
                            return !s.contains("/target/") && !s.contains("/build/") && !s.contains("/.git/");
                        })
                        .forEach(files::add);
            } catch (IOException ignored) {
                // Skip unreadable roots; CLI reports the input path separately.
            }
        }
        files.sort(Comparator.comparing(Path::toString));
        return files;
    }

    private static PatchPreview buildPatchPreview(List<SourceFinding> findings, List<Path> sourceRoots) {
        Map<Path, Map<Integer, String>> edits = new TreeMap<>();
        for (SourceFinding f : findings) {
            VersionDiff.SymbolChange change = f.change();
            VersionDiff.Suggestion suggestion = f.suggestion();
            if (!change.changeType().equals("REMOVED_CLASS") || suggestion == null || suggestion.owner() == null) {
                continue;
            }
            if (!VersionDiff.simpleName(change.className()).equals(VersionDiff.simpleName(suggestion.owner()))) {
                continue; // renaming simple names is not safe to auto-generate
            }
            Path file = Path.of(f.file());
            try {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                int idx = f.line() - 1;
                if (idx < 0 || idx >= lines.size()) {
                    continue;
                }
                String line = lines.get(idx);
                String trimmed = line.trim();
                if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) {
                    continue; // never rewrite comments in the patch preview
                }
                if (!line.contains(change.className())) {
                    continue;
                }
                String replaced = line.replace(change.className(), suggestion.owner());
                if (!replaced.equals(line)) {
                    edits.computeIfAbsent(file, k -> new TreeMap<>()).put(idx, replaced);
                }
            } catch (IOException | RuntimeException ignored) {
                // Skip unreadable source files; the report still contains the finding.
            }
        }
        StringBuilder diff = new StringBuilder();
        diff.append("# ViaDev migration patch preview (NOT APPLIED)\n");
        diff.append("# Only fully-qualified class references for unique same-simple-name package moves are shown.\n");
        diff.append("# Method/field signature changes require manual argument/type migration.\n");
        int files = 0;
        int replacements = 0;
        for (Map.Entry<Path, Map<Integer, String>> entry : edits.entrySet()) {
            Path file = entry.getKey();
            try {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                String rel = relativeLabel(file, sourceRoots);
                String fileDiff = unifiedDiff(rel, lines, entry.getValue());
                if (!fileDiff.isEmpty()) {
                    diff.append(fileDiff);
                    files++;
                    replacements += entry.getValue().size();
                }
            } catch (IOException ignored) {
                // Skip files that became unreadable.
            }
        }
        return new PatchPreview(diff.toString(), files, replacements, false);
    }

    private static String relativeLabel(Path file, List<Path> roots) {
        for (Path root : roots) {
            Path absRoot = root.toAbsolutePath().normalize();
            if (Files.isDirectory(absRoot)) {
                try {
                    Path rel = absRoot.relativize(file.toAbsolutePath().normalize());
                    if (!rel.startsWith("..")) {
                        return rel.toString().replace('\\', '/');
                    }
                } catch (RuntimeException ignored) {
                    // different roots
                }
            }
        }
        return file.getFileName().toString();
    }

    private static String unifiedDiff(String relativePath, List<String> lines, Map<Integer, String> replacements) {
        StringBuilder out = new StringBuilder();
        List<Integer> changed = new ArrayList<>(replacements.keySet());
        changed.sort(Comparator.naturalOrder());
        int i = 0;
        while (i < changed.size()) {
            int start = changed.get(i);
            int end = start;
            // Merge changed lines whose 2-line context windows overlap or touch (standard unified-diff behavior).
            while (i + 1 < changed.size() && changed.get(i + 1) <= end + 5) {
                i++;
                end = changed.get(i);
            }
            i++;
            int ctxStart = Math.max(0, start - 2);
            int ctxEnd = Math.min(lines.size() - 1, end + 2);
            int oldCount = ctxEnd - ctxStart + 1;
            int newCount = oldCount;
            out.append("--- a/").append(relativePath).append('\n');
            out.append("+++ b/").append(relativePath).append('\n');
            out.append("@@ -").append(ctxStart + 1).append(',').append(oldCount)
                    .append(" +").append(ctxStart + 1).append(',').append(newCount).append(" @@\n");
            for (int ln = ctxStart; ln <= ctxEnd; ln++) {
                String replacement = replacements.get(ln);
                if (replacement != null) {
                    out.append('-').append(lines.get(ln)).append('\n');
                    out.append('+').append(replacement).append('\n');
                } else {
                    out.append(' ').append(lines.get(ln)).append('\n');
                }
            }
        }
        return out.toString();
    }

    // ---------------------------------------------------------------- JSON / Markdown / SARIF

    public static Map<String, Object> toJsonMap(Report r) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("tool", TOOL_NAME);
        root.put("version", ViaConstants.VERSION);
        root.put("generatedAt", r.generatedAt);
        root.put("from", Map.of("label", r.from.label(), "files", r.from.jars().stream().map(Path::toString).toList()));
        root.put("to", Map.of("label", r.to.label(), "files", r.to.jars().stream().map(Path::toString).toList()));
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("sourceClasses", r.diff.source.size());
        summary.put("targetClasses", r.diff.target.size());
        summary.put("removedClasses", r.diff.removedClasses.size());
        summary.put("addedClasses", r.diff.addedClasses.size());
        summary.put("removedMethods", r.diff.countsByType.getOrDefault("METHOD_REMOVED", 0));
        summary.put("addedMethods", r.diff.addedMethods);
        summary.put("removedFields", r.diff.countsByType.getOrDefault("FIELD_REMOVED", 0));
        summary.put("addedFields", r.diff.addedFields);
        summary.put("methodSignatureChanges", r.diff.countsByType.getOrDefault("METHOD_SIGNATURE_CHANGED", 0));
        summary.put("fieldTypeChanges", r.diff.countsByType.getOrDefault("FIELD_TYPE_CHANGED", 0));
        summary.put("classHierarchyChanges", r.diff.countsByType.getOrDefault("CLASS_HIERARCHY_CHANGED", 0));
        summary.put("totalChanges", r.diff.changes.size());
        summary.put("changesByType", r.diff.countsByType);
        summary.put("changesByCategory", r.diff.countsByCategory);
        summary.put("inputs", r.inputs.size());
        summary.put("affectedReferences", r.affectedCount());
        summary.put("sourceFindings", r.sourceFindings.size());
        summary.put("sourceFindingsTruncated", r.sourceFindingsTruncated);
        summary.put("patchFiles", r.patchPreview.changedFiles());
        summary.put("patchReplacements", r.patchPreview.replacements());
        root.put("summary", summary);

        List<Map<String, Object>> changes = new ArrayList<>();
        for (VersionDiff.SymbolChange c : r.diff.changes) {
            changes.add(changeMap(c));
        }
        root.put("changes", changes);
        root.put("removedClassNames", r.diff.removedClasses);
        root.put("addedClassNames", r.diff.addedClasses);

        List<Map<String, Object>> inputs = new ArrayList<>();
        for (InputAnalysis in : r.inputs) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", in.kind());
            m.put("path", in.path());
            m.put("error", in.error());
            m.put("truncated", in.truncated());
            m.put("lookupRisks", in.lookupRisks());
            List<Map<String, Object>> affected = new ArrayList<>();
            for (AffectedReference a : in.affected()) {
                Map<String, Object> am = new LinkedHashMap<>();
                am.put("pluginClass", a.pluginClass());
                am.put("line", a.line());
                am.put("refType", a.refType());
                am.put("owner", a.owner());
                am.put("name", a.name());
                am.put("descriptor", a.descriptor());
                am.put("change", changeMap(a.change()));
                am.put("suggestion", suggestionMap(a.suggestion()));
                am.put("confidence", a.confidence());
                am.put("evidence", a.evidence());
                affected.add(am);
            }
            m.put("affected", affected);
            inputs.add(m);
        }
        root.put("inputs", inputs);

        List<Map<String, Object>> findings = new ArrayList<>();
        for (SourceFinding f : r.sourceFindings) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("file", f.file());
            m.put("line", f.line());
            m.put("text", f.text());
            m.put("change", changeMap(f.change()));
            m.put("suggestion", suggestionMap(f.suggestion()));
            m.put("note", f.note());
            findings.add(m);
        }
        root.put("sourceFindings", findings);
        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("applied", false);
        preview.put("changedFiles", r.patchPreview.changedFiles());
        preview.put("replacements", r.patchPreview.replacements());
        preview.put("diff", r.patchPreview.diff());
        root.put("patchPreview", preview);

        List<Map<String, Object>> matrix = new ArrayList<>();
        for (InputAnalysis in : r.inputs) {
            Map<String, Integer> byCategory = new TreeMap<>();
            for (AffectedReference a : in.affected()) {
                byCategory.merge(a.change().category(), 1, Integer::sum);
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("input", in.path());
            row.put("kind", in.kind());
            row.put("affected", in.affected().size());
            row.put("byCategory", byCategory);
            matrix.add(row);
        }
        root.put("versionMatrix", Map.of("from", r.from.label(), "to", r.to.label(), "rows", matrix));
        root.put("limitations", r.limitations);
        return root;
    }

    private static Map<String, Object> changeMap(VersionDiff.SymbolChange c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("changeType", c.changeType());
        m.put("category", c.category());
        m.put("className", c.className());
        m.put("memberName", c.memberName());
        m.put("oldDescriptor", c.oldDescriptor());
        m.put("newDescriptor", c.newDescriptor());
        return m;
    }

    private static Map<String, Object> suggestionMap(VersionDiff.Suggestion s) {
        if (s == null) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("owner", s.owner());
        m.put("name", s.name());
        m.put("descriptor", s.descriptor());
        m.put("confidence", s.confidence());
        m.put("evidence", s.evidence());
        return m;
    }

    public static String toJson(Report report) {
        return PRETTY_GSON.toJson(toJsonMap(report));
    }

    public static String renderMarkdown(Report r) {
        StringBuilder md = new StringBuilder();
        md.append("# ViaDev migration report: ").append(r.from.label()).append(" -> ").append(r.to.label()).append("\n\n");
        md.append("- Generated: ").append(r.generatedAt).append("\n");
        md.append("- From: `").append(r.from.label()).append("` (").append(r.from.jars().stream().map(Path::toString).toList()).append(")\n");
        md.append("- To: `").append(r.to.label()).append("` (").append(r.to.jars().stream().map(Path::toString).toList()).append(")\n");
        md.append("- Tool: ViaDev ").append(ViaConstants.VERSION).append(" (offline; no version hardcoded)\n\n");
        md.append("## Version diff summary\n\n");
        md.append("| Metric | Count |\n|---|---|\n");
        md.append("| Classes (").append(r.from.label()).append(" -> ").append(r.to.label()).append(") | ")
                .append(r.diff.source.size()).append(" -> ").append(r.diff.target.size()).append(" |\n");
        md.append("| Removed classes | ").append(r.diff.removedClasses.size()).append(" |\n");
        md.append("| Added classes | ").append(r.diff.addedClasses.size()).append(" |\n");
        md.append("| Removed methods (common classes) | ").append(r.diff.countsByType.getOrDefault("METHOD_REMOVED", 0)).append(" |\n");
        md.append("| Added methods (common classes) | ").append(r.diff.addedMethods).append(" |\n");
        md.append("| Removed fields (common classes) | ").append(r.diff.countsByType.getOrDefault("FIELD_REMOVED", 0)).append(" |\n");
        md.append("| Added fields (common classes) | ").append(r.diff.addedFields).append(" |\n");
        md.append("| Method signature changes | ").append(r.diff.countsByType.getOrDefault("METHOD_SIGNATURE_CHANGED", 0)).append(" |\n");
        md.append("| Field type changes | ").append(r.diff.countsByType.getOrDefault("FIELD_TYPE_CHANGED", 0)).append(" |\n");
        md.append("| Class hierarchy changes | ").append(r.diff.countsByType.getOrDefault("CLASS_HIERARCHY_CHANGED", 0)).append(" |\n");
        md.append("| Affected plugin references | ").append(r.affectedCount()).append(" |\n");
        md.append("| Heuristic source findings | ").append(r.sourceFindings.size()).append(r.sourceFindingsTruncated ? " (truncated)" : "").append(" |\n\n");
        md.append("### Changes by category / type\n\n| Category | Count |\n|---|---|\n");
        for (String cat : VersionDiff.orderedCategories()) {
            md.append("| ").append(cat).append(" | ").append(r.diff.countsByCategory.getOrDefault(cat, 0)).append(" |\n");
        }
        md.append("\n| Change type | Count |\n|---|---|\n");
        for (Map.Entry<String, Integer> e : r.diff.countsByType.entrySet()) {
            md.append("| ").append(e.getKey()).append(" | ").append(e.getValue()).append(" |\n");
        }
        md.append("\n## Version matrix (affected references by input)\n\n");
        md.append("| Target -> / Source v | ").append(r.to.label()).append(" (from ").append(r.from.label()).append(") |\n|---|---|\n");
        if (r.inputs.isEmpty()) {
            md.append("| (no plugin JARs supplied) | 0 |\n");
        }
        for (InputAnalysis in : r.inputs) {
            Map<String, Integer> byCat = new TreeMap<>();
            for (AffectedReference a : in.affected()) {
                byCat.merge(a.change().category(), 1, Integer::sum);
            }
            md.append("| ").append(in.path()).append(" | ").append(in.affected().size()).append(" ")
                    .append(byCat.isEmpty() ? "" : byCat.toString()).append(" |\n");
        }
        md.append("\n## Inputs\n\n");
        if (r.inputs.isEmpty()) {
            md.append("- No plugin JAR inputs; this is a pure API/NMS diff report.\n");
        }
        for (InputAnalysis in : r.inputs) {
            md.append("- `").append(in.path()).append("` — affected: ").append(in.affected().size())
                    .append(in.truncated() ? " (truncated)" : "");
            if (in.error() != null) {
                md.append(" — ERROR: ").append(in.error());
            }
            md.append("\n");
            if (!in.lookupRisks().isEmpty()) {
                md.append("  - Review ").append(in.lookupRisks().size())
                        .append(" reflective lookup sites. The first 20 are shown here. See JSON for the full recorded list.\n");
                for (var risk : in.lookupRisks().stream().limit(20).toList()) {
                    md.append("    - `").append(risk.pluginClass()).append(":").append(risk.line())
                            .append("` calls `").append(risk.owner()).append(".").append(risk.name()).append("`\n");
                }
            }
        }
        md.append("\n## Affected symbols and suggestions\n\n");
        Map<String, List<String>> byChange = new LinkedHashMap<>();
        VersionDiff.SymbolChange changeByKey = null;
        Map<String, VersionDiff.SymbolChange> changeLookup = new LinkedHashMap<>();
        Map<String, VersionDiff.Suggestion> suggestionLookup = new LinkedHashMap<>();
        for (InputAnalysis in : r.inputs) {
            for (AffectedReference a : in.affected()) {
                String k = a.change().key();
                changeLookup.putIfAbsent(k, a.change());
                suggestionLookup.putIfAbsent(k, a.suggestion());
                String loc = Path.of(in.path()).getFileName() + "!" + a.pluginClass();
                if (a.line() > 0) {
                    loc += ":" + a.line();
                }
                byChange.computeIfAbsent(k, x -> new ArrayList<>()).add(loc + " [" + a.refType() + "]");
            }
        }
        if (byChange.isEmpty()) {
            md.append("No affected references were found in the supplied plugin JARs.\n");
        } else {
            md.append("| Change | Symbol | Suggestion (confidence) | Evidence | Locations |\n|---|---|---|---|---|\n");
            int shown = 0;
            for (Map.Entry<String, List<String>> e : byChange.entrySet()) {
                if (shown++ >= 200) {
                    md.append("\n> Affected-symbol table truncated after 200 unique changes; see the JSON report for all ")
                            .append(byChange.size()).append(" unique changes.\n");
                    break;
                }
                VersionDiff.SymbolChange c = changeLookup.get(e.getKey());
                VersionDiff.Suggestion s = suggestionLookup.get(e.getKey());
                String symbol = c.className() + "#" + c.memberName() + (c.oldDescriptor().isEmpty() ? "" : " " + c.oldDescriptor());
                if (!c.newDescriptor().isEmpty()) {
                    symbol += " -> " + c.newDescriptor();
                }
                String suggestion = s == null ? "none" : (s.owner() != null ? s.owner() : "") + (s.name() != null ? "#" + s.name() : "")
                        + (s.descriptor() != null ? " " + s.descriptor() : "") + " (" + s.confidence() + ")";
                String evidence = s == null ? "no evidence-based candidate" : s.evidence();
                List<String> locs = e.getValue();
                String locText = String.join(", ", locs.size() > 4 ? locs.subList(0, 4) : locs);
                if (locs.size() > 4) {
                    locText += " …(+" + (locs.size() - 4) + ")";
                }
                md.append("| ").append(c.changeType()).append(" | `").append(escapePipes(symbol)).append("` | ")
                        .append(escapePipes(suggestion)).append(" | ").append(escapePipes(evidence)).append(" | ")
                        .append(escapePipes(locText)).append(" |\n");
            }
        }
        md.append("\n## Source findings\n\n");
        if (r.sourceFindings.isEmpty()) {
            md.append("No source roots supplied or no heuristic matches.\n");
        } else {
            md.append("| File:line | Change | Suggestion | Note |\n|---|---|---|---|\n");
            int shown = 0;
            for (SourceFinding f : r.sourceFindings) {
                if (shown++ >= 100) {
                    md.append("\n> Source-finding table truncated after 100 rows; see the JSON report for all ").append(r.sourceFindings.size()).append(" findings.\n");
                    break;
                }
                VersionDiff.Suggestion s = f.suggestion();
                String sug = s == null ? "none" : (s.owner() == null ? "" : s.owner()) + (s.name() == null ? "" : "#" + s.name()) + " (" + s.confidence() + ")";
                md.append("| `").append(f.file()).append(":").append(f.line()).append("` | ")
                        .append(f.change().changeType()).append(" `").append(escapePipes(f.change().className())).append("#")
                        .append(escapePipes(f.change().memberName())).append("` | ").append(escapePipes(sug)).append(" | ")
                        .append(escapePipes(f.note())).append(" |\n");
            }
        }
        md.append("\n## Migration patch preview\n\n");
        md.append("- Applied: **false** (preview only)\n- Changed files: ").append(r.patchPreview.changedFiles())
                .append("\n- Line replacements: ").append(r.patchPreview.replacements()).append("\n\n");
        md.append("```diff\n").append(r.patchPreview.diff()).append("```\n\n");
        md.append("## Limitations\n\n");
        for (String l : r.limitations) {
            md.append("- ").append(l).append("\n");
        }
        return md.toString();
    }

    private static String escapePipes(String s) {
        return s == null ? "" : s.replace("|", "\\|").replace("\n", " ");
    }

    public static Map<String, Object> toSarif(Report r) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("$schema", "https://json.schemastore.org/sarif-2.1.0.json");
        root.put("version", "2.1.0");
        Map<String, Object> run = new LinkedHashMap<>();
        Map<String, Object> driver = new LinkedHashMap<>();
        driver.put("name", TOOL_NAME);
        driver.put("version", ViaConstants.VERSION);
        List<Map<String, Object>> rules = new ArrayList<>();
        Set<String> ruleIds = new LinkedHashSet<>();
        for (VersionDiff.SymbolChange c : r.diff.changes) {
            String ruleId = "viadev/" + c.changeType();
            if (ruleIds.add(ruleId)) {
                Map<String, Object> rule = new LinkedHashMap<>();
                rule.put("id", ruleId);
                rule.put("name", c.changeType());
                rule.put("shortDescription", Map.of("text", "ViaDev migration finding: " + c.changeType()));
                rule.put("defaultConfiguration", Map.of("level", levelFor(c.changeType())));
                rules.add(rule);
            }
        }
        driver.put("rules", rules);
        run.put("tool", Map.of("driver", driver));
        List<Map<String, Object>> results = new ArrayList<>();
        for (InputAnalysis in : r.inputs) {
            for (AffectedReference a : in.affected()) {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("ruleId", "viadev/" + a.change().changeType());
                result.put("level", levelFor(a.change().changeType()));
                String suggestionText = a.suggestion() == null ? "no evidence-based replacement candidate"
                        : "suggestion=" + a.suggestion().owner() + (a.suggestion().name() == null ? "" : "#" + a.suggestion().name())
                        + (a.suggestion().descriptor() == null ? "" : " " + a.suggestion().descriptor())
                        + " (" + a.suggestion().confidence() + "; " + a.suggestion().evidence() + ")";
                result.put("message", Map.of("text", "Plugin " + a.pluginClass() + " references " + a.refType() + " "
                        + a.owner() + (a.name().isEmpty() ? "" : "#" + a.name()) + " " + a.descriptor()
                        + "; " + a.change().changeType() + "(" + a.change().category() + "); " + suggestionText));
                Map<String, Object> physical = new LinkedHashMap<>();
                physical.put("artifactLocation", Map.of("uri", in.path().replace('\\', '/')));
                physical.put("region", Map.of("startLine", Math.max(1, a.line())));
                Map<String, Object> loc = new LinkedHashMap<>();
                loc.put("physicalLocation", physical);
                loc.put("message", Map.of("text", "JAR " + in.path() + " class " + a.pluginClass()));
                result.put("locations", List.of(loc));
                Map<String, Object> props = new LinkedHashMap<>();
                props.put("sourceType", "jar");
                props.put("pluginClass", a.pluginClass());
                props.put("refType", a.refType());
                props.put("changeType", a.change().changeType());
                props.put("category", a.change().category());
                props.put("confidence", a.confidence());
                result.put("properties", props);
                results.add(result);
            }
        }
        for (SourceFinding f : r.sourceFindings) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ruleId", "viadev/" + f.change().changeType());
            result.put("level", levelFor(f.change().changeType()));
            result.put("message", Map.of("text", "Heuristic source match for " + f.change().changeType() + " "
                    + f.change().className() + "#" + f.change().memberName() + " at " + f.file() + ":" + f.line()));
            Map<String, Object> physical = new LinkedHashMap<>();
            physical.put("artifactLocation", Map.of("uri", Path.of(f.file()).toAbsolutePath().toString().replace('\\', '/')));
            physical.put("region", Map.of("startLine", Math.max(1, f.line())));
            Map<String, Object> loc = new LinkedHashMap<>();
            loc.put("physicalLocation", physical);
            result.put("locations", List.of(loc));
            Map<String, Object> props = new LinkedHashMap<>();
            props.put("sourceType", "source-heuristic");
            props.put("note", f.note());
            result.put("properties", props);
            results.add(result);
        }
        run.put("results", results);
        root.put("runs", List.of(run));
        return root;
    }

    private static String levelFor(String changeType) {
        return switch (changeType) {
            case "REMOVED_CLASS", "REMOVED_METHOD", "REMOVED_FIELD", "METHOD_SIGNATURE_CHANGED", "FIELD_TYPE_CHANGED" -> "error";
            case "CLASS_HIERARCHY_CHANGED" -> "warning";
            default -> "note";
        };
    }

    /** Writes the requested formats (json, md, sarif, diff/patch, or all) into outputDir. */
    public static List<Path> writeOutputs(Report report, Path outputDir, String baseName, List<String> formats) throws IOException {
        Files.createDirectories(outputDir);
        Set<String> wanted = new LinkedHashSet<>();
        for (String f : formats) {
            if (f.equalsIgnoreCase("all")) {
                wanted.addAll(List.of("json", "md", "sarif", "diff"));
            } else {
                wanted.add(f.toLowerCase(java.util.Locale.ROOT));
            }
        }
        List<Path> written = new ArrayList<>();
        if (wanted.contains("json")) {
            Path p = outputDir.resolve(baseName + ".json");
            Files.writeString(p, toJson(report), StandardCharsets.UTF_8);
            written.add(p);
        }
        if (wanted.contains("md") || wanted.contains("markdown")) {
            Path p = outputDir.resolve(baseName + ".md");
            Files.writeString(p, renderMarkdown(report), StandardCharsets.UTF_8);
            written.add(p);
        }
        if (wanted.contains("sarif")) {
            Path p = outputDir.resolve(baseName + ".sarif");
            Files.writeString(p, PRETTY_GSON.toJson(toSarif(report)), StandardCharsets.UTF_8);
            written.add(p);
        }
        if (wanted.contains("diff") || wanted.contains("patch")) {
            Path p = outputDir.resolve(baseName + ".patch");
            Files.writeString(p, report.patchPreview.diff(), StandardCharsets.UTF_8);
            written.add(p);
        }
        return written;
    }
}
