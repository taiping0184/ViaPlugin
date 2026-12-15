package viaplugin.testing;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.util.CheckClassAdapter;

/**
 * Level 3 (static) compatibility runner.
 *
 * <p>Scans real third-party plugin jars under {@code test-fixtures/plugins-thirdparty/*.jar},
 * remaps each class in memory through {@code viaplugin.mapping.MappingEngine}, verifies every
 * transformed class with ASM {@link CheckClassAdapter}, and writes a report. No server is
 * launched, so every plugin's runtime verification is reported as {@code UNTESTED} — a PASS here
 * is only a static scan/remap/bytecode-verification result and is NOT a runtime compatibility
 * claim.</p>
 *
 * <p>The mapping engine and scanner are owned by other modules and are called through
 * {@link ViaBridge} reflection. If the mapping engine is not on the classpath, or no third-party
 * jars are present, the runner writes a SKIPPED summary (never a pass) and exits 0.</p>
 */
public final class CompatibilityTestMain {
    static final int MAX_CLASS_BYTES = 64 * 1024 * 1024;
    static final int MAX_ISSUES_PER_PLUGIN = 100;
    static final int MAX_VERIFY_ERRORS_PER_PLUGIN = 25;

    private static final Pattern YAML_TOP_LEVEL = Pattern.compile("^([A-Za-z0-9_-]+)\\s*:\\s*(.*)$");

    private CompatibilityTestMain() {
    }

    public static void main(String[] args) {
        int exit;
        try {
            exit = run(args);
        } catch (Throwable t) {
            System.err.println("compatibilityTest: harness error: " + TestSupport.stackTrace(t));
            t.printStackTrace(System.err);
            exit = 1;
        }
        System.out.flush();
        System.err.flush();
        System.exit(exit);
    }

