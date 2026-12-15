package viaplugin.viadev;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Symbol-level diff between two real Paper signature indexes (for example 26.1.2 -> 26.3).
 * Classifications use only observed package names and symbol presence; replacement suggestions
 * are evidence-based heuristics (same simple name, same method/field name in the target class)
 * and are never presented as semantic equivalence guarantees.
 */
public final class VersionDiff {
    public record SymbolChange(String changeType, String category, String className, String memberName,
                               String oldDescriptor, String newDescriptor) {
        public String key() {
            return changeType + "|" + className + "|" + memberName + "|" + oldDescriptor + "|" + newDescriptor;
        }
    }

    public record Suggestion(String owner, String name, String descriptor, String confidence, String evidence) {
    }

    public static final class Result {
        public final SignatureIndex source;
        public final SignatureIndex target;
        public final List<SymbolChange> changes;
        public final List<String> removedClasses;
        public final List<String> addedClasses;
        public final int addedMethods;
        public final int removedMethods;
        public final int addedFields;
        public final int removedFields;
        public final Map<String, Integer> countsByType;
        public final Map<String, Integer> countsByCategory;
        public final Map<String, SymbolChange> removedClassByClass;
        public final Map<String, List<SymbolChange>> methodChangesByKey;
        public final Map<String, List<SymbolChange>> fieldChangesByKey;
        private final Map<String, Suggestion> suggestionCache = new LinkedHashMap<>();

        Result(SignatureIndex source, SignatureIndex target, List<SymbolChange> changes, List<String> removedClasses,
               List<String> addedClasses, int addedMethods, int removedMethods, int addedFields, int removedFields) {
            this.source = source;
            this.target = target;
            this.changes = changes;
            this.removedClasses = removedClasses;
            this.addedClasses = addedClasses;
            this.addedMethods = addedMethods;
            this.removedMethods = removedMethods;
            this.addedFields = addedFields;
            this.removedFields = removedFields;
            this.countsByType = new TreeMap<>();
            this.countsByCategory = new TreeMap<>();
            for (SymbolChange c : changes) {
                countsByType.merge(c.changeType(), 1, Integer::sum);
                countsByCategory.merge(c.category(), 1, Integer::sum);
            }
            this.removedClassByClass = new LinkedHashMap<>();
            this.methodChangesByKey = new LinkedHashMap<>();
            this.fieldChangesByKey = new LinkedHashMap<>();
            for (SymbolChange c : changes) {
                switch (c.changeType()) {
                    case "REMOVED_CLASS" -> removedClassByClass.put(c.className(), c);
                    case "METHOD_REMOVED", "METHOD_SIGNATURE_CHANGED" ->
                            methodChangesByKey.computeIfAbsent(c.className() + "#" + c.memberName() + c.oldDescriptor(), k -> new ArrayList<>()).add(c);
                    case "FIELD_REMOVED", "FIELD_TYPE_CHANGED" ->
                            fieldChangesByKey.computeIfAbsent(c.className() + "#" + c.memberName() + ":" + c.oldDescriptor(), k -> new ArrayList<>()).add(c);
                    default -> {
                        // hierarchy changes are reported in the diff but are not directly matched to member references
                    }
                }
            }
        }
    }

    private VersionDiff() {
    }

    public static Result compute(SignatureIndex source, SignatureIndex target) {
        List<String> removedClasses = new ArrayList<>();
        List<String> addedClasses = new ArrayList<>();
        List<SymbolChange> changes = new ArrayList<>();
        int removedMethods = 0;
        int removedFields = 0;
        int addedMethods = 0;
        int addedFields = 0;

        List<String> sourceNames = new ArrayList<>(source.classes().keySet());
        sourceNames.sort(Comparator.naturalOrder());
        for (String name : sourceNames) {
            SignatureIndex.ClassInfo sc = source.classes().get(name);
            SignatureIndex.ClassInfo tc = target.classes().get(name);
            if (tc == null) {
                removedClasses.add(name);
                changes.add(new SymbolChange("REMOVED_CLASS", category(name), name, "<class>", "", ""));
                continue;
            }
            // Hierarchy drift.
            String oldHierarchy = sc.superName + "|" + String.join(",", sc.interfaces);
            String newHierarchy = tc.superName + "|" + String.join(",", tc.interfaces);
            if (!oldHierarchy.equals(newHierarchy)) {
                changes.add(new SymbolChange("CLASS_HIERARCHY_CHANGED", category(name), name, "<type>",
                        oldHierarchy, newHierarchy));
            }
            // Methods grouped by name so a descriptor change can be distinguished from an overload-only addition.
            Map<String, List<SignatureIndex.MethodSig>> srcByName = groupMethods(sc);
            Map<String, List<SignatureIndex.MethodSig>> tgtByName = groupMethods(tc);
            for (String mn : new TreeMap<>(srcByName).keySet()) {
                for (SignatureIndex.MethodSig ms : srcByName.get(mn)) {
                    if (tc.methods.containsKey(ms.key())) {
                        continue;
                    }
                    removedMethods++;
                    List<SignatureIndex.MethodSig> alternatives = tgtByName.getOrDefault(mn, List.of());
                    if (!alternatives.isEmpty()) {
                        String newDesc = String.join("|", alternatives.stream().map(SignatureIndex.MethodSig::descriptor).toList());
                        changes.add(new SymbolChange("METHOD_SIGNATURE_CHANGED", category(name), name, mn,
                                ms.descriptor(), newDesc));
                    } else {
                        changes.add(new SymbolChange("METHOD_REMOVED", category(name), name, mn, ms.descriptor(), ""));
                    }
                }
            }
            for (SignatureIndex.MethodSig ms : tc.methods.values()) {
                if (!sc.methods.containsKey(ms.key())) {
                    addedMethods++;
                }
            }
            // Fields grouped by name.
            for (SignatureIndex.FieldSig fs : sc.fields.values()) {
                if (tc.fields.containsKey(fs.key())) {
                    continue;
                }
                removedFields++;
                SignatureIndex.FieldSig sameName = tc.fields.values().stream()
                        .filter(f -> f.name().equals(fs.name())).findFirst().orElse(null);
                if (sameName != null) {
                    changes.add(new SymbolChange("FIELD_TYPE_CHANGED", category(name), name, fs.name(),
                            fs.descriptor(), sameName.descriptor()));
                } else {
                    changes.add(new SymbolChange("FIELD_REMOVED", category(name), name, fs.name(), fs.descriptor(), ""));
                }
            }
            for (SignatureIndex.FieldSig fs : tc.fields.values()) {
                if (!sc.fields.containsKey(fs.key())) {
                    addedFields++;
                }
            }
        }
        for (String name : target.classes().keySet()) {
            if (!source.classes().containsKey(name)) {
                addedClasses.add(name);
            }
        }
        addedClasses.sort(Comparator.naturalOrder());
        changes.sort(Comparator.comparing(SymbolChange::className)
                .thenComparing(SymbolChange::memberName)
                .thenComparing(SymbolChange::changeType)
                .thenComparing(SymbolChange::oldDescriptor));
        return new Result(source, target, changes, removedClasses, addedClasses, addedMethods, removedMethods,
                addedFields, removedFields);
    }

