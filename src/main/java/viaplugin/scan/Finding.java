package viaplugin.scan;

import java.util.Objects;

/**
 * One immutable scanner finding.
 *
 * @param kind     stable machine-readable identifier, e.g. {@code api.missing} or {@code reflection.member-lookup}
 * @param category exactly one classification category
 * @param severity severity of the finding
 * @param detail   human-readable explanation
 * @param location location of the finding: {@code some.pkg.Class#member} or {@code nested.jar!/path/Class#member}
 * @param className dotted class name the finding belongs to, or {@code null} for jar-level findings
 * @param member   member name ({@code name+desc} or field name) if the finding is member-local, otherwise {@code null}
 * @param evidence concrete evidence (constant string, call, referenced class names, ...), never fabricated
 */
public record Finding(
        String kind,
        FindingCategory category,
        Severity severity,
        String detail,
        String location,
        String className,
        String member,
        String evidence) {

    public Finding {
        kind = Objects.requireNonNull(kind, "kind");
        category = Objects.requireNonNull(category, "category");
        severity = Objects.requireNonNull(severity, "severity");
        detail = detail == null ? "" : detail;
        location = location == null ? "" : location;
        evidence = evidence == null ? "" : evidence;
    }

    /** One-line human-readable representation used by {@link ScanReport#summary()}. */
    public String toDisplayString() {
        StringBuilder sb = new StringBuilder();
        sb.append('[').append(category).append('/').append(severity).append("] ").append(kind);
        if (!location.isEmpty()) {
            sb.append(" @ ").append(location);
        }
        sb.append(": ").append(detail);
        if (!evidence.isEmpty()) {
            sb.append(" (evidence: ").append(evidence).append(')');
        }
        return sb.toString();
    }
}
