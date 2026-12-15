package viaplugin.mapping;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.Type;

/**
 * Pure resolution logic: class references, member references (including inheritance fallback) and
 * descriptor remapping against the bundled target index and the reversed 1.21.11 / 1.21.8 mappings.
 */
final class MappingResolver {
    static final String SOURCE_1111 = "1.21.11";
    static final String SOURCE_112 = "1.21.8";

    private final MappingData data;
    final MappingData.TargetIndex target;
    /**
     * Source mappings selected for the current class/plugin (empty means "all loaded sources").
     * A token that resolves to multiple sources (v1_21_R6 -> 1.21.9 and 1.21.10) keeps both;
     * resolution then requires every candidate source to agree or fails closed as ambiguous.
     */
    private final List<MappingData.SourceMapping> preferredSources;

    MappingResolver(MappingData data) {
        this(data, (List<MappingData.SourceMapping>) null);
    }

    /**
     * @param preferredSource when non-null (determined per class from versioned CraftBukkit
     *                        references such as {@code v1_21_R5}) all unversioned/NMS lookups use
     *                        only this source mapping.
     */
    MappingResolver(MappingData data, MappingData.SourceMapping preferredSource) {
        this(data, preferredSource == null ? null : List.of(preferredSource));
    }

    MappingResolver(MappingData data, List<MappingData.SourceMapping> preferredSources) {
        this.data = data;
        this.target = data.target;
        this.preferredSources = preferredSources == null ? List.of() : List.copyOf(preferredSources);
    }

    /**
     * Candidate source mappings for this resolver. An explicit versioned CraftBukkit token in the
     * name is authoritative when it maps to known sources, but an exact per-class/plugin hint wins
     * over a token that aliases multiple source versions (R6). Without a token, the per-class hint
     * is used; without either, every loaded source is a candidate and resolver operations require
     * agreement.
     */
    List<MappingData.SourceMapping> candidateSources(String name) {
        String token = craftBukkitVersionToken(name);
        if (token != null) {
            List<MappingData.SourceMapping> byToken = data.sourcesForToken(token);
            if (!byToken.isEmpty()) {
                if (!preferredSources.isEmpty()) {
                    List<MappingData.SourceMapping> intersect = preferredSources.stream()
                            .filter(s -> token.equals(s.token)).toList();
                    if (intersect.size() == 1) {
                        return intersect;
                    }
                }
                return byToken;
            }
        }
        if (!preferredSources.isEmpty()) {
            return preferredSources;
        }
        return data.allSources();
    }

    // ------------------------------------------------------------------ result types

    static final class ClassResolution {
        final String from;
        final String mapped;
        final boolean legacyMapped;
        final MappingData.SourceMapping source;
        final RemapIssue issue;

        ClassResolution(String from, String mapped, boolean legacyMapped, MappingData.SourceMapping source,
                RemapIssue issue) {
            this.from = from;
            this.mapped = mapped;
            this.legacyMapped = legacyMapped;
            this.source = source;
            this.issue = issue;
        }

        static ClassResolution unchanged(String name) {
            return new ClassResolution(name, name, false, null, null);
        }

        static ClassResolution failure(String from, RemapIssue issue) {
            return new ClassResolution(from, from, false, null, issue);
        }
    }

    static final class DescResult {
        final String mapped;
        final RemapIssue issue;

        private DescResult(String mapped, RemapIssue issue) {
            this.mapped = mapped;
            this.issue = issue;
        }

        static DescResult ok(String mapped) {
            return new DescResult(mapped, null);
        }

        static DescResult fail(RemapIssue issue) {
            return new DescResult(null, issue);
        }

        boolean ok() {
            return issue == null;
        }
    }

    static final class MemberResolution {
        final String targetOwner;
        final String targetName;
        final String targetDesc;
        final RemapIssue issue;

        MemberResolution(String targetOwner, String targetName, String targetDesc, RemapIssue issue) {
            this.targetOwner = targetOwner;
            this.targetName = targetName;
            this.targetDesc = targetDesc;
            this.issue = issue;
        }

        static MemberResolution success(String owner, String name, String desc) {
            return new MemberResolution(owner, name, desc, null);
        }

        static MemberResolution failure(RemapIssue issue) {
            return new MemberResolution("", "", "", issue);
        }

        boolean ok() {
            return issue == null;
        }
    }

    // ------------------------------------------------------------------ namespaces

