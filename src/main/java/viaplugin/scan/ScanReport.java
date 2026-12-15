package viaplugin.scan;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.util.List;
import java.util.Map;

/**
 * Immutable result of scanning one plugin JAR.
 *
 * <p>The report is Gson-friendly (public final fields, no cyclic references). Use
 * {@link #toJson()} for a JSON document and {@link #summary()} for a human-readable
 * text summary. A scan never claims compatibility: {@link #compatibilityStatus} is at
 * best {@code NO_KNOWN_ISSUE_DETECTED}, which means static inspection found nothing
 * known to be incompatible, not that the plugin was proven compatible or executed.</p>
 */
public final class ScanReport {
    public static final String REPORT_VERSION = "viaplugin-scan/1";
    public static final String STATUS_NOT_SCANNED = "NOT_SCANNED";
    public static final String STATUS_NO_KNOWN_ISSUE = "NO_KNOWN_ISSUE_DETECTED";
    public static final String STATUS_REVIEW_REQUIRED = "REVIEW_REQUIRED";
    public static final String STATUS_TRANSFORMATION_OR_PATCH_REQUIRED = "TRANSFORMATION_OR_PATCH_REQUIRED";
    public static final String STATUS_INCOMPATIBILITY_DETECTED = "INCOMPATIBILITY_DETECTED";

    public static final String DISCLAIMER =
            "Static inspection only; plugin code was never executed and the original JAR was never modified. "
                    + "NO_KNOWN_ISSUE_DETECTED means no known issue was detected, not that runtime compatibility is proven.";

    /** Report schema identifier. */
    public final String reportVersion = REPORT_VERSION;
    /** Absolute path of the scanned plugin JAR as provided. */
    public final String pluginJar;
    /** Lowercase SHA-256 of the plugin JAR, or {@code null} if the file could not be read. */
    public final String sha256;
    /** Size of the plugin JAR in bytes. */
    public final long sizeBytes;
    /** ISO-8601 instant of the scan. */
    public final String scannedAt;

    /** Metadata parsed from {@code plugin.yml} / {@code paper-plugin.yml}. */
    public final PluginMetadata metadata;
    /** Number of class files scanned at the top level of the plugin JAR. */
    public final int classCount;
    /** Number of class files scanned inside nested JARs. */
    public final int nestedClassCount;
    /** Total number of class files scanned (top-level plus nested). */
    public final int totalClassCount;
    /** Count of scanned class files per class-file major version (e.g. {@code "65": 3}). */
    public final Map<String, Integer> classMajorVersions;
    /** {@code true} if any scanned class was compiled for a Java release newer than Java 25 (major > 69). */
    public final boolean newerThanJava25;
    /** Embedded JARs found in the plugin (depth 1) and in those JARs (up to the configured depth). */
    public final List<NestedJarInfo> nestedJars;
    /** Collected reference and hint lists. */
    public final References references;
    /** All findings, in discovery order. */
    public final List<Finding> findings;
    /**
     * Derived overall status: {@code NOT_SCANNED}, {@code INCOMPATIBILITY_DETECTED},
     * {@code TRANSFORMATION_OR_PATCH_REQUIRED}, {@code REVIEW_REQUIRED}, or
     * {@code NO_KNOWN_ISSUE_DETECTED}. Never a compatibility proof.
     */
    public final String compatibilityStatus;
    /** Always present reminder that this is a static scan, not a compatibility proof. */
    public final String disclaimer = DISCLAIMER;
    /** {@code true} if every relevant entry was inspected without truncation or parse failure. */
    public final boolean complete;
    /** {@code true} if the plugin JAR was opened and at least its zip directory was processed. */
    public final boolean scanned;
    /** Description of the mapping probe used (available/unavailable/custom). */
    public final String mappingProbe;
    /** Description of the target server class index used, or {@code unavailable}. */
    public final String targetServerIndex;

    public ScanReport(
            String pluginJar,
            String sha256,
            long sizeBytes,
            String scannedAt,
            PluginMetadata metadata,
            int classCount,
            int nestedClassCount,
            Map<String, Integer> classMajorVersions,
            boolean newerThanJava25,
            List<NestedJarInfo> nestedJars,
            References references,
            List<Finding> findings,
            String compatibilityStatus,
            boolean complete,
            boolean scanned,
            String mappingProbe,
            String targetServerIndex) {
        this.pluginJar = pluginJar == null ? "" : pluginJar;
        this.sha256 = sha256;
        this.sizeBytes = sizeBytes;
        this.scannedAt = scannedAt == null ? "" : scannedAt;
        this.metadata = metadata == null ? PluginMetadata.empty() : metadata;
        this.classCount = classCount;
        this.nestedClassCount = nestedClassCount;
        this.totalClassCount = classCount + nestedClassCount;
        this.classMajorVersions = classMajorVersions == null ? Map.of() : Map.copyOf(classMajorVersions);
        this.newerThanJava25 = newerThanJava25;
        this.nestedJars = nestedJars == null ? List.of() : List.copyOf(nestedJars);
        this.references = references == null ? References.empty() : references;
        this.findings = findings == null ? List.of() : List.copyOf(findings);
        this.compatibilityStatus = compatibilityStatus == null ? STATUS_NOT_SCANNED : compatibilityStatus;
        this.complete = complete;
        this.scanned = scanned;
        this.mappingProbe = mappingProbe == null ? "" : mappingProbe;
        this.targetServerIndex = targetServerIndex == null ? "" : targetServerIndex;
    }

    // Getters with the same names as the public fields, for callers preferring accessors.

