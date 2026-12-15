package viaplugin.viamapping;

import viaplugin.viadev.ReferenceScanner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Missing-symbol analysis, candidate/confidence/evidence model, coverage statistics and optional
 * real-plugin usage accounting for a mapping package.
 *
 * <p>Candidates are diagnostic only. They are never inserted into the runtime mapping package;
 * runtime keeps fail-closed behavior for missing targets. Confidence is evidence strength, not a
 * compatibility claim: {@code VERIFIED} means the mapped target symbol exists in the validated
 * target index; higher verification layers (bytecode, isolated JVM, real server, plugin function)
 * are tracked separately by {@link ViaMappingVerifier} and the test suites.</p>
 */
public final class MappingAnalyzer {
    public enum Confidence { VERIFIED, HIGH, MEDIUM, LOW, AMBIGUOUS, UNSUPPORTED }

    public enum Category {
        A("仅名称变化，可直接映射"),
        B("包名或所属类变化，需要验证"),
        C("签名变化，需要兼容适配器"),
        D("行为或内部结构变化，需要人工或专门技术分析"),
        E("目标功能已删除，无法直接映射"),
        F("证据不足，暂时无法确认");
        final String description;

        Category(String description) {
            this.description = description;
        }
    }

    public record Candidate(String sourceVersion, String kind, String sourceOwner, String sourceName,
                            String sourceDescriptor, String targetOwner, String targetName, String targetDescriptor,
                            Category category, Confidence confidence, List<String> evidence, List<String> alternatives) {
    }

    public record MissingSymbol(String sourceVersion, String kind, String sourceOwner, String sourceName,
                                String sourceDescriptor, String targetOwner, String targetName, String targetDescriptor,
                                Category category, Confidence confidence, List<String> evidence,
                                List<String> alternatives) {
    }

    public record PluginUsage(String plugin, String sourceVersion, String kind, String owner, String name,
                              String descriptor, String targetOwner, String targetName, String targetDescriptor,
                              int referenceCount, Confidence confidence, List<String> evidence) {
    }

    public static final class SourceCoverage {
        public String version;
        public String token;
        public int totalClassMappings;
        public int renamedClasses;
        public int classesWithTarget;
        public int classesMissingTarget;
        public int renamedClassesMissingTarget;
        public int totalMethodMappings;
        public int methodsVerified;
        public int methodsMissingTarget;
        public int methodsOwnerClassMissing;
        public int totalFieldMappings;
        public int fieldsVerified;
        public int fieldsMissingTarget;
        public int fieldsOwnerClassMissing;
        public int candidates;
        public Map<String, Integer> candidatesByConfidence = new TreeMap<>();
        public Map<String, Integer> candidatesByCategory = new TreeMap<>();
        public int signatureChanges;
        public int unsupported;
        public int conflicts;
        public int pluginMissingReferences;

        public double symbolMappingCoverage() {
            long total = (long) totalClassMappings + totalMethodMappings + totalFieldMappings;
            long resolved = (long) classesWithTarget + methodsVerified + fieldsVerified;
            return total == 0 ? 0.0 : (double) resolved / total;
        }
    }

    public static final class Report {
        public final String dataVersion;
        public final int formatVersion;
        public final String targetVersion;
        public final Map<String, SourceCoverage> coverage = new LinkedHashMap<>();
        public final List<Candidate> candidates = new ArrayList<>();
        public final List<MissingSymbol> unsupported = new ArrayList<>();
        public final List<PluginUsage> pluginUsage = new ArrayList<>();
        public final Map<String, Integer> conflictsByKind = new TreeMap<>();
        public int totalConflicts;
        public int tokenAliasConflicts;
        public boolean pluginUsageTruncated;
        public final Map<String, Integer> distinctSites = new LinkedHashMap<>();
        public final Map<String, String> scanErrors = new LinkedHashMap<>();
        public final Map<String, Integer> sitesByClass = new java.util.TreeMap<>();
        public int integrityErrors;

        Report(MappingPack pack) {
            this.dataVersion = pack.dataVersion;
            this.formatVersion = pack.formatVersion;
            this.targetVersion = pack.targetVersion;
        }
    }