    private static Map<String, List<SignatureIndex.MethodSig>> groupMethods(SignatureIndex.ClassInfo info) {
        Map<String, List<SignatureIndex.MethodSig>> map = new LinkedHashMap<>();
        for (SignatureIndex.MethodSig sig : info.methods.values()) {
            map.computeIfAbsent(sig.name(), k -> new ArrayList<>()).add(sig);
        }
        return map;
    }

    public static String category(String className) {
        if (className.startsWith("org.bukkit.craftbukkit.")) {
            return "CRAFTBUKKIT";
        }
        if (className.startsWith("net.minecraft.")) {
            return "NMS";
        }
        if (className.startsWith("org.bukkit.") || className.startsWith("io.papermc.paper.")
                || className.startsWith("com.destroystokyo.paper.") || className.startsWith("net.kyori.")
                || className.startsWith("org.spigotmc.") || className.startsWith("net.md_5.")) {
            return "API";
        }
        return "OTHER";
    }

    public static String simpleName(String className) {
        int i = className.lastIndexOf('.');
        return i < 0 ? className : className.substring(i + 1);
    }

    /** Evidence-based suggestion for a change. Null means no replacement candidate was found. */
    public static Suggestion suggest(Result result, SymbolChange change) {
        return result.suggestionCache.computeIfAbsent(change.key(), k -> computeSuggestion(result, change));
    }

    private static Suggestion computeSuggestion(Result result, SymbolChange change) {
        switch (change.changeType()) {
            case "REMOVED_CLASS" -> {
                String simple = simpleName(change.className());
                List<String> candidates = result.target.classes().values().stream()
                        .filter(c -> c.simpleName().equals(simple))
                        .map(c -> c.name).toList();
                if (candidates.size() == 1) {
                    return new Suggestion(candidates.get(0), null, null, "MEDIUM",
                            "unique target class with the same simple name: " + candidates.get(0));
                }
                if (candidates.size() > 1) {
                    return new Suggestion(null, null, null, "REVIEW",
                            "multiple target classes share the simple name '" + simple + "': " + candidates);
                }
                return null;
            }
            case "METHOD_REMOVED", "METHOD_SIGNATURE_CHANGED" -> {
                SignatureIndex.ClassInfo tc = result.target.classes().get(change.className());
                if (tc == null) {
                    return null;
                }
                List<SignatureIndex.MethodSig> candidates = tc.methods.values().stream()
                        .filter(m -> m.name().equals(change.memberName())).toList();
                if (candidates.size() == 1) {
                    SignatureIndex.MethodSig m = candidates.get(0);
                    return new Suggestion(tc.name, m.name(), m.descriptor(), "MEDIUM",
                            "same method name in target class " + tc.name + " has descriptor " + m.descriptor());
                }
                if (candidates.size() > 1) {
                    return new Suggestion(tc.name, change.memberName(), null, "REVIEW",
                            "multiple target overloads share the method name: " + candidates.stream().map(SignatureIndex.MethodSig::descriptor).toList());
                }
                return null;
            }
            case "FIELD_REMOVED", "FIELD_TYPE_CHANGED" -> {
                SignatureIndex.ClassInfo tc = result.target.classes().get(change.className());
                if (tc == null) {
                    return null;
                }
                List<SignatureIndex.FieldSig> candidates = tc.fields.values().stream()
                        .filter(f -> f.name().equals(change.memberName())).toList();
                if (candidates.size() == 1) {
                    SignatureIndex.FieldSig f = candidates.get(0);
                    return new Suggestion(tc.name, f.name(), f.descriptor(), "MEDIUM",
                            "same field name in target class " + tc.name + " has descriptor " + f.descriptor());
                }
                if (candidates.size() > 1) {
                    return new Suggestion(tc.name, change.memberName(), null, "REVIEW",
                            "multiple target fields share the field name: " + candidates.stream().map(SignatureIndex.FieldSig::descriptor).toList());
                }
                return null;
            }
            default -> {
                return null;
            }
        }
    }

    /** Preferred category ordering for deterministic reports. */
    public static List<String> orderedCategories() {
        return List.of("API", "NMS", "CRAFTBUKKIT", "OTHER");
    }
}