    public String pluginJar() {
        return pluginJar;
    }

    public String sha256() {
        return sha256;
    }

    public long sizeBytes() {
        return sizeBytes;
    }

    public String scannedAt() {
        return scannedAt;
    }

    public PluginMetadata metadata() {
        return metadata;
    }

    public int classCount() {
        return classCount;
    }

    public int nestedClassCount() {
        return nestedClassCount;
    }

    public int totalClassCount() {
        return totalClassCount;
    }

    public Map<String, Integer> classMajorVersions() {
        return classMajorVersions;
    }

    public boolean newerThanJava25() {
        return newerThanJava25;
    }

    public List<NestedJarInfo> nestedJars() {
        return nestedJars;
    }

    public References references() {
        return references;
    }

    public List<Finding> findings() {
        return findings;
    }

    public String compatibilityStatus() {
        return compatibilityStatus;
    }

    public boolean complete() {
        return complete;
    }

    public boolean scanned() {
        return scanned;
    }

    public String mappingProbe() {
        return mappingProbe;
    }

    public String targetServerIndex() {
        return targetServerIndex;
    }

    public String disclaimer() {
        return disclaimer;
    }

    /** Count findings per category (categories without findings are omitted). */
    public Map<FindingCategory, Integer> countsByCategory() {
        java.util.EnumMap<FindingCategory, Integer> counts = new java.util.EnumMap<>(FindingCategory.class);
        for (Finding f : findings) {
            counts.merge(f.category(), 1, Integer::sum);
        }
        return counts;
    }

    /** Whether any finding is in the given category. */
    public boolean hasCategory(FindingCategory category) {
        for (Finding f : findings) {
            if (f.category() == category) {
                return true;
            }
        }
        return false;
    }

    /** Serialize this report as pretty-printed JSON. Null fields are included explicitly. */
    public String toJson() {
        Gson gson = new GsonBuilder().setPrettyPrinting().serializeNulls().create();
        return gson.toJson(this);
    }

    /**
     * Human-readable multi-line summary. The disclaimer is always included; a clean
     * result says "no known issue detected", never "compatible".
     */
    public String summary() {
        StringBuilder sb = new StringBuilder();
        sb.append("ViaPlugin scan report (").append(reportVersion).append(")\n");
        sb.append("Plugin JAR : ").append(pluginJar).append('\n');
        sb.append("Size       : ").append(sizeBytes).append(" bytes\n");
        sb.append("SHA-256    : ").append(sha256 == null ? "<unavailable>" : sha256).append('\n');
        sb.append("Scanned at : ").append(scannedAt).append('\n');
        sb.append("Mapping    : ").append(mappingProbe).append('\n');
        sb.append("Target index: ").append(targetServerIndex).append('\n');
        sb.append("Metadata   : name='").append(metadata.name()).append("' version='").append(metadata.version())
                .append("' main='").append(metadata.main()).append("' api-version='").append(metadata.apiVersion())
                .append("' sources=").append(metadata.sourceFiles()).append('\n');
        if (!metadata.depend().isEmpty() || !metadata.softdepend().isEmpty() || !metadata.loadbefore().isEmpty()) {
            sb.append("             depend=").append(metadata.depend()).append(" softdepend=").append(metadata.softdepend())
                    .append(" loadbefore=").append(metadata.loadbefore()).append('\n');
        }
        if (!metadata.paperPluginDependencies().isEmpty() || !metadata.paperServerDependencies().isEmpty()
                || !metadata.paperBootstrapDependencies().isEmpty()) {
            sb.append("             paper plugins=").append(metadata.paperPluginDependencies())
                    .append(" server=").append(metadata.paperServerDependencies())
                    .append(" bootstrap=").append(metadata.paperBootstrapDependencies()).append('\n');
        }
        sb.append("Classes    : ").append(classCount).append(" top-level, ").append(nestedClassCount)
                .append(" nested (total ").append(totalClassCount).append("); major versions ").append(classMajorVersions)
                .append(newerThanJava25 ? " [contains class newer than Java 25]" : "").append('\n');
        sb.append("Nested JARs: ").append(nestedJars.size()).append('\n');
        for (NestedJarInfo n : nestedJars) {
            sb.append("  - ").append(n.name()).append(" depth=").append(n.depth()).append(" size=").append(n.sizeBytes())
                    .append(" sha256=").append(n.sha256() == null ? "<skipped>" : n.sha256())
                    .append(" classes=").append(n.classCount()).append(n.note().isEmpty() ? "" : " note=" + n.note())
                    .append('\n');
        }
        sb.append("References : bukkitApi=").append(references.bukkitApi().size())
                .append(" nmsTarget=").append(references.nmsTarget().size())
                .append(" nmsLegacyOrMissing=").append(references.nmsLegacyOrMissing().size())
                .append(" nmsUnverified=").append(references.nmsUnverified().size())
                .append(" craftBukkitVersioned=").append(references.craftBukkitVersioned().size())
                .append(" reflectionHints=").append(references.reflectionHints().size())
                .append(" versionCheckHints=").append(references.versionCheckHints().size()).append('\n');
        sb.append("Findings   : ").append(findings.size()).append(' ').append(countsByCategory()).append('\n');
        for (Finding f : findings) {
            sb.append("  - ").append(f.toDisplayString()).append('\n');
        }
        sb.append("Status     : ").append(compatibilityStatus)
                .append(complete ? "" : " (scan incomplete; unscanned or malformed entries exist)").append('\n');
        sb.append("Note       : ").append(DISCLAIMER).append('\n');
        return sb.toString();
    }
}