    static int run(String[] args) {
        TestSupport.CliArgs cli = TestSupport.CliArgs.parse(args);
        Path projectRoot = TestSupport.resolveProjectRoot(cli);
        Path thirdPartyDir = projectRoot.resolve("test-fixtures/plugins-thirdparty");
        List<Path> jars = listJars(thirdPartyDir);
        ViaBridge.Engine engine = ViaBridge.Engine.load();
        ViaBridge.Scanner scanner = ViaBridge.Scanner.load();

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("reportVersion", 1);
        summary.put("level", "compatibility");
        summary.put("harness", "viaplugin.testing.CompatibilityTestMain");
        summary.put("timestamp", TestSupport.timestamp());
        // Do not embed a workstation path in the generated report.
        summary.put("projectRoot", ".");
        summary.put("thirdPartyDir", "test-fixtures/plugins-thirdparty");
        summary.put("pluginCount", jars.size());
        summary.put("mappingEngine", TestSupport.map(
                "available", engine.available,
                "api", engine.describe(),
                "error", engine.error));
        summary.put("scanner", TestSupport.map(
                "available", scanner.available,
                "api", scanner.describe(),
                "error", scanner.error));
        summary.put("runtimeVerification", "UNTESTED");
        summary.put("runtimeNote",
                "No Paper server was launched. Results cover static scan/remap and ASM bytecode verification only; "
                        + "runtime compatibility of every plugin is UNTESTED.");

        List<Object> checks = new ArrayList<>();
        List<Object> plugins = new ArrayList<>();

        if (jars.isEmpty()) {
            summary.put("status", "SKIPPED");
            summary.put("reason", "No third-party plugin jars in test-fixtures/plugins-thirdparty/*.jar; nothing was "
                    + "scanned or remapped. SKIPPED is NOT a pass; add real plugin jars and rerun.");
            summary.put("plugins", plugins);
            checks.add(check("third_party_jars", "SKIPPED", "no *.jar found in test-fixtures/plugins-thirdparty"));
            checks.add(check("mapping_engine", engine.available ? "PASS" : "SKIPPED",
                    engine.available ? engine.api : "unavailable: " + engine.error));
            checks.add(check("asm_verification", "SKIPPED", "no classes to verify"));
            checks.add(check("runtime_verification", "SKIPPED", "not attempted; no server launch"));
            summary.put("checks", checks);
            summary.put("environment", TestSupport.environment());
            writeReports(projectRoot, summary);
            System.out.println("compatibilityTest: SKIPPED (NOT A PASS): no third-party plugin jars in "
                    + thirdPartyDir);
            System.out.println("  Summary: " + projectRoot.resolve("build/test-results/compatibility/summary.json"));
            return 0;
        }

        if (!engine.available) {
            summary.put("status", "SKIPPED");
            summary.put("reason", "MappingEngine unavailable (" + engine.error + "); " + jars.size()
                    + " third-party jar(s) were not scanned or remapped. SKIPPED is NOT a pass.");
            summary.put("plugins", plugins);
            checks.add(check("third_party_jars", "PASS", jars.size() + " jar(s) found"));
            checks.add(check("mapping_engine", "SKIPPED", "unavailable: " + engine.error));
            checks.add(check("asm_verification", "SKIPPED", "no remap performed"));
            checks.add(check("runtime_verification", "SKIPPED", "not attempted; no server launch"));
            summary.put("checks", checks);
            summary.put("environment", TestSupport.environment());
            writeReports(projectRoot, summary);
            System.out.println("compatibilityTest: SKIPPED (NOT A PASS): MappingEngine unavailable: " + engine.error);
            System.out.println("  Summary: " + projectRoot.resolve("build/test-results/compatibility/summary.json"));
            return 0;
        }

        boolean anyFail = false;
        boolean anyPartial = false;
        int totalClasses = 0;
        int totalTransformed = 0;
        for (Path jar : jars) {
            Map<String, Object> plugin = analyzePlugin(jar, engine, scanner);
            plugins.add(plugin);
            String pStatus = String.valueOf(plugin.get("status"));
            if ("FAIL".equals(pStatus)) {
                anyFail = true;
            } else if ("PARTIAL".equals(pStatus)) {
                anyPartial = true;
            }
            Object c = plugin.get("classes");
            if (c instanceof Number n) {
                totalClasses += n.intValue();
            }
            Object t = plugin.get("remappedClasses");
            if (t instanceof Number n) {
                totalTransformed += n.intValue();
            }
            System.out.println("compatibilityTest: " + plugin.get("jar") + " -> " + pStatus
                    + " (classes=" + plugin.get("classes")
                    + ", remapped=" + plugin.get("remappedClasses")
                    + ", unsupported=" + plugin.get("unsupportedClasses")
                    + ", verified=" + plugin.get("verifiedClasses")
                    + ", legacyRefs=" + plugin.get("legacyRefsCount") + ")");
        }

        String status = anyFail ? "FAIL" : (anyPartial ? "PARTIAL" : "PASS");
        String reason;
        if (anyFail) {
            reason = "At least one plugin hit a mapping-engine error or a transformed class failed ASM bytecode "
                    + "verification. Runtime compatibility was NOT tested.";
        } else if (anyPartial) {
            reason = "Static scan/remap completed; at least one plugin has UNSUPPORTED classes or unknown remap "
                    + "results. This is a static finding, not a runtime result.";
        } else {
            reason = "Static scan/remap and ASM bytecode verification completed for all third-party jars. "
                    + "This is a static-only result: runtime compatibility is UNTESTED (no server was launched).";
        }
        summary.put("status", status);
        summary.put("reason", reason);
        summary.put("plugins", plugins);
        checks.add(check("third_party_jars", "PASS", jars.size() + " jar(s) found"));
        checks.add(check("mapping_engine", "PASS", engine.api));
        checks.add(check("scanner", scanner.available ? "PASS" : "SKIPPED",
                scanner.available ? scanner.api : "unavailable (legacy refs use remap-status fallback): " + scanner.error));
        checks.add(check("asm_verification", anyFail ? "FAIL" : "PASS", anyFail
                ? "one or more transformed classes failed CheckClassAdapter or remap threw"
                : "all transformed classes passed CheckClassAdapter"));
        checks.add(check("runtime_verification", "SKIPPED",
                "not attempted; no Paper server was launched. Runtime compatibility is UNTESTED."));
        summary.put("checks", checks);
        summary.put("totals", TestSupport.map(
                "plugins", jars.size(),
                "classes", totalClasses,
                "remappedClasses", totalTransformed));
        summary.put("environment", TestSupport.environment());
        writeReports(projectRoot, summary);

        System.out.println("compatibilityTest: " + status
                + (status.equals("PASS") ? " (STATIC ONLY — runtime compatibility UNTESTED)" : "")
                + " -> " + projectRoot.resolve("build/test-results/compatibility/summary.json"));
        return anyFail ? 1 : 0;
    }

