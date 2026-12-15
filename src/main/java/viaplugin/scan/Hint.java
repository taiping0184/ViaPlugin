package viaplugin.scan;

/**
 * A located hint discovered in bytecode.
 *
 * @param kind     hint kind, e.g. {@code class-load-remappable}, {@code reflection-member}, {@code version-string}
 * @param target   the target symbol or string (call name, class name, version literal, ...)
 * @param location {@code Class#member} location of the hint
 * @param evidence concrete evidence text
 */
public record Hint(String kind, String target, String location, String evidence) {
    public Hint {
        kind = kind == null ? "" : kind;
        target = target == null ? "" : target;
        location = location == null ? "" : location;
        evidence = evidence == null ? "" : evidence;
    }
}
