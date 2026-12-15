package viaplugin.mapping;

import java.util.List;

/**
 * Result of remapping one class.
 *
 * <p>Remapping is all-or-nothing per class: {@link Status#UNCHANGED} and {@link Status#UNSUPPORTED}
 * return the original input bytes, while {@link Status#UNSUPPORTED} carries one or more
 * {@link RemapIssue}s and never returns partially transformed bytes.</p>
 */
public final class RemapResult {
    public enum Status {
        /** No reference needed changing (including already-remapped input). */
        UNCHANGED,
        /** At least one reference was safely remapped; bytes() holds the transformed class. */
        TRANSFORMED,
        /** A legacy reference could not be resolved/verified; bytes() is the original input. */
        UNSUPPORTED
    }

    private final Status status;
    private final int reflectionRewrites;
    private final byte[] bytes;
    private final List<RemapIssue> issues;
    private final List<RemapChange> changes;

    private RemapResult(Status status, byte[] bytes, List<RemapIssue> issues, List<RemapChange> changes,
            int reflectionRewrites) {
        this.reflectionRewrites = reflectionRewrites;
        this.status = status;
        this.bytes = bytes;
        this.issues = List.copyOf(issues);
        this.changes = List.copyOf(changes);
    }

    static RemapResult unchanged(byte[] original) {
        return new RemapResult(Status.UNCHANGED, original, List.of(), List.of(), 0);
    }

    static RemapResult transformed(byte[] transformed, List<RemapChange> changes, int reflectionRewrites) {
        return new RemapResult(Status.TRANSFORMED, transformed, List.of(), changes, reflectionRewrites);
    }

    static RemapResult unsupported(byte[] original, List<RemapIssue> issues) {
        return new RemapResult(Status.UNSUPPORTED, original, issues, List.of(), 0);
    }

    public Status status() {
        return status;
    }

    /** Original input bytes for UNCHANGED/UNSUPPORTED, transformed bytes for TRANSFORMED. */
    public byte[] bytes() {
        return bytes;
    }

    /** Non-empty for UNSUPPORTED; empty for UNCHANGED and TRANSFORMED. */
    public List<RemapIssue> issues() {
        return issues;
    }

    /** Deduplicated references changed; empty for UNCHANGED and UNSUPPORTED. */
    public List<RemapChange> changes() {
        return changes;
    }

    /** Number of string instructions rewritten, including repeated uses of the same symbol. */
    public int reflectionChanges() {
        return reflectionRewrites;
    }

    @Override
    public String toString() {
        return "RemapResult[status=" + status + ", bytes=" + (bytes == null ? 0 : bytes.length)
                + ", issues=" + issues.size() + ", changes=" + changes.size() + "]";
    }
}