    private MappingAnalyzer() {
    }

    public static Report analyze(MappingPack pack, List<Path> pluginJars) {
        Report report = new Report(pack);
        Map<String, List<MappingPack.TargetMember>> memberCache = new HashMap<>();
        report.integrityErrors = pack.integrityErrors.size();
        for (Map.Entry<String, Integer> e : conflictKindCounts(pack).entrySet()) {
            report.conflictsByKind.put(e.getKey(), e.getValue());
        }
        report.totalConflicts = pack.conflicts.size();
        report.tokenAliasConflicts = countTokenAliasConflicts(pack);
        Map<String, Map<String, MissingRef>> missingByVersion = new LinkedHashMap<>();
        for (String version : pack.sourceVersions) {
            MappingPack.SourceData sd = pack.source(version);
            SourceCoverage cov = new SourceCoverage();
            cov.version = version;
            cov.token = sd.token;
            cov.totalClassMappings = sd.classes.size();
            cov.renamedClasses = sd.renamedClassCount;
            for (MappingPack.SourceClass sc : sd.classes.values()) {
                boolean classExists = pack.hasTargetClass(sc.mojang);
                if (classExists) {
                    cov.classesWithTarget++;
                } else {
                    cov.classesMissingTarget++;
                    if (!sc.spigot.equals(sc.mojang)) cov.renamedClassesMissingTarget++;
                    missingByVersion.computeIfAbsent(version, k -> new LinkedHashMap<>())
                            .put("CLASS|" + sc.spigot + "||",
                                    new MissingRef("CLASS", sc.spigot, "", "", sc.mojang, "", ""));
                    List<String> evidence = new ArrayList<>();
                    evidence.add("official-reobf-tiny-class-mapping");
                    evidence.add("target-class-missing");
                    List<String> alternatives = targetClassesBySimpleName(pack, sc.mojang);
                    Candidate c = new Candidate(version, "CLASS", sc.spigot, "", "", sc.mojang, "", "",
                            alternatives.size() == 1 ? Category.B : Category.F,
                            alternatives.size() == 1 ? Confidence.MEDIUM
                                    : (alternatives.size() > 1 ? Confidence.AMBIGUOUS : Confidence.UNSUPPORTED),
                            evidence, alternatives);
                    if (c.confidence() == Confidence.UNSUPPORTED) {
                        report.unsupported.add(new MissingSymbol(version, "CLASS", sc.spigot, "", "", sc.mojang, "", "",
                                c.category(), c.confidence(), c.evidence(), c.alternatives()));
                        cov.unsupported++;
                    } else {
                        report.candidates.add(c);
                        cov.candidates++;
                        cov.candidatesByConfidence.merge(c.confidence().name(), 1, Integer::sum);
                        cov.candidatesByCategory.merge(c.category().name(), 1, Integer::sum);
                    }
                }
                cov.totalMethodMappings += sc.methods.size();
                cov.totalFieldMappings += sc.fields.size();
                if (!classExists) {
                    cov.methodsOwnerClassMissing += sc.methods.size();
                    cov.fieldsOwnerClassMissing += sc.fields.size();
                    for (MappingPack.SourceMember m : sc.methods) {
                        putMissing(missingByVersion, version, "METHOD", sc.spigot, m, sc.mojang);
                    }
                    for (MappingPack.SourceMember f : sc.fields) {
                        putMissing(missingByVersion, version, "FIELD", sc.spigot, f, sc.mojang);
                    }
                    continue;
                }
                for (MappingPack.SourceMember m : sc.methods) {
                    if (pack.hasTargetMember(sc.mojang, m.targetName(), m.targetDescriptor(), true)) {
                        cov.methodsVerified++;
                        continue;
                    }
                    cov.methodsMissingTarget++;
                    Candidate c = candidateForMember(pack, version, sd, sc, m, true, memberCache);
                    if (c.confidence() == Confidence.UNSUPPORTED) {
                        report.unsupported.add(toMissing(c));
                        cov.unsupported++;
                    } else {
                        report.candidates.add(c);
                        cov.candidates++;
                        cov.candidatesByConfidence.merge(c.confidence().name(), 1, Integer::sum);
                        cov.candidatesByCategory.merge(c.category().name(), 1, Integer::sum);
                        if (c.category() == Category.C) cov.signatureChanges++;
                    }
                    putMissing(missingByVersion, version, "METHOD", sc.spigot, m, sc.mojang);
                }
                for (MappingPack.SourceMember f : sc.fields) {
                    if (pack.hasTargetMember(sc.mojang, f.targetName(), f.targetDescriptor(), false)) {
                        cov.fieldsVerified++;
                        continue;
                    }
                    cov.fieldsMissingTarget++;
                    Candidate c = candidateForMember(pack, version, sd, sc, f, false, memberCache);
                    if (c.confidence() == Confidence.UNSUPPORTED) {
                        report.unsupported.add(toMissing(c));
                        cov.unsupported++;
                    } else {
                        report.candidates.add(c);
                        cov.candidates++;
                        cov.candidatesByConfidence.merge(c.confidence().name(), 1, Integer::sum);
                        cov.candidatesByCategory.merge(c.category().name(), 1, Integer::sum);
                    }
                    putMissing(missingByVersion, version, "FIELD", sc.spigot, f, sc.mojang);
                }
            }
            cov.conflicts = countConflictsForVersion(pack, version);
            report.coverage.put(version, cov);
        }
        if (pluginJars != null && !pluginJars.isEmpty()) {
            analyzePluginUsage(pack, report, missingByVersion, pluginJars);
        }
        report.candidates.sort(Comparator.comparing(Candidate::sourceVersion, MappingGenerator::compareVersions)
                .thenComparing(Candidate::kind).thenComparing(Candidate::sourceOwner).thenComparing(Candidate::sourceName)
                .thenComparing(Candidate::sourceDescriptor));
        report.unsupported.sort(Comparator.comparing(MissingSymbol::sourceVersion, MappingGenerator::compareVersions)
                .thenComparing(MissingSymbol::kind).thenComparing(MissingSymbol::sourceOwner)
                .thenComparing(MissingSymbol::sourceName));
        report.pluginUsage.sort(Comparator.comparing(PluginUsage::sourceVersion, MappingGenerator::compareVersions)
                .thenComparing(PluginUsage::plugin).thenComparing(PluginUsage::owner).thenComparing(PluginUsage::name));
        return report;
    }

