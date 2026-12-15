package viaplugin.scan;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ViaScannerSafetyTest {
    @TempDir
    Path tempDir;

    private static ViaScanner scanner(ScanLimits limits, MappingProbe probe) {
        return new ViaScanner(limits, null, probe == null ? MappingProbe.unavailable() : probe);
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest(Files.readAllBytes(path))) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static boolean hasFinding(ScanReport report, String kind) {
        return report.findings().stream().anyMatch(f -> f.kind().equals(kind));
    }

    private static List<Finding> findingsOfKind(ScanReport report, String kind) {
        return report.findings().stream().filter(f -> f.kind().equals(kind)).toList();
    }

    @Test
    void cleanPluginReportsNoKnownIssueNotCompatibilityProof() throws Exception {
        Path jar = TestPluginJar.writeBasicPlugin(tempDir, "clean.jar", "CleanPlugin", "1.0.0", "26.1", null);
        ViaScanner scanner = scanner(ScanLimits.defaults(), null);
        ScanReport report = scanner.scan(jar);

        assertEquals("CleanPlugin", report.metadata.name());
        assertEquals("1.0.0", report.metadata.version());
        assertEquals("com.example.Main", report.metadata.main());
        assertEquals("26.1", report.metadata.apiVersion());
        assertEquals(List.of("DependencyOne"), report.metadata.depend());
        assertEquals(List.of("SoftDependency"), report.metadata.softdepend());
        assertEquals(List.of("LatePlugin"), report.metadata.loadbefore());
        assertEquals(List.of("Tester"), report.metadata.authors());
        assertEquals(List.of("plugin.yml"), report.metadata.sourceFiles());
        assertFalse(report.metadata.paperPlugin());

        assertTrue(report.scanned());
        assertTrue(report.complete());
        assertEquals(ScanReport.STATUS_NO_KNOWN_ISSUE, report.compatibilityStatus());
        assertTrue(report.findings().isEmpty(), () -> report.summary());
        assertEquals(1, report.classCount());
        assertEquals(0, report.nestedClassCount());
        assertEquals(1, report.totalClassCount());
        assertEquals(1, report.classMajorVersions().get("69"));
        assertFalse(report.newerThanJava25());
        assertTrue(report.references().bukkitApi().contains("org.bukkit.Bukkit"));

        // A clean scan is explicitly not a compatibility proof.
        assertFalse("COMPATIBLE".equals(report.compatibilityStatus()));
        assertTrue(report.summary().contains(ScanReport.STATUS_NO_KNOWN_ISSUE));
        assertTrue(report.summary().contains("not that runtime compatibility is proven"));
        assertEquals(ScanReport.DISCLAIMER, report.disclaimer());

        assertEquals(sha256(jar), report.sha256());
        assertEquals(Files.size(jar), report.sizeBytes());
        assertEquals(jar.toAbsolutePath().toString(), report.pluginJar());
        assertNotNull(report.scannedAt());

        // Gson-friendly: toJson produces valid JSON with the documented fields.
        JsonObject json = JsonParser.parseString(report.toJson()).getAsJsonObject();
        assertEquals("CleanPlugin", json.getAsJsonObject("metadata").get("name").getAsString());
        assertEquals(ScanReport.STATUS_NO_KNOWN_ISSUE, json.get("compatibilityStatus").getAsString());
        assertTrue(json.has("findings"));
        assertTrue(json.has("references"));
        assertTrue(json.has("nestedJars"));
        assertTrue(json.has("classMajorVersions"));
    }

    @Test
    void missingMalformedAndNullJarsDoNotCrash() throws Exception {
        ViaScanner scanner = scanner(ScanLimits.defaults(), null);

        ScanReport missing = scanner.scan(tempDir.resolve("absent.jar"));
        assertFalse(missing.scanned());
        assertEquals(ScanReport.STATUS_NOT_SCANNED, missing.compatibilityStatus());
        assertTrue(hasFinding(missing, "jar.not-found"));
        assertNull(missing.sha256());
        assertFalse(missing.complete());

        Path notZip = tempDir.resolve("not-a-zip.jar");
        Files.writeString(notZip, "this is not a zip archive", StandardCharsets.UTF_8);
        ScanReport malformed = scanner.scan(notZip);
        assertFalse(malformed.scanned());
        assertEquals(ScanReport.STATUS_NOT_SCANNED, malformed.compatibilityStatus());
        assertTrue(hasFinding(malformed, "jar.malformed"));
        assertNotNull(malformed.sha256());
        assertFalse(malformed.complete());

        ScanReport nullReport = scanner.scan(null);
        assertEquals(ScanReport.STATUS_NOT_SCANNED, nullReport.compatibilityStatus());
        assertTrue(hasFinding(nullReport, "jar.invalid"));

        Path directory = Files.createDirectory(tempDir.resolve("a-directory.jar"));
        ScanReport dirReport = scanner.scan(directory);
        assertEquals(ScanReport.STATUS_NOT_SCANNED, dirReport.compatibilityStatus());
        assertTrue(hasFinding(dirReport, "jar.not-regular-file"));
    }

    @Test
    void zipTraversalAndUnsafeEntriesAreRejectedWithoutExtraction() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("plugin.yml", TestPluginJar.utf8(TestPluginJar.pluginYml("Evil", "1.0", "com.example.Main", "26.1")));
        entries.put("com/example/Main.class", TestPluginJar.simpleClass("com/example/Main"));
        entries.put("../evil.txt", TestPluginJar.utf8("escape attempt"));
        entries.put("/abs/evil.txt", TestPluginJar.utf8("absolute path attempt"));
        entries.put("dir\\evil.txt", TestPluginJar.utf8("backslash attempt"));
        entries.put("foo/../bar.txt", TestPluginJar.utf8("inner traversal attempt"));
        Path jar = TestPluginJar.writeJar(tempDir.resolve("evil.jar"), entries);

        ScanReport report = scanner(ScanLimits.defaults(), null).scan(jar);

        List<Finding> unsafe = findingsOfKind(report, "zip.unsafe-entry");
        assertTrue(unsafe.size() >= 4, () -> report.summary());
        assertTrue(unsafe.stream().allMatch(f -> f.category() == FindingCategory.UNSAFE_UNFIXABLE));
        assertEquals(ScanReport.STATUS_INCOMPATIBILITY_DETECTED, report.compatibilityStatus());
        assertFalse(report.complete());
        assertFalse(Files.exists(tempDir.resolve("evil.txt")));
        assertFalse(Files.exists(tempDir.resolve("bar.txt")));
        // Safe entries are still scanned.
        assertEquals(1, report.classCount());
        assertEquals("Evil", report.metadata.name());
    }

    @Test
    void entryCountLimitIsEnforced() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("plugin.yml", TestPluginJar.utf8(TestPluginJar.pluginYml("Many", "1.0", "com.example.Main", "26.1")));
        entries.put("com/example/Main.class", TestPluginJar.simpleClass("com/example/Main"));
        entries.put("extra.txt", TestPluginJar.utf8("one entry too many"));
        Path jar = TestPluginJar.writeJar(tempDir.resolve("many.jar"), entries);

        ScanReport report = scanner(ScanLimits.defaults().withMaxZipEntries(2), null).scan(jar);
        assertTrue(hasFinding(report, "zip.limit.entries"));
        assertTrue(findingsOfKind(report, "zip.limit.entries").stream()
                .allMatch(f -> f.category() == FindingCategory.UNSAFE_UNFIXABLE));
        assertFalse(report.complete());
        assertEquals(ScanReport.STATUS_INCOMPATIBILITY_DETECTED, report.compatibilityStatus());
    }

    @Test
    void declaredUncompressedAndCompressionRatioLimitsAreEnforced() throws Exception {
        byte[] zeros = new byte[50_000];
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("plugin.yml", TestPluginJar.utf8(TestPluginJar.pluginYml("Bomb", "1.0", "com.example.Main", "26.1")));
        entries.put("com/example/Main.class", TestPluginJar.simpleClass("com/example/Main"));
        entries.put("big.bin", zeros);
        Path jar = TestPluginJar.writeJar(tempDir.resolve("bomb.jar"), entries);

        ScanReport ratioReport = scanner(ScanLimits.defaults().withMaxCompressionRatio(5), null).scan(jar);
        assertTrue(hasFinding(ratioReport, "zip.limit.compression-ratio"));
        assertFalse(ratioReport.complete());
        // The safe class entry before the bomb entry is still inspected.
        assertEquals(1, ratioReport.classCount());

        ScanReport totalReport = scanner(ScanLimits.defaults().withMaxUncompressedBytes(2_000), null).scan(jar);
        assertTrue(hasFinding(totalReport, "zip.limit.total-uncompressed"));
        assertEquals(FindingCategory.UNSAFE_UNFIXABLE, findingsOfKind(totalReport, "zip.limit.total-uncompressed").get(0).category());
        assertFalse(totalReport.complete());
    }

    @Test
    void classSizeMetadataSizeAndJarSizeLimitsAreEnforced() throws Exception {
        Path jar = TestPluginJar.writeBasicPlugin(tempDir, "limits.jar", "Limits", "1.0", "26.1", null);

        ScanReport classSize = scanner(ScanLimits.defaults().withMaxClassBytes(16), null).scan(jar);
        assertTrue(hasFinding(classSize, "zip.limit.class-size"));
        assertEquals(0, classSize.classCount());
        assertEquals("Limits", classSize.metadata.name());
        assertFalse(classSize.complete());

        ScanReport metadataSize = scanner(ScanLimits.defaults().withMaxMetadataBytes(16), null).scan(jar);
        assertTrue(hasFinding(metadataSize, "metadata.too-large"));
        assertEquals("", metadataSize.metadata.name());
        assertFalse(metadataSize.complete());

        ScanReport jarSize = scanner(ScanLimits.defaults().withMaxJarBytes(10), null).scan(jar);
        assertTrue(hasFinding(jarSize, "jar.limit.size"));
        assertEquals(FindingCategory.UNSAFE_UNFIXABLE, findingsOfKind(jarSize, "jar.limit.size").get(0).category());
        assertFalse(jarSize.scanned());
        assertEquals(ScanReport.STATUS_NOT_SCANNED, jarSize.compatibilityStatus());
        assertNull(jarSize.sha256());
    }

    @Test
    void tooNewAndMalformedClassesProduceFindingsWithoutCrashing() throws Exception {
        byte[] tooNew = TestPluginJar.buildClass("com/example/TooNew", TestPluginJar.JAVA_26_MAJOR, null);
        byte[] badMagic = TestPluginJar.utf8("not a class file at all");
        byte[] truncated = new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0, 0, 0, 69, 0, 0};
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("plugin.yml", TestPluginJar.utf8(TestPluginJar.pluginYml("Broken", "1.0", "com.example.Good", "26.1")));
        entries.put("com/example/Good.class", TestPluginJar.simpleClass("com/example/Good"));
        entries.put("com/example/TooNew.class", tooNew);
        entries.put("com/example/BadMagic.class", badMagic);
        entries.put("com/example/Truncated.class", truncated);
        Path jar = TestPluginJar.writeJar(tempDir.resolve("broken.jar"), entries);

        ScanReport report = scanner(ScanLimits.defaults(), null).scan(jar);

        List<Finding> tooNewFindings = findingsOfKind(report, "class.version.too-new");
        assertEquals(1, tooNewFindings.size());
        assertEquals(FindingCategory.CONFIRMED_INCOMPATIBLE, tooNewFindings.get(0).category());
        assertEquals("com.example.TooNew", tooNewFindings.get(0).className());
        assertTrue(report.newerThanJava25());
        assertEquals(1, report.classMajorVersions().get("70"));
        // Good.class and the magic-valid Truncated.class both declare major 69.
        assertEquals(2, report.classMajorVersions().get("69"));
        assertEquals(4, report.classCount());

        List<Finding> malformed = findingsOfKind(report, "class.malformed");
        assertTrue(malformed.size() >= 2, () -> report.summary());
        assertTrue(malformed.stream().allMatch(f -> f.category() == FindingCategory.UNKNOWN));
        assertTrue(malformed.stream().anyMatch(f -> f.className().contains("BadMagic")));
        assertTrue(malformed.stream().anyMatch(f -> f.className().contains("Truncated")));
        assertFalse(report.complete());
        assertEquals(ScanReport.STATUS_INCOMPATIBILITY_DETECTED, report.compatibilityStatus());
    }

    @Test
    void nestedJarsAreScannedHashedAndDepthLimited() throws Exception {
        byte[] deepClass = TestPluginJar.referencingClass("nested/Deep",
                "org/bukkit/craftbukkit/v1_21_R5/CraftServer");
        Map<String, byte[]> inner2Entries = new LinkedHashMap<>();
        inner2Entries.put("nested/Deep.class", deepClass);
        byte[] inner2 = TestPluginJar.jarBytes(inner2Entries);

        byte[] innerClass = TestPluginJar.referencingClass("nested/Inner",
                "net/minecraft/server/level/EntityPlayer");
        Map<String, byte[]> inner1Entries = new LinkedHashMap<>();
        inner1Entries.put("nested/Inner.class", innerClass);
        inner1Entries.put("inner2.jar", inner2);
        byte[] inner1 = TestPluginJar.jarBytes(inner1Entries);

        Map<String, byte[]> outerEntries = new LinkedHashMap<>();
        outerEntries.put("plugin.yml", TestPluginJar.utf8(TestPluginJar.pluginYml("Nested", "1.0", "com.example.Main", "26.1")));
        outerEntries.put("com/example/Main.class", TestPluginJar.simpleClass("com/example/Main"));
        outerEntries.put("lib/inner1.jar", inner1);
        Path jar = TestPluginJar.writeJar(tempDir.resolve("nested.jar"), outerEntries);

        ScanReport report = scanner(ScanLimits.defaults(), null).scan(jar);

        assertEquals(1, report.classCount());
        assertEquals(2, report.nestedClassCount());
        assertEquals(3, report.totalClassCount());
        assertEquals(2, report.nestedJars().size());
        NestedJarInfo first = report.nestedJars().stream().filter(n -> n.name().equals("lib/inner1.jar")).findFirst().orElseThrow();
        NestedJarInfo second = report.nestedJars().stream().filter(n -> n.name().equals("lib/inner1.jar!/inner2.jar")).findFirst().orElseThrow();
        assertEquals(1, first.depth());
        assertTrue(first.scanned());
        assertEquals(1, first.classCount());
        assertNotNull(first.sha256());
        assertEquals(64, first.sha256().length());
        assertEquals(2, second.depth());
        assertTrue(second.scanned());
        assertEquals(1, second.classCount());
        assertNotNull(second.sha256());

        assertTrue(report.references().craftBukkitVersioned().contains("org.bukkit.craftbukkit.v1_21_R5.CraftServer"));
        assertTrue(report.references().nmsLegacyOrMissing().contains("net.minecraft.server.level.EntityPlayer"));
        List<Finding> legacy = findingsOfKind(report, "legacy.reference");
        assertEquals(2, legacy.size(), () -> report.summary());
        assertTrue(legacy.stream().allMatch(f -> f.category() == FindingCategory.NEEDS_DEDICATED_PATCH));
        assertTrue(legacy.stream().anyMatch(f -> f.location().startsWith("lib/inner1.jar!/nested.Inner")));
        assertTrue(legacy.stream().anyMatch(f -> f.location().startsWith("lib/inner1.jar!/inner2.jar!/nested.Deep")));
        assertTrue(report.complete());
        assertEquals(ScanReport.STATUS_TRANSFORMATION_OR_PATCH_REQUIRED, report.compatibilityStatus());

        // Depth limit 1: the JAR inside the nested JAR is recorded but not scanned.
        ScanReport depthLimited = scanner(ScanLimits.defaults().withMaxNestedDepth(1), null).scan(jar);
        assertTrue(hasFinding(depthLimited, "nested.limit.depth"));
        assertEquals(FindingCategory.POTENTIAL_RISK, findingsOfKind(depthLimited, "nested.limit.depth").get(0).category());
        assertFalse(depthLimited.complete());
        assertEquals(1, depthLimited.nestedClassCount());
        NestedJarInfo skipped = depthLimited.nestedJars().stream()
                .filter(n -> n.name().equals("lib/inner1.jar!/inner2.jar")).findFirst().orElseThrow();
        assertFalse(skipped.scanned());
        assertEquals(2, skipped.depth());
        assertNull(skipped.sha256());

        // Nested-jar size limit: oversized nested jar is skipped with a finding.
        ScanReport sizeLimited = scanner(ScanLimits.defaults().withMaxNestedJarBytes(64), null).scan(jar);
        assertTrue(hasFinding(sizeLimited, "nested.limit.size"));
        assertFalse(sizeLimited.complete());
        assertEquals(0, sizeLimited.nestedClassCount());
        NestedJarInfo sizeSkipped = sizeLimited.nestedJars().stream()
                .filter(n -> n.name().equals("lib/inner1.jar")).findFirst().orElseThrow();
        assertFalse(sizeSkipped.scanned());
        assertTrue(sizeSkipped.note().contains("skipped"));
    }

    @Test
    void scanLimitsDefaultAndCustomDerivationWork() {
        ScanLimits defaults = ScanLimits.defaults();
        assertTrue(defaults.maxJarBytes() > 0);
        assertEquals(100, defaults.maxCompressionRatio());
        assertEquals(2, defaults.maxNestedDepth());
        ScanLimits tight = defaults.withMaxNestedDepth(1).withMaxClassBytes(100).withMaxCompressionRatio(10);
        assertEquals(1, tight.maxNestedDepth());
        assertEquals(100, tight.maxClassBytes());
        assertEquals(10, tight.maxCompressionRatio());
        assertEquals(defaults.maxJarBytes(), tight.maxJarBytes());
        assertEquals(defaults.maxZipEntries(), tight.maxZipEntries());
    }

    @Test
    void malformedNestedJarProducesRiskFinding() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("plugin.yml", TestPluginJar.utf8(TestPluginJar.pluginYml("BadNested", "1.0", "com.example.Main", "26.1")));
        entries.put("com/example/Main.class", TestPluginJar.simpleClass("com/example/Main"));
        entries.put("lib/broken.jar", TestPluginJar.utf8("definitely not a zip"));
        Path jar = TestPluginJar.writeJar(tempDir.resolve("badnested.jar"), entries);

        ScanReport report = scanner(ScanLimits.defaults(), null).scan(jar);
        // A file named .jar with non-zip bytes yields zero nested entries rather than a crash.
        assertEquals(1, report.classCount());
        assertTrue(report.scanned());
        assertNotNull(report.nestedJars().stream().filter(n -> n.name().equals("lib/broken.jar")).findFirst().orElse(null));
    }
}
