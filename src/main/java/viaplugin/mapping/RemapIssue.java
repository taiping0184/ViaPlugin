package viaplugin.mapping;

/**
 * A single reason why a class could not be remapped safely.
 *
 * <p>Issue kinds distinguish <em>missing mapped targets</em> from <em>unknown legacy references</em>:</p>
 * <ul>
 *   <li>{@link #MISSING_TARGET_CLASS}: a source mapping maps a legacy class to a target class that is
 *       absent from the bundled 26.1.2 target index.</li>
 *   <li>{@link #MISSING_TARGET_MEMBER}: a source mapping resolves a member (or a mapped legacy class's
 *       constructor) to a target member that is absent from the target class hierarchy.</li>
 *   <li>{@link #UNKNOWN_LEGACY_CLASS}: a class in a server namespace (for example
 *       {@code net/minecraft/...} or {@code org/bukkit/...}) is neither in the target index nor
 *       resolvable through any source mapping.</li>
 *   <li>{@link #UNKNOWN_LEGACY_MEMBER}: the owner class is known, but the referenced member is absent
 *       from the target hierarchy and no legacy mapping entry resolves it.</li>
 *   <li>{@link #INVALID_CLASS}: the input bytes could not be parsed/remapped as a class file.</li>
 * </ul>
 *
 * <p>For class-level issues {@code owner} is the referenced internal class name and {@code name} /
 * {@code descriptor} are empty. For member issues {@code owner}, {@code name} and {@code descriptor}
 * describe the referenced symbol as it appears in the input class.</p>
 */
public record RemapIssue(String kind, String owner, String name, String descriptor, String message) {
    public static final String MISSING_TARGET_CLASS = "MISSING_TARGET_CLASS";
    public static final String MISSING_TARGET_MEMBER = "MISSING_TARGET_MEMBER";
    public static final String UNKNOWN_LEGACY_CLASS = "UNKNOWN_LEGACY_CLASS";
    public static final String UNKNOWN_LEGACY_MEMBER = "UNKNOWN_LEGACY_MEMBER";
    public static final String UNSUPPORTED_REFLECTION = "UNSUPPORTED_REFLECTION";
    /** Candidate source mappings disagree and no per-class/plugin source version was established. */
    public static final String AMBIGUOUS_MAPPING = "AMBIGUOUS_MAPPING";
    public static final String INVALID_CLASS = "INVALID_CLASS";

    public RemapIssue {
        kind = kind == null ? "" : kind;
        owner = owner == null ? "" : owner;
        name = name == null ? "" : name;
        descriptor = descriptor == null ? "" : descriptor;
        message = message == null ? "" : message;
    }
}