    private static Candidate candidateForMember(MappingPack pack, String version, MappingPack.SourceData sd,
                                                MappingPack.SourceClass sc, MappingPack.SourceMember m, boolean method,
                                                Map<String, List<MappingPack.TargetMember>> memberCache) {
        List<String> evidence = new ArrayList<>();
        evidence.add("official-reobf-tiny-member-mapping");
        evidence.add("target-member-missing");
        List<String> alternatives = new ArrayList<>();
        Set<String> sameName = new LinkedHashSet<>();
        Set<String> sameDesc = new LinkedHashSet<>();
        List<MappingPack.TargetMember> hierarchyMembers = memberCache.computeIfAbsent(
                method + "|" + sc.mojang, k -> targetMembersInHierarchy(pack, sc.mojang, method));
        for (MappingPack.TargetMember tm : hierarchyMembers) {
            if (tm.name().equals(m.targetName())) {
                sameName.add(tm.name() + tm.descriptor());
            }
            if (tm.descriptor().equals(m.targetDescriptor()) && !tm.name().equals(m.targetName())) {
                sameDesc.add(tm.name() + tm.descriptor());
            }
        }
        String targetOwner = sc.mojang;
        if (sameName.size() == 1) {
            String alt = sameName.iterator().next();
            alternatives.add(alt);
            evidence.add("same-target-name-different-descriptor-in-target-hierarchy");
            return new Candidate(version, method ? "METHOD" : "FIELD", sc.spigot, m.spigotName(), m.spigotDescriptor(),
                    targetOwner, m.targetName(), m.targetDescriptor(), Category.C, Confidence.MEDIUM, evidence, alternatives);
        }
        if (sameName.size() > 1) {
            alternatives.addAll(sameName);
            evidence.add("multiple-target-overloads-with-same-name");
            return new Candidate(version, method ? "METHOD" : "FIELD", sc.spigot, m.spigotName(), m.spigotDescriptor(),
                    targetOwner, m.targetName(), m.targetDescriptor(), Category.C, Confidence.AMBIGUOUS, evidence, alternatives);
        }
        if (sameDesc.size() == 1) {
            String alt = sameDesc.iterator().next();
            alternatives.add(alt);
            evidence.add("unique-same-descriptor-different-name-in-target-hierarchy");
            return new Candidate(version, method ? "METHOD" : "FIELD", sc.spigot, m.spigotName(), m.spigotDescriptor(),
                    targetOwner, m.targetName(), m.targetDescriptor(), Category.C, Confidence.LOW, evidence, alternatives);
        }
        if (sameDesc.size() > 1) {
            alternatives.addAll(sameDesc);
            evidence.add("multiple-same-descriptor-candidates");
            return new Candidate(version, method ? "METHOD" : "FIELD", sc.spigot, m.spigotName(), m.spigotDescriptor(),
                    targetOwner, m.targetName(), m.targetDescriptor(), Category.C, Confidence.AMBIGUOUS, evidence, alternatives);
        }
        // No same-name/same-descriptor candidate. Classify as unsupported (not inserted into runtime).
        evidence.add("no-evidence-based-candidate");
        return new Candidate(version, method ? "METHOD" : "FIELD", sc.spigot, m.spigotName(), m.spigotDescriptor(),
                targetOwner, m.targetName(), m.targetDescriptor(), Category.E, Confidence.UNSUPPORTED, evidence, alternatives);
    }