    static Map<String, Object> analyzePlugin(Path jar, ViaBridge.Engine engine, ViaBridge.Scanner scanner) {
        Map<String, Object> plugin = new LinkedHashMap<>();
        plugin.put("jar", jar.getFileName().toString());
        plugin.put("sha256", TestSupport.sha256(jar));
        plugin.put("sizeBytes", TestSupport.safeSize(jar));
        plugin.put("metadata", readMetadata(jar));

        List<String> notes = new ArrayList<>();
        ViaBridge.ScanOutcome scan = scanner.scan(jar);
        if (!scanner.available) {
            notes.add("ViaScanner unavailable: " + scanner.error);
        } else if (!scan.ok) {
            notes.add("ViaScanner call failed: " + scan.error);
        } else if (scan.error != null) {
            notes.add("ViaScanner error: " + scan.error);
        }

        int totalClasses = 0;
        int transformed = 0;
        int unchanged = 0;
        int unsupported = 0;
        int engineErrors = 0;
        int unknown = 0;
        int verified = 0;
        int verifyFailures = 0;
        List<String> issues = new ArrayList<>();
        boolean issuesTruncated = false;
        List<String> verifyErrors = new ArrayList<>();
        boolean verifyErrorsTruncated = false;

        try (ZipFile zip = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (entry.isDirectory() || !name.endsWith(".class")) {
                    continue;
                }
                if (name.equals("module-info.class") || name.startsWith("META-INF/versions/")) {
                    // module descriptors and multi-release duplicates are out of scope for remapping here
                    continue;
                }
                totalClasses++;
                byte[] bytes;
                try (InputStream in = zip.getInputStream(entry)) {
                    bytes = in.readAllBytes();
                } catch (IOException e) {
                    engineErrors++;
                    if (issues.size() < MAX_ISSUES_PER_PLUGIN) {
                        issues.add(name + ": failed to read entry: " + e);
                    } else {
                        issuesTruncated = true;
                    }
                    continue;
                }
                if (bytes.length > MAX_CLASS_BYTES) {
                    engineErrors++;
                    if (issues.size() < MAX_ISSUES_PER_PLUGIN) {
                        issues.add(name + ": class exceeds " + MAX_CLASS_BYTES + " byte safety limit");
                    } else {
                        issuesTruncated = true;
                    }
                    continue;
                }
                ViaBridge.RemapOutcome outcome = engine.remap(bytes);
                if (outcome.failed()) {
                    engineErrors++;
                    if (issues.size() < MAX_ISSUES_PER_PLUGIN) {
                        issues.add(name + ": " + outcome.error);
                    } else {
                        issuesTruncated = true;
                    }
                    continue;
                }
                if (outcome.isUnsupported()) {
                    unsupported++;
                    if (outcome.issues.isEmpty()) {
                        if (issues.size() < MAX_ISSUES_PER_PLUGIN) {
                            issues.add(name + ": UNSUPPORTED (no issue detail returned)");
                        } else {
                            issuesTruncated = true;
                        }
                    } else {
                        for (String issue : outcome.issues) {
                            if (issues.size() < MAX_ISSUES_PER_PLUGIN) {
                                issues.add(name + ": " + issue);
                            } else {
                                issuesTruncated = true;
                                break;
                            }
                        }
                    }
                    continue;
                }
                if (outcome.isUnchanged()) {
                    unchanged++;
                    continue;
                }
                if (outcome.isTransformed()) {
                    transformed++;
                    String err = verifyClass(outcome.bytes);
                    if (err == null) {
                        verified++;
                    } else {
                        verifyFailures++;
                        if (verifyErrors.size() < MAX_VERIFY_ERRORS_PER_PLUGIN) {
                            verifyErrors.add(name + ": " + err);
                        } else {
                            verifyErrorsTruncated = true;
                        }
                    }
                    continue;
                }
                unknown++;
                if (issues.size() < MAX_ISSUES_PER_PLUGIN) {
                    issues.add(name + ": unrecognised remap status '" + outcome.status + "'");
                } else {
                    issuesTruncated = true;
                }
            }
        } catch (IOException e) {
            engineErrors++;
            if (issues.size() < MAX_ISSUES_PER_PLUGIN) {
                issues.add("failed to open jar: " + e);
            } else {
                issuesTruncated = true;
            }
        }

