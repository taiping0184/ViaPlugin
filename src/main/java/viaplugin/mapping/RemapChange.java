package viaplugin.mapping;

/**
 * One class or member reference changed while remapping a plugin class.
 *
 * <p>{@code kind} is {@code "CLASS"} for internal class name changes (including types inside
 * descriptors, signatures and annotations) or {@code "METHOD"} / {@code "FIELD"} for member reference
 * changes. REFLECTION_CLASS, REFLECTION_METHOD and REFLECTION_FIELD represent validated string
 * rewrites. The original descriptor may omit return/field type for a Class lookup.
 * For class changes {@code fromOwner} / {@code toOwner} hold the old and new internal names
 * and the remaining fields are empty.</p>
 */
public record RemapChange(String kind, String fromOwner, String fromName, String fromDesc, String toOwner,
        String toName, String toDesc) {
    public RemapChange {
        kind = kind == null ? "" : kind;
        fromOwner = fromOwner == null ? "" : fromOwner;
        fromName = fromName == null ? "" : fromName;
        fromDesc = fromDesc == null ? "" : fromDesc;
        toOwner = toOwner == null ? "" : toOwner;
        toName = toName == null ? "" : toName;
        toDesc = toDesc == null ? "" : toDesc;
    }
}