    private static MissingSymbol toMissing(Candidate c) {
        return new MissingSymbol(c.sourceVersion(), c.kind(), c.sourceOwner(), c.sourceName(), c.sourceDescriptor(),
                c.targetOwner(), c.targetName(), c.targetDescriptor(), c.category(), c.confidence(), c.evidence(),
                c.alternatives());
    }

    private static List<MappingPack.TargetMember> targetMembersInHierarchy(MappingPack pack, String owner, boolean method) {
        List<MappingPack.TargetMember> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        ArrayDeque<String> work = new ArrayDeque<>();
        work.push(owner);
        while (!work.isEmpty()) {
            String cur = work.pop();
            if (!seen.add(cur)) continue;
            MappingPack.TargetClass tc = pack.targetClasses.get(cur);
            if (tc == null) continue;
            (method ? tc.methods : tc.fields).values().forEach(out::add);
            if (tc.superName != null) work.push(tc.superName);
            for (String i : tc.interfaces) work.push(i);
        }
        return out;
    }

    private static List<String> targetClassesBySimpleName(MappingPack pack, String className) {
        String simple = className.contains("/") ? className.substring(className.lastIndexOf('/') + 1)
                : (className.contains(".") ? className.substring(className.lastIndexOf('.') + 1) : className);
        List<String> out = new ArrayList<>();
        for (String name : pack.targetClasses.keySet()) {
            String s = name.contains("/") ? name.substring(name.lastIndexOf('/') + 1) : name;
            if (s.equals(simple)) out.add(name);
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    private static Map<String, Integer> conflictKindCounts(MappingPack pack) {
        Map<String, Integer> counts = new TreeMap<>();
        for (var c : pack.conflicts) {
            String kind = c.has("kind") ? c.get("kind").getAsString() : "UNKNOWN";
            counts.merge(kind, 1, Integer::sum);
        }
        return counts;
    }

    private static int countTokenAliasConflicts(MappingPack pack) {
        // Count conflicts where two versions sharing the same CraftBukkit token disagree.
        Map<String, Set<String>> byToken = new LinkedHashMap<>();
        for (String version : pack.sourceVersions) {
            String token = pack.source(version).token;
            if (token != null) byToken.computeIfAbsent(token, k -> new TreeSet<>()).add(version);
        }
        int count = 0;
        for (var c : pack.conflicts) {
            if (!c.has("byVersion") || !c.get("byVersion").isJsonObject()) continue;
            var byVersion = c.getAsJsonObject("byVersion");
            for (Set<String> alias : byToken.values()) {
                if (alias.size() <= 1) continue;
                boolean allPresent = true;
                Set<String> values = new TreeSet<>();
                for (String version : alias) {
                    if (!byVersion.has(version)) {
                        allPresent = false;
                        break;
                    }
                    values.add(byVersion.get(version).getAsString());
                }
                if (allPresent && values.size() > 1) {
                    count++;
                    break;
                }
            }
        }
        return count;
    }

    private static int countConflictsForVersion(MappingPack pack, String version) {
        int n = 0;
        for (var c : pack.conflicts) {
            if (c.has("byVersion") && c.get("byVersion").isJsonObject()
                    && c.getAsJsonObject("byVersion").has(version)) {
                n++;
            }
        }
        return n;
    }

    private static void putMissing(Map<String, Map<String, MissingRef>> index, String version, String kind,
                                   String owner, MappingPack.SourceMember m, String targetOwner) {
        String key = kind + "|" + owner + "|" + m.spigotName() + "|" + m.spigotDescriptor();
        index.computeIfAbsent(version, k -> new LinkedHashMap<>())
                .put(key, new MissingRef(kind, owner, m.spigotName(), m.spigotDescriptor(), targetOwner,
                        m.targetName(), m.targetDescriptor()));
    }

    private record MissingRef(String kind, String owner, String name, String descriptor, String targetOwner,
                              String targetName, String targetDescriptor) {
    }

    private static void analyzePluginUsage(MappingPack pack, Report report,
                                           Map<String, Map<String, MissingRef>> missingByVersion,
                                           List<Path> pluginJars) {
        // Scan each plugin once; count unique reference sites per missing symbol.
        for (Path jar : pluginJars) {
            Map<String, Map<String, Integer>> counts = new LinkedHashMap<>();
            List<ReferenceScanner.Ref> refs;
            try {
                refs = ReferenceScanner.scanJar(jar);
            } catch (IOException | RuntimeException e) {
                report.scanErrors.put(jar.getFileName().toString(), e.toString());
                continue;
            }
            Set<String> seenRef = new HashSet<>();
            Set<ReferenceScanner.Ref> distinct = new HashSet<>();
            for (ReferenceScanner.Ref ref : refs) {
                String owner = ref.owner().replace('.', '/');
                for (String version : pack.sourceVersions) {
                    Map<String, MissingRef> missing = missingByVersion.getOrDefault(version, Map.of());
                    if (missing.isEmpty()) continue;
                    if (ref.refType().equals("CLASS")) {
                        // Class references to a missing target class.
                        MappingPack.SourceClass sc = pack.source(version).classes.get(owner);
                        if (sc != null && !pack.hasTargetClass(sc.mojang)) {
                            String key = version + "|CLASS|" + sc.spigot + "||";
                            distinct.add(ref);
                            if (seenRef.add(key + "|" + ref.pluginClass() + "|" + ref.line())) {
                                counts.computeIfAbsent(key, k -> new LinkedHashMap<>()).merge(jar.getFileName().toString(), 1, Integer::sum);
                            }
                        }
                        continue;
                    }
                    if (!ref.refType().equals("METHOD") && !ref.refType().equals("FIELD")) continue;
                    String kind = ref.refType();
                    MissingRef hit = null;
                    // Direct owner match and inherited-member lookup via source hierarchy.
                    MappingPack.SourceData sd = pack.source(version);
                    ArrayDeque<String> work = new ArrayDeque<>();
                    Set<String> visited = new HashSet<>();
                    work.push(owner);
                    while (!work.isEmpty() && hit == null) {
                        String cur = work.pop();
                        if (!visited.add(cur)) continue;
                        MissingRef mr = missing.get(kind + "|" + cur + "|" + ref.name() + "|" + ref.descriptor());
                        if (mr != null) {
                            hit = mr;
                            break;
                        }
                        String[] h = sd.hierarchy.get(cur);
                        if (h != null) {
                            if (h[0] != null && !h[0].isEmpty()) work.push(h[0]);
                            for (int i = 1; i < h.length; i++) if (h[i] != null && !h[i].isEmpty()) work.push(h[i]);
                        }
                    }
                    if (hit == null) continue;
                    String key = version + "|" + kind + "|" + hit.owner() + "|" + hit.name() + "|" + hit.descriptor();
                    distinct.add(ref);
                    String site = version + "|" + ref;
                    if (seenRef.add(site)) {
                        counts.computeIfAbsent(key, k -> new LinkedHashMap<>()).merge(jar.getFileName().toString(), 1, Integer::sum);
                    }
                }
            }
            String file = jar.getFileName().toString();
            report.distinctSites.put(file, distinct.size());
            for (var ref : distinct) report.sitesByClass.merge(file + "|" + ref.pluginClass(), 1, Integer::sum);
            for (Map.Entry<String, Map<String, Integer>> e : counts.entrySet()) {
                String[] parts = e.getKey().split("\\|", 5);
                String version = parts[0];
                String kind = parts[1];
                String owner = parts[2];
                String name = parts[3];
                String desc = parts[4];
                // Find matching missing entry for target/confidence details.
                MissingRef mr = missingByVersion.getOrDefault(version, Map.of()).get(kind + "|" + owner + "|" + name + "|" + desc);
                if (mr == null) continue;
                int total = 0;
                for (int n : e.getValue().values()) total += n;
                report.coverage.get(version).pluginMissingReferences += total;
                Candidate c = report.candidates.stream()
                        .filter(x -> x.sourceVersion().equals(version) && x.kind().equals(kind)
                                && x.sourceOwner().equals(owner) && x.sourceName().equals(name)
                                && x.sourceDescriptor().equals(desc))
                        .findFirst().orElse(null);
                report.pluginUsage.add(new PluginUsage(jar.getFileName().toString(), version, kind, owner, name, desc,
                        mr.targetOwner(), mr.targetName(), mr.targetDescriptor(), total,
                        c == null ? Confidence.UNSUPPORTED : c.confidence(),
                        c == null ? List.of("official-reobf-tiny-member-mapping", "target-member-missing", "no-evidence-based-candidate")
                                : c.evidence()));
            }
        }
    }

    // ------------------------------------------------------------------ JSON / Markdown rendering

    public static Map<String, Object> toJson(Report r, MappingPack pack) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("tool", "ViaMapping");
        root.put("schema", "via-mapping-analysis/v1");
        root.put("dataVersion", r.dataVersion);
        root.put("formatVersion", r.formatVersion);
        root.put("targetServer", r.targetVersion);
        root.put("integrityErrors", pack.integrityErrors);
        Map<String, Object> summary = new LinkedHashMap<>();
        int totalClasses = 0;
        int classesWithTarget = 0;
        int totalMethods = 0;
        int methodsVerified = 0;
        int totalFields = 0;
        int fieldsVerified = 0;
        int candidates = 0;
        int unsupported = 0;
        int conflicts = r.totalConflicts;
        for (SourceCoverage c : r.coverage.values()) {
            totalClasses += c.totalClassMappings;
            classesWithTarget += c.classesWithTarget;
            totalMethods += c.totalMethodMappings;
            methodsVerified += c.methodsVerified;
            totalFields += c.totalFieldMappings;
            fieldsVerified += c.fieldsVerified;
            candidates += c.candidates;
            unsupported += c.unsupported;
        }
        summary.put("sources", r.coverage.size());
        summary.put("targetClasses", pack.targetClasses.size());
        summary.put("totalClassMappings", totalClasses);
        summary.put("classesWithTarget", classesWithTarget);
        summary.put("totalMethodMappings", totalMethods);
        summary.put("methodsVerified", methodsVerified);
        summary.put("totalFieldMappings", totalFields);
        summary.put("fieldsVerified", fieldsVerified);
        long totalMappings = (long) totalClasses + totalMethods + totalFields;
        long resolvedMappings = (long) classesWithTarget + methodsVerified + fieldsVerified;
        summary.put("symbolMappingCoverage", totalMappings == 0 ? 0.0 : (double) resolvedMappings / totalMappings);
        summary.put("candidates", candidates);
        summary.put("unsupportedSymbols", unsupported);
        summary.put("conflicts", conflicts);
        summary.put("conflictsByKind", r.conflictsByKind);
        summary.put("tokenAliasConflicts", r.tokenAliasConflicts);
        summary.put("pluginMissingReferences", r.coverage.values().stream().mapToInt(c -> c.pluginMissingReferences).sum());
        summary.put("distinctPluginSites", r.distinctSites);
        summary.put("scanErrors", r.scanErrors);
        root.put("sitesByClass", r.sitesByClass);
        root.put("summary", summary);

        Map<String, Object> coverage = new LinkedHashMap<>();
        for (var e : r.coverage.entrySet()) {
            SourceCoverage c = e.getValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("version", c.version);
            m.put("craftBukkitToken", c.token);
            m.put("totalClassMappings", c.totalClassMappings);
            m.put("renamedClasses", c.renamedClasses);
            m.put("classesWithTarget", c.classesWithTarget);
            m.put("classesMissingTarget", c.classesMissingTarget);
            m.put("renamedClasses", c.renamedClasses);
            m.put("renamedClassesMissingTarget", c.renamedClassesMissingTarget);
            m.put("renamedClassesWithTarget", c.renamedClasses - c.renamedClassesMissingTarget);
            m.put("totalMethodMappings", c.totalMethodMappings);
            m.put("methodsVerified", c.methodsVerified);
            m.put("methodsMissingTarget", c.methodsMissingTarget);
            m.put("methodsOwnerClassMissing", c.methodsOwnerClassMissing);
            m.put("totalFieldMappings", c.totalFieldMappings);
            m.put("fieldsVerified", c.fieldsVerified);
            m.put("fieldsMissingTarget", c.fieldsMissingTarget);
            m.put("fieldsOwnerClassMissing", c.fieldsOwnerClassMissing);
            m.put("symbolMappingCoverage", c.symbolMappingCoverage());
            m.put("candidates", c.candidates);
            m.put("candidatesByConfidence", c.candidatesByConfidence);
            m.put("candidatesByCategory", c.candidatesByCategory);
            m.put("signatureChanges", c.signatureChanges);
            m.put("unsupported", c.unsupported);
            m.put("conflicts", c.conflicts);
            m.put("pluginMissingReferences", c.pluginMissingReferences);
            coverage.put(e.getKey(), m);
        }
        root.put("coverage", coverage);
        root.put("candidates", candidatesJson(r.candidates));
        root.put("unsupported", unsupportedJson(r.unsupported));
        List<Map<String, Object>> usage = new ArrayList<>();
        for (PluginUsage u : r.pluginUsage) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("plugin", u.plugin());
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
            usage.add(m);
        }
        root.put("pluginUsage", usage);
        root.put("pluginUsageTruncated", r.pluginUsageTruncated);
        root.put("note", "Candidates are diagnostic evidence only and are NOT part of the runtime mapping package. "
                + "symbolMappingCoverage is a symbol-level statistic, not a plugin compatibility rate. VERIFIED here "
                + "means target-symbol validation only; bytecode/JVM/server/functional layers are reported separately.");
        return root;
    }

