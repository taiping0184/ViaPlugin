package viaplugin.patch;

/**
 * One declarative remapping rule from a local patch file.
 *
 * <p>Names are JVM internal names (slash-separated, e.g.
 * {@code org/bukkit/craftbukkit/v1_21_R5/CraftServer}); descriptors are JVM descriptors
 * ({@code ()V}, {@code (Lorg/bukkit/World;)Lorg/bukkit/entity/Player;}, ...).</p>
 *
 * <p>Rule semantics:</p>
 * <ul>
 *   <li>{@code class}: {@code owner -> to} (required). {@code name}, {@code desc},
 *       {@code toOwner}, {@code toName}, {@code toDesc} must be absent.</li>
 *   <li>{@code method}/{@code field}: source symbol is {@code owner#name} with optional
 *       {@code desc} (empty desc is a wildcard for matching). Target owner is
 *       {@code toOwner} if present, else {@code to} if present, else the source owner;
 *       target name is {@code toName} if present, else the source name; target descriptor
 *       is {@code toDesc} if present, else the source desc. At least one of
 *       {@code to}, {@code toOwner}, {@code toName}, {@code toDesc} must be present.
 *       When both {@code to} and {@code toOwner} are present they must be equal.</li>
 * </ul>
 *
 * @param kind    {@code class}, {@code method}, or {@code field}
 * @param owner   source owner internal class name
 * @param name    source member name (empty for class rules)
 * @param desc    source descriptor (empty for class rules or for a wildcard member descriptor)
 * @param to      target class internal name (class rules: required target; member rules: optional target-owner shorthand)
 * @param toOwner optional target owner internal class name for member rules
 * @param toName  optional target member name for member rules
 * @param toDesc  optional target descriptor for member rules
 */
public record PatchRule(
        String kind,
        String owner,
        String name,
        String desc,
        String to,
        String toOwner,
        String toName,
        String toDesc) {

    public static final String KIND_CLASS = "class";
    public static final String KIND_METHOD = "method";
    public static final String KIND_FIELD = "field";

    public PatchRule {
        kind = kind == null ? "" : kind;
        owner = owner == null ? "" : owner;
        name = name == null ? "" : name;
        desc = desc == null ? "" : desc;
        to = to == null ? "" : to;
        toOwner = toOwner == null ? "" : toOwner;
        toName = toName == null ? "" : toName;
        toDesc = toDesc == null ? "" : toDesc;
    }

    public boolean isClassRule() {
        return KIND_CLASS.equals(kind);
    }

    public boolean isMethodRule() {
        return KIND_METHOD.equals(kind);
    }

    public boolean isFieldRule() {
        return KIND_FIELD.equals(kind);
    }

    /** Whether the source descriptor is a wildcard (only possible for method/field rules). */
    public boolean hasWildcardDescriptor() {
        return !isClassRule() && desc.isEmpty();
    }

    /** Resolved target owner class name (internal form). */
    public String targetOwner() {
        if (isClassRule()) {
            return to;
        }
        if (!toOwner.isEmpty()) {
            return toOwner;
        }
        return !to.isEmpty() ? to : owner;
    }

    /** Resolved target member name; empty for class rules. */
    public String targetName() {
        if (isClassRule()) {
            return "";
        }
        return !toName.isEmpty() ? toName : name;
    }

    /** Resolved target descriptor; empty for class rules or when left as "same as matched source". */
    public String targetDesc() {
        if (isClassRule()) {
            return "";
        }
        return !toDesc.isEmpty() ? toDesc : desc;
    }

    /** Whether this rule would leave the symbol unchanged. */
    public boolean isNoOp() {
        if (isClassRule()) {
            return owner.equals(to);
        }
        return owner.equals(targetOwner()) && name.equals(targetName()) && desc.equals(targetDesc());
    }

    /** Compact source-symbol identifier used for conflict grouping and diagnostics. */
    public String sourceSummary() {
        if (isClassRule()) {
            return "class " + owner;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(kind).append(' ').append(owner).append('#').append(name);
        if (!desc.isEmpty()) {
            sb.append(desc);
        }
        return sb.toString();
    }

    /** Compact target-symbol identifier used in conflict diagnostics. */
    public String targetSummary() {
        if (isClassRule()) {
            return "class " + to;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(kind).append(' ').append(targetOwner()).append('#').append(targetName());
        if (!targetDesc().isEmpty()) {
            sb.append(targetDesc());
        }
        return sb.toString();
    }
}
