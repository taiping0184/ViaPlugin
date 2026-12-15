package viaplugin.patch;

import java.util.List;

/**
 * A conflict between two or more enabled patches that target the same source symbol
 * with the same priority. Higher-priority patches are considered to win and are not
 * reported as conflicts here; equal-priority overlaps always are.
 *
 * @param source   compact source symbol, e.g. {@code method a/B#foo()V} or {@code class a/B}
 * @param kind     rule kind ({@code class}/{@code method}/{@code field})
 * @param owner    source owner internal name
 * @param name     source member name (empty for class rules)
 * @param desc     source descriptor (empty for class rules or wildcard rules)
 * @param priority priority shared by the conflicting rules
 * @param patchIds ids of the conflicting enabled patches (sorted, unique)
 * @param targets  target summary per conflicting rule, formatted {@code patchId => target}
 * @param contradictory whether the conflicting rules have different targets
 * @param message  human-readable description
 */
public record PatchConflict(
        String source,
        String kind,
        String owner,
        String name,
        String desc,
        int priority,
        List<String> patchIds,
        List<String> targets,
        boolean contradictory,
        String message) {

    public PatchConflict {
        source = source == null ? "" : source;
        kind = kind == null ? "" : kind;
        owner = owner == null ? "" : owner;
        name = name == null ? "" : name;
        desc = desc == null ? "" : desc;
        patchIds = patchIds == null ? List.of() : List.copyOf(patchIds);
        targets = targets == null ? List.of() : List.copyOf(targets);
        message = message == null ? "" : message;
    }
}