    private static List<Map<String, Object>> candidatesJson(List<Candidate> candidates) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Candidate c : candidates) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sourceVersion", c.sourceVersion());
            m.put("kind", c.kind());
            m.put("sourceOwner", c.sourceOwner());
            m.put("sourceName", c.sourceName());
            m.put("sourceDescriptor", c.sourceDescriptor());
            m.put("mappedTargetOwner", c.targetOwner());
            m.put("mappedTargetName", c.targetName());
            m.put("mappedTargetDescriptor", c.targetDescriptor());
            m.put("category", c.category().name());
            m.put("categoryDescription", c.category().description);
            m.put("confidence", c.confidence().name());
            m.put("evidence", c.evidence());
            m.put("alternatives", c.alternatives());
            m.put("runtimeRule", false);
            out.add(m);
        }
        return out;
    }

    private static List<Map<String, Object>> unsupportedJson(List<MissingSymbol> list) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (MissingSymbol c : list) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sourceVersion", c.sourceVersion());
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
            m.put("runtimeRule", false);
            out.add(m);
        }
        return out;
    }

    public static String toMarkdown(Report r, MappingPack pack) {
        StringBuilder md = new StringBuilder();
        md.append("# ViaMapping analysis\n\n");
        md.append("- Package: `").append(pack.directory).append("`\n");
        md.append("- Data version: `").append(r.dataVersion).append("` format ").append(r.formatVersion).append("\n");
        md.append("- Target server: `").append(r.targetVersion).append("`\n");
        md.append("- Integrity errors: ").append(r.integrityErrors).append("\n\n");
        md.append("## Coverage (symbol validation layer)\n\n");
        md.append("| Source | Token | Classes (resolved/total) | Renamed classes missing target | Methods (resolved/total) | Fields (resolved/total) | Owner-class missing (m/f) | Candidates | Unsupported | Conflicts |\n");
        md.append("|---|---|---:|---:|---:|---:|---:|---:|---:|---:|\n");
        for (SourceCoverage c : r.coverage.values()) {
            md.append("| ").append(c.version).append(" | ").append(c.token == null ? "" : c.token).append(" | ")
                    .append(c.classesWithTarget).append("/").append(c.totalClassMappings).append(" | ")
                    .append(c.renamedClassesMissingTarget).append(" | ")
                    .append(c.methodsVerified).append("/").append(c.totalMethodMappings).append(" | ")
                    .append(c.fieldsVerified).append("/").append(c.totalFieldMappings).append(" | ")
                    .append(c.methodsOwnerClassMissing).append("/").append(c.fieldsOwnerClassMissing).append(" | ")
                    .append(c.candidates).append(" | ").append(c.unsupported).append(" | ").append(c.conflicts).append(" |\n");
        }
        md.append("\nSymbol coverage = target-symbol resolved mappings / total source mappings; **not** a plugin compatibility rate.\n\n");
        md.append("## Conflicts\n\n");
        md.append("- Total conflicts: ").append(r.totalConflicts).append(" ").append(r.conflictsByKind).append("\n");
        md.append("- Token-alias conflicts (same CraftBukkit token, versions disagree): ").append(r.tokenAliasConflicts).append("\n\n");
        md.append("## Candidate evidence summary\n\n");
        md.append("| Source | Candidates | By confidence | By category | Signature changes |\n|---|---:|---|---|---:|\n");
        for (SourceCoverage c : r.coverage.values()) {
            md.append("| ").append(c.version).append(" | ").append(c.candidates).append(" | ")
                    .append(c.candidatesByConfidence).append(" | ").append(c.candidatesByCategory).append(" | ")
                    .append(c.signatureChanges).append(" |\n");
        }
        md.append("\nCandidates and unsupported symbols are **not** added to the runtime mapping package. Full candidate list: `analysis.json`.\n\n");
        if (!r.pluginUsage.isEmpty()) {
            md.append("## Real plugin gaps (most used missing symbols)\n\n");
            md.append("| Plugin | Source | Kind | Symbol | Ref count | Evidence/confidence |\n|---|---|---|---|---:|---|\n");
            int shown = 0;
            for (PluginUsage u : r.pluginUsage) {
                if (shown++ >= 50) break;
                md.append("| ").append(u.plugin()).append(" | ").append(u.sourceVersion()).append(" | ")
                        .append(u.kind()).append(" | `").append(u.owner()).append("#").append(u.name()).append(u.descriptor())
                        .append("` → `").append(u.targetOwner()).append("#").append(u.targetName()).append(u.targetDescriptor())
                        .append("` | ").append(u.referenceCount()).append(" | ").append(u.confidence()).append(" |\n");
            }
            if (r.pluginUsage.size() > 50) md.append("\n> Truncated after 50 rows; see JSON for all ").append(r.pluginUsage.size()).append(" rows.\n");
        }
        return md.toString();
    }
}
