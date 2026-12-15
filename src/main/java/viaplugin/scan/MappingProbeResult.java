package viaplugin.scan;

/**
 * Result of asking the optional mapping engine to transform a single class.
 *
 * @param status outcome of the remap probe
 * @param detail human-readable detail (issues/changes summary or failure reason), never null
 */
public record MappingProbeResult(Status status, String detail) {
    /** Outcome mirrored from the mapping engine's {@code RemapResult.Status}. */
    public enum Status {
        /** No mapping engine (or no class-name mapper) is available in this runtime. */
        NOT_AVAILABLE,
        /** The mapping engine returned the class unchanged. */
        UNCHANGED,
        /** The mapping engine transformed the class into target 26.1.2 names. */
        TRANSFORMED,
        /** The mapping engine declined to transform the class. */
        UNSUPPORTED
    }

    public MappingProbeResult {
        status = status == null ? Status.NOT_AVAILABLE : status;
        detail = detail == null ? "" : detail;
    }

    public static MappingProbeResult notAvailable(String detail) {
        return new MappingProbeResult(Status.NOT_AVAILABLE, detail);
    }

    public static MappingProbeResult unchanged(String detail) {
        return new MappingProbeResult(Status.UNCHANGED, detail);
    }

    public static MappingProbeResult transformed(String detail) {
        return new MappingProbeResult(Status.TRANSFORMED, detail);
    }

    public static MappingProbeResult unsupported(String detail) {
        return new MappingProbeResult(Status.UNSUPPORTED, detail);
    }
}
