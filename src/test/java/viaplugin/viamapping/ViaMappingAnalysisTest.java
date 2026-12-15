package viaplugin.viamapping;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests for the vpm-3 package model, coverage/candidate analysis and real-plugin usage accounting. */
class ViaMappingAnalysisTest {
    private static final Path PACK = Path.of("src/main/resources/mappings");

    @Test
    void manifestMustMatchTheTrustedPackExactly() throws IOException {
        var manifest = InstallerManifest.build(PACK, MappingPack.load(PACK));
        assertEquals(true, InstallerManifest.validateInstalled(PACK, manifest).get("valid"));
        assertFalse(manifest.toString().contains("README.md"));
        var invalid = manifest.deepCopy();
        invalid.addProperty("targetBuild", "26.3");
        invalid.getAsJsonArray("files").get(0).getAsJsonObject().addProperty("file", "../metadata.json");
        assertEquals(false, InstallerManifest.validateInstalled(PACK, invalid).get("valid"));
        manifest.add("files", new com.google.gson.JsonArray());
        assertEquals(false, InstallerManifest.validateInstalled(PACK, manifest).get("valid"));
    }

    @Test
    void loadsVpm3PackageWithAllFourSourcesAndValidHashes() throws IOException {
        MappingPack pack = MappingPack.load(PACK);
        assertEquals("vpm-3", pack.dataVersion);
        assertEquals(3, pack.formatVersion);
        assertEquals("26.1.2", pack.targetVersion);
        assertEquals(List.of("1.21.8", "1.21.9", "1.21.10", "1.21.11"), pack.sourceVersions);
        assertEquals(12_729, pack.targetClasses.size());
        assertTrue(pack.integrityErrors.isEmpty(), "integrity errors: " + pack.integrityErrors);
        assertEquals("v1_21_R5", pack.source("1.21.8").token);
        assertEquals("v1_21_R6", pack.source("1.21.9").token);
        assertEquals("v1_21_R6", pack.source("1.21.10").token);
        assertEquals("v1_21_R7", pack.source("1.21.11").token);
        assertTrue(pack.hasTargetClass("net/minecraft/world/item/ItemStack"));
        assertTrue(pack.hasTargetMember("net/minecraft/world/item/ItemStack", "getCount", "()I", true));
    }

    @Test
    void recordsRealConflictsIncludingItemStackMAndTheR6AliasDisagreement() throws IOException {
        MappingPack pack = MappingPack.load(PACK);
        assertEquals(8_980, pack.conflicts.size());
        JsonObjectConflict itemStack = find(pack, "net/minecraft/world/item/ItemStack#m:M ()I");
        assertNotNull(itemStack);
        assertEquals("net/minecraft/world/item/ItemStack#getCount ()I", itemStack.v1218);
        assertEquals("net/minecraft/world/item/ItemStack#getCount ()I", itemStack.v1219);
        assertEquals("net/minecraft/world/item/ItemStack#getCount ()I", itemStack.v12110);
        assertEquals("net/minecraft/world/item/ItemStack#getPopTime ()I", itemStack.v12111);

        // 1.21.9 and 1.21.10 share v1_21_R6 but disagree on exactly this member.
        JsonObjectConflict itemFrame = find(pack, "net/minecraft/world/entity/decoration/EntityItemFrame#m:y ()I");
        assertNotNull(itemFrame);
        assertEquals("net/minecraft/world/entity/decoration/ItemFrame#getAnalogOutput ()I", itemFrame.v1219);
        assertEquals("net/minecraft/world/entity/decoration/ItemFrame#getRotation ()I", itemFrame.v12110);
        assertEquals(1, MappingAnalyzer.analyze(pack, List.of()).tokenAliasConflicts,
                "only one conflict has both R6 versions present and disagreeing");
    }