    static boolean isImmutableNamespace(String internalName) {
        return internalName.startsWith("java/") || internalName.startsWith("javax/")
                || internalName.startsWith("viaplugin/") || internalName.startsWith("jdk/")
                || internalName.startsWith("sun/") || internalName.startsWith("com/sun/");
    }

    static boolean isLegacyNamespace(String internalName) {
        return internalName.startsWith("net/minecraft/")
                || internalName.startsWith("org/bukkit/craftbukkit/")
                || internalName.startsWith("org/bukkit/")
                || internalName.startsWith("io/papermc/")
                || internalName.startsWith("com/destroystokyo/paper/");
    }

    /**
     * Returns the versioned CraftBukkit token (e.g. {@code v1_21_R7}) when {@code name} lives under
     * {@code org/bukkit/craftbukkit/<token>/...}, otherwise {@code null}.
     */
    static String craftBukkitVersionToken(String name) {
        String prefix = "org/bukkit/craftbukkit/";
        if (!name.startsWith(prefix)) {
            return null;
        }
        int slash = name.indexOf('/', prefix.length());
        if (slash < 0) {
            return null;
        }
        String token = name.substring(prefix.length(), slash);
        return token.startsWith("v") ? token : null;
    }



    // ------------------------------------------------------------------ class resolution

    ClassResolution resolveClass(String internalName) {
        if (internalName == null || internalName.isEmpty()) {
            return ClassResolution.unchanged(internalName == null ? "" : internalName);
        }
        if (isImmutableNamespace(internalName)) {
            return ClassResolution.unchanged(internalName);
        }
        boolean identity = target.hasClass(internalName);
        if (identity && !isLegacyNamespace(internalName)) return ClassResolution.unchanged(internalName);
        List<MappingData.SourceMapping> sets = candidateSources(internalName);
        Map<String, MappingData.SourceMapping> targets = new java.util.LinkedHashMap<>();
        List<String> missingTargets = new ArrayList<>();
        for (MappingData.SourceMapping src : sets) {
            MappingData.SourceClass sc = src.classes.get(internalName);
            if (sc == null) {
                continue;
            }
            targets.putIfAbsent(sc.mojang, src);
        }
        if (identity && (targets.isEmpty() || (targets.size() == 1 && targets.containsKey(internalName)))) {
            return ClassResolution.unchanged(internalName);
        }
        if (targets.size() > 1 || identity) {
            List<String> descriptions = new ArrayList<>();
            for (Map.Entry<String, MappingData.SourceMapping> e : targets.entrySet()) {
                descriptions.add(e.getValue().version + "->" + e.getKey());
            }
            return ClassResolution.failure(internalName, new RemapIssue(RemapIssue.AMBIGUOUS_MAPPING,
                    internalName, "", "",
                    "legacy class " + internalName + " maps to different targets across candidate source versions ("
                            + String.join(", ", descriptions) + "); establish the source version explicitly"));
        }
        for (MappingData.SourceMapping src : sets) {
            MappingData.SourceClass sc = src.classes.get(internalName);
            if (sc == null) {
                continue;
            }
            if (target.hasClass(sc.mojang)) {
                if (sets.stream().anyMatch(v -> !v.classes.containsKey(internalName))) {
                    return ClassResolution.failure(internalName, new RemapIssue(RemapIssue.AMBIGUOUS_MAPPING,
                            internalName, "", "", "incomplete class evidence across candidate source versions"));
                }
                return new ClassResolution(internalName, sc.mojang, true, src, null);
            }
            missingTargets.add(src.version + "->" + sc.mojang);
        }
        if (!missingTargets.isEmpty()) {
            return ClassResolution.failure(internalName, new RemapIssue(RemapIssue.MISSING_TARGET_CLASS,
                    internalName, "", "",
                    "legacy class " + internalName + " maps to " + String.join(", ", missingTargets)
                            + " but no mapped target class exists in the target index"));
        }
        if (isLegacyNamespace(internalName)) {
            return ClassResolution.failure(internalName, new RemapIssue(RemapIssue.UNKNOWN_LEGACY_CLASS,
                    internalName, "", "",
                    "class " + internalName + " is not present in the 26.1.2 target index and has no mapping entry"));
        }
        // Plugin-owned or unrelated class: leave untouched.
        return ClassResolution.unchanged(internalName);
    }

