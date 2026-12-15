package viaplugin.scan;

/**
 * Classification of a scanner finding.
 *
 * <p>Every finding is placed in exactly one category. The categories are deliberately
 * distinct: {@link #AUTO_TRANSFORMABLE} is only used when a concrete transformation
 * (the mapping engine or ViaReflection's static class-name remap) is known to handle the
 * reference; "we did not see a problem" is not a category and is represented by the
 * absence of findings together with the report's {@code NO_KNOWN_ISSUE_DETECTED}
 * status, which is explicitly not a compatibility guarantee.</p>
 */
public enum FindingCategory {
    /** The plugin cannot work on the target server as-is (missing API, too-new class file, ...). */
    CONFIRMED_INCOMPATIBLE,
    /** ViaPlugin has a concrete, bounded automatic transformation for this finding. */
    AUTO_TRANSFORMABLE,
    /** A human-authored local patch is required; automatic transformation is not claimed. */
    NEEDS_DEDICATED_PATCH,
    /** Dynamic or version-conditioned behavior that must be reviewed manually. */
    POTENTIAL_RISK,
    /** The scanner could not determine the situation (malformed input, failed probe, ...). */
    UNKNOWN,
    /** Unsafe input or an unrecoverable condition (zip traversal, zip bomb limits, ...). */
    UNSAFE_UNFIXABLE
}