        String status;
        if (engineErrors > 0 || verifyFailures > 0) {
            status = "FAIL";
        } else if (unsupported > 0 || unknown > 0) {
            status = "PARTIAL";
        } else {
            status = "PASS";
        }
        String remapStatus;
        if (engineErrors > 0) {
            remapStatus = "FAILED";
        } else if (unsupported > 0) {
            remapStatus = "OK_WITH_UNSUPPORTED";
        } else if (unknown > 0) {
            remapStatus = "UNKNOWN";
        } else {
            remapStatus = "OK";
        }

        int legacyRefsCount;
        String legacyRefsSource;
        if (scan.ok && scan.legacyRefs != null) {
            legacyRefsCount = scan.legacyRefs;
            legacyRefsSource = scan.legacyRefsSource != null ? scan.legacyRefsSource : "ViaScanner";
        } else {
            // Lower bound: every class the engine remapped or rejected as UNSUPPORTED carried legacy references.
            legacyRefsCount = transformed + unsupported;
            legacyRefsSource = "fallback: classes remapped or unsupported by MappingEngine (lower bound)";
        }

        plugin.put("status", status);
        plugin.put("classes", totalClasses);
        plugin.put("remappedClasses", transformed);
        plugin.put("unchangedClasses", unchanged);
        plugin.put("unsupportedClasses", unsupported);
        plugin.put("engineErrorClasses", engineErrors);
        plugin.put("unknownClasses", unknown);
        plugin.put("legacyRefsCount", legacyRefsCount);
        plugin.put("legacyRefsSource", legacyRefsSource);
        plugin.put("reflectionHintsCount", scan.ok ? scan.reflectionHints : null);
        plugin.put("remapStatus", remapStatus);
        plugin.put("issues", new ArrayList<>(issues));
        plugin.put("issuesTruncated", issuesTruncated);
        plugin.put("verifiedClasses", verified);
        plugin.put("verificationFailedClasses", verifyFailures);
        plugin.put("verificationErrors", new ArrayList<>(verifyErrors));
        plugin.put("verificationErrorsTruncated", verifyErrorsTruncated);
        plugin.put("bytecodeVerification", verifyFailures > 0 || engineErrors > 0 ? "FAIL" : "PASS");
        plugin.put("runtimeVerification", "UNTESTED");
        plugin.put("notes", notes);
        if (scan.ok) {
            Map<String, Object> scannerInfo = new LinkedHashMap<>();
            scannerInfo.put("ok", true);
            scannerInfo.put("api", scan.api);
            scannerInfo.put("classes", scan.classes);
            scannerInfo.put("legacyRefs", scan.legacyRefs);
            scannerInfo.put("legacyRefsSource", scan.legacyRefsSource);
            scannerInfo.put("nmsLegacyOrMissing", scan.nmsLegacyOrMissing);
            scannerInfo.put("nmsUnverified", scan.nmsUnverified);
            scannerInfo.put("craftBukkitVersioned", scan.craftBukkitVersioned);
            scannerInfo.put("nmsTarget", scan.nmsTarget);
            scannerInfo.put("reflectionHints", scan.reflectionHints);
            scannerInfo.put("versionCheckHints", scan.versionCheckHints);
            scannerInfo.put("findings", scan.findings);
            scannerInfo.put("compatibilityStatus", scan.compatibilityStatus);
            scannerInfo.put("complete", scan.complete);
            scannerInfo.put("scanned", scan.scanned);
            scannerInfo.put("error", scan.error);
            plugin.put("scanner", scannerInfo);
        } else {
            plugin.put("scanner", TestSupport.map(
                    "ok", false,
                    "error", scan.error == null ? "scanner unavailable" : scan.error));
        }
        return plugin;
    }

    /**
     * Structural + basic-verifier dataflow check with ASM. Uses BasicVerifier (no referenced-class
     * loading), so transformed plugin classes referencing server-only types can still be verified
     * without the server on the classpath. Returns null on success or an error description.
     */
    static String verifyClass(byte[] bytes) {
        if (bytes == null) {
            return "transformed bytes are null";
        }
        try {
            ClassReader reader = new ClassReader(bytes);
            ClassWriter writer = new ClassWriter(0);
            CheckClassAdapter adapter = new CheckClassAdapter(writer, true);
            reader.accept(adapter, 0);
            return null;
        } catch (Throwable t) {
            return TestSupport.truncate(TestSupport.stackTrace(t), 600);
        }
    }

    static Map<String, Object> readMetadata(Path jar) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("name", null);
        meta.put("version", null);
        meta.put("main", null);
        meta.put("apiVersion", null);
        meta.put("source", "none");
        for (String entryName : new String[] {"plugin.yml", "paper-plugin.yml"}) {
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                ZipEntry entry = zip.getEntry(entryName);
                if (entry == null) {
                    continue;
                }
                String content;
                try (InputStream in = zip.getInputStream(entry)) {
                    content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
                meta.put("source", entryName);
                for (String line : content.split("\\r?\\n")) {
                    if (line.isEmpty() || Character.isWhitespace(line.charAt(0)) || line.startsWith("#")) {
                        continue;
                    }
                    Matcher m = YAML_TOP_LEVEL.matcher(line);
                    if (!m.matches()) {
                        continue;
                    }
                    String key = m.group(1);
                    String value = m.group(2).trim();
                    int comment = value.indexOf(" #");
                    if (comment >= 0) {
                        value = value.substring(0, comment).trim();
                    }
                    if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\""))
                            || (value.startsWith("'") && value.endsWith("'")))) {
                        value = value.substring(1, value.length() - 1);
                    }
                    switch (key.toLowerCase(Locale.ROOT)) {
                        case "name" -> meta.put("name", value);
                        case "version" -> meta.put("version", value);
                        case "main" -> meta.put("main", value);
                        case "api-version" -> meta.put("apiVersion", value);
                        default -> {
                            // other keys ignored
                        }
                    }
                }
                break;
            } catch (IOException e) {
                meta.put("error", "failed to read " + entryName + ": " + e);
            }
        }
        return meta;
    }

    static List<Path> listJars(Path dir) {
        List<Path> jars = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return jars;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.jar")) {
            for (Path p : ds) {
                if (Files.isRegularFile(p) && !p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith("-sources.jar")) {
                    jars.add(p);
                }
            }
        } catch (IOException ignored) {
            // treated as empty
        }
        jars.sort((a, b) -> a.getFileName().toString().compareToIgnoreCase(b.getFileName().toString()));
        return jars;
    }

    static void writeReports(Path projectRoot, Map<String, Object> summary) {
        Path dir = projectRoot.resolve("build/test-results/compatibility");
        String json = TestSupport.toJson(summary);
        TestSupport.writeText(dir.resolve("summary.json"), json);
        TestSupport.writeText(projectRoot.resolve("test-fixtures/compatibility-report.json"), json);
        TestSupport.writeText(dir.resolve("summary.md"), markdown(summary));
    }

    static String markdown(Map<String, Object> summary) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ViaPlugin Compatibility Report (static)\n\n");
        sb.append("- Status: **").append(summary.get("status")).append("**\n");
        sb.append("- Runtime verification: **").append(summary.get("runtimeVerification")).append("**\n");
        sb.append("- Timestamp: ").append(summary.get("timestamp")).append("\n");
        sb.append("- Third-party jars: ").append(summary.get("pluginCount")).append("\n");
        sb.append("- Mapping engine: ").append(engineLine(summary.get("mappingEngine"))).append("\n");
        sb.append("- Scanner: ").append(engineLine(summary.get("scanner"))).append("\n");
        sb.append("\n## Reason\n\n").append(summary.get("reason")).append("\n");
        sb.append("\n> **Runtime compatibility is UNTESTED.** No Paper server was launched. A PASS in this report means ")
                .append("only that scan/remap and ASM bytecode verification succeeded statically; it is NOT a claim of ")
                .append("runtime compatibility.\n");
        Object plugins = summary.get("plugins");
        if (plugins instanceof List<?> list && !list.isEmpty()) {
            sb.append("\n## Plugins\n\n");
            sb.append("| Jar | SHA-256 | Name | Version | API | Classes | Legacy refs | Remapped | Unsupported | Verified | Remap status | Status | Runtime |\n");
            sb.append("|---|---|---|---|---|---|---|---|---|---|---|---|---|\n");
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> p)) {
                    continue;
                }
                Map<?, ?> meta = p.get("metadata") instanceof Map<?, ?> m ? m : Map.of();
                sb.append("| ").append(cell(p.get("jar")))
                        .append(" | ").append(shortHash(p.get("sha256")))
                        .append(" | ").append(cell(meta.get("name")))
                        .append(" | ").append(cell(meta.get("version")))
                        .append(" | ").append(cell(meta.get("apiVersion")))
                        .append(" | ").append(cell(p.get("classes")))
                        .append(" | ").append(cell(p.get("legacyRefsCount")))
                        .append(" | ").append(cell(p.get("remappedClasses")))
                        .append(" | ").append(cell(p.get("unsupportedClasses")))
                        .append(" | ").append(cell(p.get("verifiedClasses")))
                        .append(" | ").append(cell(p.get("remapStatus")))
                        .append(" | ").append(cell(p.get("status")))
                        .append(" | ").append(cell(p.get("runtimeVerification")))
                        .append(" |\n");
            }
            sb.append("\n### Issues\n\n");
            boolean any = false;
            for (Object o : list) {
                if (o instanceof Map<?, ?> p && p.get("issues") instanceof List<?> issues && !issues.isEmpty()) {
                    any = true;
                    sb.append("**").append(p.get("jar")).append("**\n\n");
                    for (Object issue : issues) {
                        sb.append("- ").append(issue).append("\n");
                    }
                    sb.append("\n");
                }
            }
            if (!any) {
                sb.append("No UNSUPPORTED issues or engine errors were reported.\n");
            }
        }
        return sb.toString();
    }

    private static String engineLine(Object o) {
        if (o instanceof Map<?, ?> m) {
            return (Boolean.TRUE.equals(m.get("available")) ? "available — " : "unavailable — ")
                    + (m.get("error") != null ? m.get("error") : m.get("api"));
        }
        return "unknown";
    }

    private static String shortHash(Object o) {
        String s = String.valueOf(o);
        return s.length() > 16 ? s.substring(0, 16) + "…" : s;
    }

    private static String cell(Object value) {
        if (value == null) {
            return "";
        }
        return String.valueOf(value).replace("|", "\\|").replace("\r", " ").replace("\n", " ");
    }

    private static Map<String, Object> check(String id, String status, String details) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("id", id);
        c.put("status", status);
        c.put("details", details);
        return c;
    }
}