    @Test
    void coverageCountsMatchGeneratedMetadataAndKeepAliasesSeparate() throws IOException {
        MappingPack pack = MappingPack.load(PACK);
        MappingAnalyzer.Report report = MappingAnalyzer.analyze(pack, List.of());
        MappingAnalyzer.SourceCoverage c8 = report.coverage.get("1.21.8");
        MappingAnalyzer.SourceCoverage c9 = report.coverage.get("1.21.9");
        MappingAnalyzer.SourceCoverage c10 = report.coverage.get("1.21.10");
        MappingAnalyzer.SourceCoverage c11 = report.coverage.get("1.21.11");
        assertEquals(674, c8.classesMissingTarget);
        assertEquals(538, c8.renamedClassesMissingTarget);
        assertEquals(6648, c8.methodsMissingTarget);
        assertEquals(1264, c8.fieldsMissingTarget);
        assertEquals(4706, c8.methodsOwnerClassMissing);
        assertEquals(2353, c8.fieldsOwnerClassMissing);

        assertEquals(619, c9.classesMissingTarget);
        assertEquals(509, c9.renamedClassesMissingTarget);
        assertEquals(6345, c9.methodsMissingTarget);
        assertEquals(1119, c9.fieldsMissingTarget);
        assertEquals(4462, c9.methodsOwnerClassMissing);
        assertEquals(2209, c9.fieldsOwnerClassMissing);

        assertEquals(617, c10.classesMissingTarget);
        assertEquals(507, c10.renamedClassesMissingTarget);
        assertEquals(6317, c10.methodsMissingTarget);
        assertEquals(1119, c10.fieldsMissingTarget);

        assertEquals(118, c11.classesMissingTarget);
        assertEquals(93, c11.renamedClassesMissingTarget);
        assertEquals(5733, c11.methodsMissingTarget);
        assertEquals(645, c11.fieldsMissingTarget);
        assertEquals(420, c11.methodsOwnerClassMissing);

        assertEquals(8_980, report.totalConflicts);
        assertEquals(Map.of("CLASS_TARGET_CONFLICT", 70, "MEMBER_TARGET_CONFLICT", 8910), report.conflictsByKind);
        assertTrue(report.candidates.size() > 10_000, "expected candidate diagnostics: " + report.candidates.size());
        // Candidates are diagnostic only and never part of the binary mapping sources.
        assertFalse(report.candidates.stream().anyMatch(c -> c.confidence() == MappingAnalyzer.Confidence.VERIFIED));
        assertTrue(report.candidates.stream().allMatch(c -> !c.evidence().isEmpty()));
    }