    /** Resolves an inner-class name by mapping its outer prefix, only if the target inner class exists. */
    String mapInnerFallback(String internalName) {
        if (internalName == null || target.hasClass(internalName)) {
            return null;
        }
        int dollar = internalName.lastIndexOf('$');
        while (dollar > 0) {
            String outer = internalName.substring(0, dollar);
            String suffix = internalName.substring(dollar);
            ClassResolution outerRes = resolveClass(outer);
            if (outerRes.issue == null && outerRes.legacyMapped) {
                String candidate = outerRes.mapped + suffix;
                if (target.hasClass(candidate)) {
                    return candidate;
                }
            }
            dollar = internalName.lastIndexOf('$', dollar - 1);
        }
        return null;
    }

    // ------------------------------------------------------------------ descriptor mapping

    DescResult remapDescriptor(String desc) {
        if (desc == null) {
            return DescResult.fail(new RemapIssue(RemapIssue.INVALID_CLASS, "", "", "",
                    "Null descriptor passed for remapping"));
        }
        try {
            Type type = Type.getType(desc);
            return mapType(type);
        } catch (RuntimeException e) {
            return DescResult.fail(new RemapIssue(RemapIssue.INVALID_CLASS, "", "", desc,
                    "Invalid descriptor '" + desc + "': " + e.getMessage()));
        }
    }

