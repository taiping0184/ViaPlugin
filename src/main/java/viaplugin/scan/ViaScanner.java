package viaplugin.scan;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Static scanner for Paper/Spigot plugin JARs.
 *
 * <p>The scanner never loads plugin classes, never executes plugin code, and never
 * extracts or modifies the plugin JAR. It inspects the ZIP central directory and class
 * files with ASM, parses {@code plugin.yml}/{@code paper-plugin.yml} with SnakeYAML's
 * {@link org.yaml.snakeyaml.constructor.SafeConstructor}, and applies strict size,
 * entry-count, compression-ratio, and nesting limits.</p>
 *
 * <p>Thread-safety: a {@code ViaScanner} instance is immutable and may be shared; each
 * {@link #scan(Path)} call uses its own session.</p>
 */
public final class ViaScanner {
    private final ScanLimits limits;
    private final MappingProbe mappingProbe;
    private final TargetClassIndex targetIndex;

    /**
     * Create a scanner with default limits, the default target server class index
     * (project-relative {@code .cache/paper-bootstrap-26.1.2/versions/26.1.2/paper-26.1.2.jar}
     * or the {@code viaplugin.scan.targetJar} system property, if present), and the
     * reflection-based mapping probe.
     */
    public ViaScanner() {
        this(ScanLimits.defaults());
    }

    /** Create a scanner with custom scan limits and the default mapping probe / target index. */
    public ViaScanner(ScanLimits limits) {
        this(limits, TargetClassIndex.defaultTargetJar(), new ReflectionMappingProbe());
    }

    /**
     * Create a scanner with explicit dependencies.
     *
     * @param limits         safety limits; must not be null
     * @param targetServerJar optional target Paper jar used only as a read-only class-name
     *                        index; {@code null} disables index-based checks
     * @param mappingProbe   optional mapping probe; {@code null} behaves as unavailable
     */
    public ViaScanner(ScanLimits limits, Path targetServerJar, MappingProbe mappingProbe) {
        this.limits = Objects.requireNonNull(limits, "limits");
        this.targetIndex = targetServerJar == null ? null : TargetClassIndex.load(targetServerJar);
        this.mappingProbe = mappingProbe == null ? MappingProbe.unavailable() : mappingProbe;
    }

    /**
     * Scan a plugin JAR statically.
     *
     * <p>This method does not throw for missing, unreadable, malformed, or malicious
     * input: such conditions are recorded as findings and reflected in
     * {@link ScanReport#compatibilityStatus} / {@link ScanReport#complete}. A report is
     * always returned. Findings never assert that a plugin is "compatible"; absence of
     * findings yields {@code NO_KNOWN_ISSUE_DETECTED}, which is explicitly not a proof.</p>
     *
     * @param pluginJar path to the plugin JAR; may be null (recorded as a finding)
     * @return immutable scan report
     */
    public ScanReport scan(Path pluginJar) {
        return new ScanSession(limits, mappingProbe, targetIndex, pluginJar).run();
    }

    /** Limits used by this scanner. */
    public ScanLimits limits() {
        return limits;
    }

    /** Target server jar path if an index was supplied, otherwise {@code null}. */
    public Path targetServerJar() {
        return targetIndex == null ? null : targetIndex.jarPath();
    }

    /** Whether the target server class index is available for this scanner. */
    public boolean hasTargetServerIndex() {
        return targetIndex != null && targetIndex.available();
    }
}