    @Test
    void pluginUsageAttributesMissingSymbolsWithoutShippingThirdPartyJars() throws IOException {
        MappingPack pack = MappingPack.load(PACK);
        // Build a synthetic plugin JAR that references a real missing 1.21.8 mapping entry. This
        // exercises the same usage accounting as a real plugin without redistributing any
        // third-party plugin JAR in the public repository or CI.
        MappingPack.SourceClass chosenClass = null;
        MappingPack.SourceMember chosenMember = null;
        for (MappingPack.SourceClass sc : pack.source("1.21.8").classes.values()) {
            if (!pack.hasTargetClass(sc.mojang)) continue;
            for (MappingPack.SourceMember m : sc.methods) {
                if (m.spigotName().startsWith("<") || m.spigotDescriptor().isEmpty()) continue;
                if (!pack.hasTargetMember(sc.mojang, m.targetName(), m.targetDescriptor(), true)) {
                    chosenClass = sc;
                    chosenMember = m;
                    break;
                }
            }
            if (chosenMember != null) break;
        }
        assertNotNull(chosenClass, "expected at least one missing 1.21.8 method mapping");
        assertNotNull(chosenMember);
        Path jar = Files.createTempFile("viamapping-usage-", ".jar");
        try {
            ClassWriter cw = new ClassWriter(0);
            cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "usage/Probe", null, "java/lang/Object", null);
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "probe", "()V", null, null);
            mv.visitCode();
            boolean isStatic = (chosenMember.access() & Opcodes.ACC_STATIC) != 0;
            if (!isStatic) mv.visitInsn(Opcodes.ACONST_NULL);
            mv.visitMethodInsn(isStatic ? Opcodes.INVOKESTATIC : Opcodes.INVOKEVIRTUAL,
                    chosenClass.spigot, chosenMember.spigotName(), chosenMember.spigotDescriptor(), false);
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(1, 0);
            mv.visitEnd();
            cw.visitEnd();
            try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(jar))) {
                zos.putNextEntry(new ZipEntry("usage/Probe.class"));
                zos.write(cw.toByteArray());
                zos.closeEntry();
            }
            MappingAnalyzer.Report report = MappingAnalyzer.analyze(pack, List.of(jar));
            String jarName = jar.getFileName().toString();
            String expectedOwner = chosenClass.spigot;
            String expectedName = chosenMember.spigotName();
            assertTrue(report.pluginUsage.stream().anyMatch(u -> u.plugin().equals(jarName)
                            && u.sourceVersion().equals("1.21.8") && u.owner().equals(expectedOwner)
                            && u.name().equals(expectedName) && u.referenceCount() == 1),
                    "usage rows: " + report.pluginUsage);
            assertTrue(report.coverage.get("1.21.8").pluginMissingReferences > 0);
            // Every usage row must reference a missing symbol and carry evidence; no candidate is a runtime rule.
            assertTrue(report.pluginUsage.stream().allMatch(u -> !u.evidence().isEmpty()));
        } finally {
            Files.deleteIfExists(jar);
        }
    }

    @Test
    void tamperedSourceIsDetectedByIntegrityCheck() throws IOException {
        Path temp = Files.createTempDirectory("viamapping-pack-test");
        try {
            for (String name : List.of("metadata.json", "target-index.bin.gz", "source-1.21.8.bin.gz",
                    "source-1.21.9.bin.gz", "source-1.21.10.bin.gz", "source-1.21.11.bin.gz", "conflicts.json")) {
                Files.copy(PACK.resolve(name), temp.resolve(name));
            }
            MappingPack ok = MappingPack.load(temp);
            assertTrue(ok.integrityErrors.isEmpty());
            Path tampered = temp.resolve("source-1.21.9.bin.gz");
            byte[] bytes = Files.readAllBytes(tampered);
            bytes[bytes.length / 2] ^= 0x5a;
            Files.write(tampered, bytes);
            MappingPack bad = MappingPack.load(temp);
            assertTrue(bad.integrityErrors.stream().anyMatch(e -> e.contains("source sha256 mismatch for 1.21.9")),
                    "errors: " + bad.integrityErrors);
        } finally {
            try (var s = Files.walk(temp)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // best effort
                    }
                });
            }
        }
    }

    @Test
    void metadataJsonHasNoTimestampAndInputsCoverAllFourSources() throws IOException {
        String meta = Files.readString(PACK.resolve("metadata.json"), StandardCharsets.UTF_8);
        assertFalse(meta.matches("(?s).*\"(timestamp|generatedAt|createdAt)\"\\s*:.*"),
                "deterministic metadata must not contain timestamp/generatedAt/createdAt keys");
        assertFalse(meta.matches("(?s).*\\b20\\d\\d-\\d\\d-\\d\\dT\\d\\d:\\d\\d.*"),
                "deterministic metadata must not contain an ISO date-time value");
        MappingPack pack = MappingPack.load(PACK);
        assertEquals(4, pack.metadataJson.getAsJsonArray("sources").size());
        assertTrue(meta.contains("\"source-1.21.9-reobf\""));
        assertTrue(meta.contains("\"source-1.21.10-reobf\""));
    }

    private record JsonObjectConflict(String key, String v1218, String v1219, String v12110, String v12111) {
    }

    private static JsonObjectConflict find(MappingPack pack, String key) {
        for (var c : pack.conflicts) {
            if (c.has("key") && c.get("key").getAsString().equals(key)) {
                var by = c.getAsJsonObject("byVersion");
                return new JsonObjectConflict(key, by.get("1.21.8").getAsString(),
                        by.get("1.21.9").getAsString(), by.get("1.21.10").getAsString(),
                        by.get("1.21.11").getAsString());
            }
        }
        return null;
    }
}