    private DescResult mapType(Type type) {
        switch (type.getSort()) {
            case Type.METHOD: {
                StringBuilder sb = new StringBuilder("(");
                for (Type arg : type.getArgumentTypes()) {
                    DescResult r = mapType(arg);
                    if (!r.ok()) {
                        return r;
                    }
                    sb.append(r.mapped);
                }
                sb.append(')');
                DescResult ret = mapType(type.getReturnType());
                if (!ret.ok()) {
                    return ret;
                }
                sb.append(ret.mapped);
                return DescResult.ok(sb.toString());
            }
            case Type.ARRAY: {
                DescResult elem = mapType(type.getElementType());
                if (!elem.ok()) {
                    return elem;
                }
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < type.getDimensions(); i++) {
                    sb.append('[');
                }
                sb.append(elem.mapped);
                return DescResult.ok(sb.toString());
            }
            case Type.OBJECT: {
                ClassResolution cr = resolveClass(type.getInternalName());
                if (cr.issue != null) {
                    return DescResult.fail(cr.issue);
                }
                return DescResult.ok("L" + cr.mapped + ";");
            }
            default:
                return DescResult.ok(type.getDescriptor());
        }
    }

    // ------------------------------------------------------------------ member resolution

    MemberResolution resolveMember(String owner, String name, String desc, boolean method) {
        if (owner == null || name == null || desc == null) {
            return MemberResolution.failure(new RemapIssue(RemapIssue.INVALID_CLASS, owner == null ? "" : owner,
                    name == null ? "" : name, desc == null ? "" : desc, "Null member reference"));
        }
        if (isImmutableNamespace(owner)) {
            return MemberResolution.success(owner, name, desc);
        }
        if (method && "<clinit>".equals(name)) {
            return MemberResolution.success(owner, name, desc);
        }
        ClassResolution cr = resolveClass(owner);
        if (cr.issue != null) {
            return MemberResolution.failure(cr.issue);
        }
        boolean constructor = method && "<init>".equals(name);
        if (constructor) {
            return resolveConstructor(owner, name, desc, cr);
        }
        if (!cr.legacyMapped) {
            if (!target.hasClass(owner)) {
                // Plugin-owned or unrelated class: keep member name, ASM maps the descriptor types.
                return MemberResolution.success(owner, name, desc);
            }
        }
        return resolveLegacyMember(owner, name, desc, method, cr);
    }

    private MemberResolution resolveConstructor(String owner, String name, String desc, ClassResolution cr) {
        DescResult dr = remapDescriptor(desc);
        if (!dr.ok()) {
            return MemberResolution.failure(dr.issue);
        }
        String mappedDesc = dr.mapped;
        if (!cr.legacyMapped) {
            if (!target.hasClass(owner)) {
                return MemberResolution.success(owner, name, desc);
            }
            if (target.hasMethod(owner, "<init>", mappedDesc)) {
                return MemberResolution.success(owner, name, mappedDesc);
            }
            return MemberResolution.failure(new RemapIssue(RemapIssue.MISSING_TARGET_MEMBER, owner, name, desc,
                    "constructor " + owner + ".<init>" + mappedDesc
                            + " is absent from the 26.1.2 target index"));
        }
        for (MappingData.SourceMapping src : candidateSources(owner)) {
            MappingData.SourceClass sc = src.classes.get(owner);
            // Keep the target owner consistent with map(String)/resolveClass: only use source sets
            // that map this legacy name to the same target class that the owner itself maps to.
            if (sc == null || !sc.mojang.equals(cr.mapped) || !target.hasClass(sc.mojang)) {
                continue;
            }
            if (target.hasMethod(sc.mojang, "<init>", mappedDesc)) {
                return MemberResolution.success(sc.mojang, name, mappedDesc);
            }
        }
        return MemberResolution.failure(new RemapIssue(RemapIssue.MISSING_TARGET_MEMBER, owner, name, desc,
                "legacy constructor " + owner + ".<init>" + desc + " maps to <init>" + mappedDesc
                        + " but the target class exposes no such constructor in 26.1.2"));
    }

    private MemberResolution resolveLegacyMember(String owner, String name, String desc, boolean method,
            ClassResolution cr) {
        DescResult dr = remapDescriptor(desc);
        if (!dr.ok()) return MemberResolution.failure(dr.issue);
        boolean identity = target.hasMember(cr.mapped, name, dr.mapped, method);
        Map<String, Set<String>> evidence = new LinkedHashMap<>();
        Set<String> names = new HashSet<>();
        boolean incomplete = false;
        boolean invalidDescriptor = false;
        for (MappingData.SourceMapping src : candidateSources(owner)) {
            Set<MappingData.MemberTarget> matches = findMemberMappings(src, owner, name, desc, method);
            if (matches.isEmpty()) {
                incomplete = true;
                continue;
            }
            for (MappingData.MemberTarget mt : matches) {
                evidence.computeIfAbsent(src.version, k -> new java.util.TreeSet<>()).add(mt.name() + mt.desc());
                names.add(mt.name());
                invalidDescriptor |= !mt.desc().equals(dr.mapped);
            }
        }
        // Never discard a competing source just because its proposed target is absent.
        boolean rename = names.stream().anyMatch(n -> !n.equals(name));
        if (names.size() > 1 || invalidDescriptor || (rename && (incomplete || identity))) {
            return MemberResolution.failure(new RemapIssue(RemapIssue.AMBIGUOUS_MAPPING, owner, name, desc,
                    "inconsistent source evidence " + evidence + ", incomplete=" + incomplete + ", identity=" + identity));
        }
        String mapped = names.isEmpty() ? name : names.iterator().next();
        if (identity || target.hasMember(cr.mapped, mapped, dr.mapped, method)) {
            return MemberResolution.success(cr.mapped, mapped, dr.mapped);
        }
        return MemberResolution.failure(new RemapIssue(names.isEmpty() ? RemapIssue.UNKNOWN_LEGACY_MEMBER
                : RemapIssue.MISSING_TARGET_MEMBER, owner, name, desc,
                "no matching target for " + cr.mapped + "." + mapped + dr.mapped + " from " + evidence));
    }

    // A declaration shadows its ancestors. Independent branches must agree.
    private Set<MappingData.MemberTarget> findMemberMappings(MappingData.SourceMapping src, String owner,
            String name, String desc, boolean method) {
        if (!src.classes.containsKey(owner) && !src.hierarchy.containsKey(owner)) return Set.of();
        String key = MappingData.memberKey(name, desc);
        ArrayDeque<String> work = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        Set<MappingData.MemberTarget> matches = new HashSet<>();
        work.push(owner);
        while (!work.isEmpty()) {
            String current = work.pop();
            if (!seen.add(current)) continue;
            MappingData.SourceClass sc = src.classes.get(current);
            if (sc != null) {
                MappingData.MemberTarget mt = (method ? sc.methods : sc.fields).get(key);
                if (mt != null) {
                    matches.add(mt);
                    continue;
                }
            }
            String[] parents = src.hierarchy.get(current);
            if (parents != null) for (String parent : parents) {
                if (parent != null && !parent.isEmpty()) work.push(parent);
            }
        }
        return matches;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("MappingResolver[targetClasses=").append(target.classes.size());
        for (MappingData.SourceMapping s : data.allSources()) {
            sb.append(", ").append(s.version).append("=").append(s.classes.size());
        }
        return sb.append(']').toString();
    }

    MappingData data() {
        return data;
    }
}
