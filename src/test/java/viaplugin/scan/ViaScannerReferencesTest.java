package viaplugin.scan;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ViaScannerReferencesTest {
    @TempDir
    Path tempDir;

    private static ViaScanner scanner(ScanLimits limits, Path targetJar, MappingProbe probe) {
        return new ViaScanner(limits, targetJar, probe == null ? MappingProbe.unavailable() : probe);
    }

    private static boolean hasFinding(ScanReport report, String kind) {
        return report.findings().stream().anyMatch(f -> f.kind().equals(kind));
    }

    private static List<Finding> findingsOfKind(ScanReport report, String kind) {
        return report.findings().stream().filter(f -> f.kind().equals(kind)).toList();
    }

    private static List<Finding> findingsOfClass(ScanReport report, String className) {
        return report.findings().stream().filter(f -> className.equals(f.className())).toList();
    }

    private static Finding singleFinding(ScanReport report, String className, String kind) {
        List<Finding> matches = report.findings().stream()
                .filter(f -> kind.equals(f.kind()) && className.equals(f.className())).toList();
        assertEquals(1, matches.size(), () -> "expected exactly one " + kind + " for " + className + " in:\n" + report.summary());
        return matches.get(0);
    }

    private static byte[] jarWithClass(String className, byte[] classBytes) {
        try {
            Map<String, byte[]> entries = new LinkedHashMap<>();
            entries.put(className.replace('.', '/') + ".class", classBytes);
            return TestPluginJar.jarBytes(entries);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private Path writePluginWithClasses(String fileName, String pluginYml, Map<String, byte[]> classes) throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        if (pluginYml != null) {
            entries.put("plugin.yml", TestPluginJar.utf8(pluginYml));
        }
        entries.putAll(classes);
        return TestPluginJar.writeJar(tempDir.resolve(fileName), entries);
    }

    private static Map<String, byte[]> classes(Object... pairs) {
        Map<String, byte[]> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            String internalName = (String) pairs[i];
            byte[] bytes = (byte[]) pairs[i + 1];
            out.put(internalName + ".class", bytes);
        }
        return out;
    }

    private static String defaultYml(String name, String apiVersion) {
        return TestPluginJar.pluginYml(name, "1.0.0", "com.example.Main", apiVersion);
    }

    @Test
    void paperPluginYmlNestedDependenciesAreParsed() throws Exception {
        String paperYml = """
                name: PaperPlugin
                version: '2.0.0'
                main: com.example.PaperMain
                api-version: '26.1'
                description: paper descriptor test
                authors: [Alice, Bob]
                dependencies:
                  server:
                    - name: Paper
                    - name: SomeServerDep
                  bootstrap:
                    - name: BootDep
                  plugins:
                    - name: LuckPerms
                      required: true
                      loadbefore: false
                    - name: Vault
                      required: false
                    - name: Essentials
                """;
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("paper-plugin.yml", TestPluginJar.utf8(paperYml));
        entries.put("com/example/PaperMain.class", TestPluginJar.simpleClass("com/example/PaperMain"));
        Path jar = TestPluginJar.writeJar(tempDir.resolve("paper.jar"), entries);

        ScanReport report = scanner(ScanLimits.defaults(), null, null).scan(jar);
        PluginMetadata meta = report.metadata();
        assertEquals("PaperPlugin", meta.name());
        assertEquals("2.0.0", meta.version());
        assertEquals("com.example.PaperMain", meta.main());
        assertEquals("26.1", meta.apiVersion());
        assertEquals("paper descriptor test", meta.description());
        assertEquals(List.of("Alice", "Bob"), meta.authors());
        assertTrue(meta.paperPlugin());
        assertEquals(List.of("paper-plugin.yml"), meta.sourceFiles());
        assertEquals(List.of("Paper", "SomeServerDep"), meta.paperServerDependencies());
        assertEquals(List.of("BootDep"), meta.paperBootstrapDependencies());
        assertEquals(List.of("LuckPerms", "Vault", "Essentials"), meta.paperPluginDependencies());
        // YAML "- name: Essentials" is a mapping without "required", so Paper's default (required) applies.
        assertEquals(List.of("LuckPerms", "Essentials"), meta.depend());
        assertEquals(List.of("Vault"), meta.softdepend());
        assertTrue(report.scanned());
        assertTrue(report.complete());
        assertTrue(report.findings().isEmpty(), () -> report.summary());
        assertEquals(ScanReport.STATUS_NO_KNOWN_ISSUE, report.compatibilityStatus());
    }

    @Test
    void malformedAndUnsafeYamlProduceFindingsNotExecution() throws Exception {
        String unsafeTag = "!!javax.script.ScriptEngineManager [!!java.net.URLClassLoader [[!!java.net.URL [\"http://example.invalid/\"]]]]\n";
        Path unsafeJar = writePluginWithClasses("unsafe-yaml.jar", unsafeTag,
                classes("com/example/Main", TestPluginJar.simpleClass("com/example/Main")));
        ScanReport unsafeReport = scanner(ScanLimits.defaults(), null, null).scan(unsafeJar);
        Finding malformed = findingsOfKind(unsafeReport, "metadata.malformed").get(0);
        assertEquals(FindingCategory.POTENTIAL_RISK, malformed.category());
        assertEquals(Severity.HIGH, malformed.severity());
        assertEquals("", unsafeReport.metadata().name());
        assertTrue(unsafeReport.scanned());
        assertTrue(unsafeReport.complete());
        assertEquals(ScanReport.STATUS_REVIEW_REQUIRED, unsafeReport.compatibilityStatus());

        String duplicateKeys = "name: A\nname: B\nversion: '1'\nmain: com.example.Main\n";
        Path dupJar = writePluginWithClasses("dup-yaml.jar", duplicateKeys,
                classes("com/example/Main", TestPluginJar.simpleClass("com/example/Main")));
        ScanReport dupReport = scanner(ScanLimits.defaults(), null, null).scan(dupJar);
        assertTrue(hasFinding(dupReport, "metadata.malformed"));

        Path listRootJar = writePluginWithClasses("list-yaml.jar", "- just\n- a list\n",
                classes("com/example/Main", TestPluginJar.simpleClass("com/example/Main")));
        ScanReport listReport = scanner(ScanLimits.defaults(), null, null).scan(listRootJar);
        assertTrue(hasFinding(listReport, "metadata.malformed"));
        assertEquals("", listReport.metadata().name());

        Path noMetadataJar = writePluginWithClasses("no-metadata.jar", null,
                classes("com/example/Main", TestPluginJar.simpleClass("com/example/Main")));
        ScanReport noMetaReport = scanner(ScanLimits.defaults(), null, null).scan(noMetadataJar);
        Finding missing = findingsOfKind(noMetaReport, "metadata.missing").get(0);
        assertEquals(FindingCategory.CONFIRMED_INCOMPATIBLE, missing.category());
        assertEquals(ScanReport.STATUS_INCOMPATIBILITY_DETECTED, noMetaReport.compatibilityStatus());
    }

    @Test
    void apiVersionAndMissingMetadataFieldsAreEvaluated() throws Exception {
        Path older = TestPluginJar.writeBasicPlugin(tempDir, "api-old.jar", "OldApi", "1.0", "1.21", null);
        ScanReport olderReport = scanner(ScanLimits.defaults(), null, null).scan(older);
        Finding olderFinding = findingsOfKind(olderReport, "metadata.api-version.older").get(0);
        assertEquals(FindingCategory.POTENTIAL_RISK, olderFinding.category());
        assertEquals(Severity.MEDIUM, olderFinding.severity());
        assertEquals(ScanReport.STATUS_REVIEW_REQUIRED, olderReport.compatibilityStatus());

        Path newer = TestPluginJar.writeBasicPlugin(tempDir, "api-new.jar", "NewApi", "1.0", "26.2", null);
        ScanReport newerReport = scanner(ScanLimits.defaults(), null, null).scan(newer);
        Finding newerFinding = findingsOfKind(newerReport, "metadata.api-version.newer").get(0);
        assertEquals(FindingCategory.CONFIRMED_INCOMPATIBLE, newerFinding.category());
        assertEquals(ScanReport.STATUS_INCOMPATIBILITY_DETECTED, newerReport.compatibilityStatus());

        Path noApi = TestPluginJar.writeBasicPlugin(tempDir, "api-none.jar", "NoApi", "1.0", null, null);
        ScanReport noApiReport = scanner(ScanLimits.defaults(), null, null).scan(noApi);
        Finding noApiFinding = findingsOfKind(noApiReport, "metadata.api-version.missing").get(0);
        assertEquals(FindingCategory.POTENTIAL_RISK, noApiFinding.category());
        assertEquals(Severity.LOW, noApiFinding.severity());

        Path badApi = TestPluginJar.writeBasicPlugin(tempDir, "api-bad.jar", "BadApi", "1.0", "abc", null);
        ScanReport badApiReport = scanner(ScanLimits.defaults(), null, null).scan(badApi);
        assertTrue(hasFinding(badApiReport, "metadata.api-version.unparseable"));
        assertEquals(FindingCategory.POTENTIAL_RISK, findingsOfKind(badApiReport, "metadata.api-version.unparseable").get(0).category());

        String minimal = "name: NoMain\nversion: '1.0'\n";
        Path missingFields = writePluginWithClasses("missing-main.jar", minimal,
                classes("com/example/Main", TestPluginJar.simpleClass("com/example/Main")));
        ScanReport missingReport = scanner(ScanLimits.defaults(), null, null).scan(missingFields);
        Finding missingField = findingsOfKind(missingReport, "metadata.missing-fields").get(0);
        assertEquals(FindingCategory.CONFIRMED_INCOMPATIBLE, missingField.category());
        assertTrue(missingField.detail().contains("main"));
    }

    @Test
    void targetClassIndexClassifiesApiNmsAndVersionedCraftBukkitReferences() throws Exception {
        byte[] dummy = new byte[]{1, 2, 3};
        Map<String, byte[]> targetEntries = new LinkedHashMap<>();
        targetEntries.put("org/bukkit/Bukkit.class", dummy);
        targetEntries.put("org/bukkit/Other.class", dummy);
        targetEntries.put("org/bukkit/craftbukkit/CraftServer.class", dummy);
        targetEntries.put("net/minecraft/server/level/ServerPlayer.class", dummy);
        Path targetJar = TestPluginJar.writeJar(tempDir.resolve("fake-target.jar"), targetEntries);

        byte[] refs = TestPluginJar.referencingClass("com/example/Refs",
                "org/bukkit/Other",
                "org/bukkit/MissingThing",
                "org/bukkit/craftbukkit/CraftServer",
                "org/bukkit/craftbukkit/v1_21_R5/CraftServer",
                "net/minecraft/server/level/ServerPlayer",
                "net/minecraft/server/level/EntityPlayer");
        Path jar = writePluginWithClasses("refs.jar", defaultYml("RefsPlugin", "26.1"),
                classes("com/example/Main", TestPluginJar.simpleClass("com/example/Main"),
                        "com/example/Refs", refs));

        ScanReport report = scanner(ScanLimits.defaults(), targetJar, null).scan(jar);
        assertTrue(report.targetServerIndex().startsWith("loaded"), report.targetServerIndex());
        References references = report.references();
        assertTrue(references.bukkitApi().contains("org.bukkit.Other"));
        assertTrue(references.bukkitApi().contains("org.bukkit.MissingThing"));
        assertTrue(references.bukkitApi().contains("org.bukkit.craftbukkit.CraftServer"));
        assertTrue(references.nmsTarget().contains("net.minecraft.server.level.ServerPlayer"));
        assertTrue(references.nmsLegacyOrMissing().contains("net.minecraft.server.level.EntityPlayer"));
        assertTrue(references.nmsLegacyOrMissing().contains("org.bukkit.craftbukkit.v1_21_R5.CraftServer") == false);
        assertTrue(references.craftBukkitVersioned().contains("org.bukkit.craftbukkit.v1_21_R5.CraftServer"));

        Finding missingApi = singleFinding(report, "com.example.Refs", "api.missing");
        assertEquals(FindingCategory.CONFIRMED_INCOMPATIBLE, missingApi.category());
        assertEquals(Severity.HIGH, missingApi.severity());
        assertTrue(missingApi.evidence().contains("org.bukkit.MissingThing"));
        assertFalse(missingApi.evidence().contains("org.bukkit.Other"));

        Finding legacy = singleFinding(report, "com.example.Refs", "legacy.reference");
        assertEquals(FindingCategory.NEEDS_DEDICATED_PATCH, legacy.category());
        assertTrue(legacy.detail().contains("EntityPlayer"));
        assertTrue(legacy.detail().contains("v1_21_R5"));
        assertEquals(ScanReport.STATUS_INCOMPATIBILITY_DETECTED, report.compatibilityStatus());

        // Same references, but the mapping probe can transform the class.
        MappingProbe transforming = bytes -> MappingProbeResult.transformed("issues=0; changes=2");
        ScanReport transformed = scanner(ScanLimits.defaults(), targetJar, transforming).scan(jar);
        Finding auto = singleFinding(transformed, "com.example.Refs", "mapping.transformable");
        assertEquals(FindingCategory.AUTO_TRANSFORMABLE, auto.category());
        assertEquals(Severity.LOW, auto.severity());
        // The missing API class is still a confirmed incompatibility.
        assertEquals(1, findingsOfKind(transformed, "api.missing").size());
    }

    @Test
    void mappingProbeOutcomesMapToExpectedCategories() throws Exception {
        byte[] legacyClass = TestPluginJar.referencingClass("com/example/Legacy",
                "org/bukkit/craftbukkit/v1_21_R5/CraftServer");
        Path jar = writePluginWithClasses("legacy.jar", defaultYml("LegacyPlugin", "26.1"),
                classes("com/example/Main", TestPluginJar.simpleClass("com/example/Main"),
                        "com/example/Legacy", legacyClass));
        byte[] before = Files.readAllBytes(jar);
        String shaBefore = hex(MessageDigest.getInstance("SHA-256").digest(before));

        ScanReport transformed = scanner(ScanLimits.defaults(), null, bytes -> MappingProbeResult.transformed("ok")).scan(jar);
        Finding auto = singleFinding(transformed, "com.example.Legacy", "mapping.transformable");
        assertEquals(FindingCategory.AUTO_TRANSFORMABLE, auto.category());
        assertEquals(ScanReport.STATUS_TRANSFORMATION_OR_PATCH_REQUIRED, transformed.compatibilityStatus());

        ScanReport needsPatch = scanner(ScanLimits.defaults(), null,
                bytes -> MappingProbeResult.unsupported("cannot remap invokedynamic bootstrap")).scan(jar);
        Finding patchFinding = singleFinding(needsPatch, "com.example.Legacy", "mapping.unsupported");
        assertEquals(FindingCategory.NEEDS_DEDICATED_PATCH, patchFinding.category());
        assertEquals(Severity.HIGH, patchFinding.severity());

        ScanReport unfixable = scanner(ScanLimits.defaults(), null,
                bytes -> MappingProbeResult.unsupported("unfixable: unsafe native call")).scan(jar);
        Finding unsafeFinding = singleFinding(unfixable, "com.example.Legacy", "mapping.unsupported");
        assertEquals(FindingCategory.UNSAFE_UNFIXABLE, unsafeFinding.category());

        ScanReport unchanged = scanner(ScanLimits.defaults(), null,
                bytes -> MappingProbeResult.unchanged("no changes applied")).scan(jar);
        Finding unchangedFinding = singleFinding(unchanged, "com.example.Legacy", "mapping.unchanged");
        assertEquals(FindingCategory.NEEDS_DEDICATED_PATCH, unchangedFinding.category());

        ScanReport nullResult = scanner(ScanLimits.defaults(), null, bytes -> null).scan(jar);
        // A probe returning null is treated as unavailable, which is never mistaken for a successful remap.
        Finding nullFinding = singleFinding(nullResult, "com.example.Legacy", "legacy.reference");
        assertEquals(FindingCategory.NEEDS_DEDICATED_PATCH, nullFinding.category());

        ScanReport throwing = scanner(ScanLimits.defaults(), null, bytes -> {
            throw new IllegalStateException("boom");
        }).scan(jar);
        Finding throwFinding = singleFinding(throwing, "com.example.Legacy", "mapping.unsupported");
        assertEquals(FindingCategory.NEEDS_DEDICATED_PATCH, throwFinding.category());
        assertTrue(throwFinding.detail().contains("mapping probe error"));

        // The original plugin jar was never modified by any scan.
        byte[] after = Files.readAllBytes(jar);
        assertTrue(java.util.Arrays.equals(before, after));
        assertEquals(shaBefore, hex(MessageDigest.getInstance("SHA-256").digest(after)));
    }

    @Test
    void reflectionClassificationHonorsViaReflectionGuidance() throws Exception {
        MappingProbe mapper = new MappingProbe() {
            @Override
            public MappingProbeResult probeClass(byte[] classBytes) {
                return MappingProbeResult.notAvailable("test probe does not remap classes");
            }

            @Override
            public boolean supportsClassNameMapping() {
                return true;
            }

            @Override
            public Optional<String> mapClassName(String internalName) {
                if ("net/minecraft/server/level/EntityPlayer".equals(internalName)) {
                    return Optional.of("net/minecraft/server/level/ServerPlayer");
                }
                return Optional.empty();
            }
        };

        byte[] forNameLegacy = TestPluginJar.classForNameConstantClass("ref/ForNameLegacy",
                "net.minecraft.server.level.EntityPlayer");
        byte[] loadClassLegacy = TestPluginJar.classLoaderLoadClassConstantClass("ref/LoadClassLegacy",
                "org.bukkit.craftbukkit.v1_21_R5.CraftServer");
        byte[] forNamePlain = TestPluginJar.classForNameConstantClass("ref/ForNamePlain",
                "com.example.Helper");
        byte[] dynamicLoad = TestPluginJar.classForNameDynamicClass("ref/DynamicLoad");
        byte[] memberPlain = TestPluginJar.getFieldReflectionClass("ref/MemberPlain", "org/bukkit/Bukkit", "someField");
        // Legacy string constant in the same class gives the member lookup a legacy context.
        byte[] memberLegacy = TestPluginJar.buildClass("ref/MemberLegacy", TestPluginJar.JAVA_25_MAJOR, cw -> {
            TestPluginJar.addStaticMethod(cw, "reflect", "()V", mv -> {
                mv.visitLdcInsn(org.objectweb.asm.Type.getObjectType("org/bukkit/Bukkit"));
                mv.visitLdcInsn("getHandle");
                mv.visitInsn(org.objectweb.asm.Opcodes.ICONST_0);
                mv.visitTypeInsn(org.objectweb.asm.Opcodes.ANEWARRAY, "java/lang/Class");
                mv.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getDeclaredMethod",
                        "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", false);
                mv.visitInsn(org.objectweb.asm.Opcodes.POP);
            });
            TestPluginJar.addStaticMethod(cw, "legacyVersion", "()V", mv -> {
                mv.visitLdcInsn("org.bukkit.craftbukkit.v1_21_R5.CraftServer");
                mv.visitInsn(org.objectweb.asm.Opcodes.POP);
            });
        });
        byte[] handles = TestPluginJar.methodHandlesClass("ref/HandlesUser");
        byte[] unsafe = TestPluginJar.bukkitUnsafeClass("ref/UnsafeUser");
        byte[] magic = TestPluginJar.craftMagicNumbersClass("ref/CraftMagicUser");

        Path jar = writePluginWithClasses("reflection.jar", defaultYml("ReflectionPlugin", "26.1"),
                classes("com/example/Main", TestPluginJar.simpleClass("com/example/Main"),
                        "ref/ForNameLegacy", forNameLegacy,
                        "ref/LoadClassLegacy", loadClassLegacy,
                        "ref/ForNamePlain", forNamePlain,
                        "ref/DynamicLoad", dynamicLoad,
                        "ref/MemberPlain", memberPlain,
                        "ref/MemberLegacy", memberLegacy,
                        "ref/HandlesUser", handles,
                        "ref/UnsafeUser", unsafe,
                        "ref/CraftMagicUser", magic));

        ScanReport report = scanner(ScanLimits.defaults(), null, mapper).scan(jar);

        // Class.forName/loadClass with exact legacy class-name constants: AUTO_TRANSFORMABLE via ViaReflection.
        Finding forName = singleFinding(report, "ref.ForNameLegacy", "reflection.class-name-remap");
        assertEquals(FindingCategory.AUTO_TRANSFORMABLE, forName.category());
        assertTrue(forName.evidence().contains("Class.forName"));
        assertTrue(forName.detail().contains("ServerPlayer"));
        Finding loadClass = singleFinding(report, "ref.LoadClassLegacy", "reflection.class-name-remap");
        assertEquals(FindingCategory.AUTO_TRANSFORMABLE, loadClass.category());
        assertTrue(loadClass.evidence().contains("loadClass"));

        // Authoritative mapper says com.example.Helper is not legacy: no finding for that class.
        assertTrue(findingsOfClass(report, "ref.ForNamePlain").isEmpty(),
                () -> findingsOfClass(report, "ref.ForNamePlain").toString());

        // Dynamic class loading is a risk, not auto-fixable.
        Finding dynamic = singleFinding(report, "ref.DynamicLoad", "reflection.dynamic-class-load");
        assertEquals(FindingCategory.POTENTIAL_RISK, dynamic.category());
        assertEquals(Severity.MEDIUM, dynamic.severity());

        // Method/field reflection is never auto-fixable.
        Finding plain = singleFinding(report, "ref.MemberPlain", "reflection.member-lookup");
        assertEquals(FindingCategory.POTENTIAL_RISK, plain.category());
        assertTrue(plain.evidence().contains("someField"));
        Finding legacy = singleFinding(report, "ref.MemberLegacy", "reflection.member-lookup");
        assertEquals(FindingCategory.NEEDS_DEDICATED_PATCH, legacy.category());
        assertEquals(Severity.HIGH, legacy.severity());
        assertTrue(legacy.evidence().contains("getHandle"));

        Finding handlesFinding = singleFinding(report, "ref.HandlesUser", "reflection.method-handles");
        assertEquals(FindingCategory.POTENTIAL_RISK, handlesFinding.category());
        Finding unsafeFinding = singleFinding(report, "ref.UnsafeUser", "reflection.bukkit-unsafe");
        assertEquals(FindingCategory.POTENTIAL_RISK, unsafeFinding.category());
        Finding magicFinding = singleFinding(report, "ref.CraftMagicUser", "reflection.craft-magic-numbers");
        assertEquals(FindingCategory.NEEDS_DEDICATED_PATCH, magicFinding.category());

        for (Finding f : report.findings()) {
            boolean reflectionMember = f.kind().startsWith("reflection.member-lookup")
                    || f.kind().startsWith("reflection.method-handles")
                    || f.kind().startsWith("reflection.bukkit-unsafe")
                    || f.kind().startsWith("reflection.craft-magic-numbers")
                    || f.kind().startsWith("reflection.unsafe")
                    || f.kind().startsWith("reflection.dynamic-class-load");
            if (reflectionMember) {
                assertFalse(f.category() == FindingCategory.AUTO_TRANSFORMABLE,
                        () -> "non-auto reflection must not be claimed auto-fixable: " + f);
            }
        }
        assertTrue(report.references().reflectionHints().stream()
                .anyMatch(h -> h.kind().equals("class-load-remappable")));
        assertTrue(report.references().reflectionHints().stream()
                .anyMatch(h -> h.kind().equals("reflection-member")));
    }

    @Test
    void classNameMappingConfirmsLegacyOnlyWhenAuthoritative() throws Exception {
        // No engine available, no target index: structural legacy names are still recognized.
        Path jar = writePluginWithClasses("forname.jar", defaultYml("ForNamePlugin", "26.1"),
                classes("com/example/Main", TestPluginJar.simpleClass("com/example/Main"),
                        "ref/ForNameLegacy", TestPluginJar.classForNameConstantClass("ref/ForNameLegacy",
                                "net.minecraft.server.level.EntityPlayer"),
                        "ref/ForNameTargetNms", TestPluginJar.classForNameConstantClass("ref/ForNameTargetNms",
                                "net.minecraft.server.level.ServerPlayer")));

        ScanReport heuristic = scanner(ScanLimits.defaults(), null, null).scan(jar);
        assertTrue(findingsOfClass(heuristic, "ref.ForNameLegacy").stream()
                .anyMatch(f -> f.kind().equals("reflection.class-name-remap") && f.category() == FindingCategory.AUTO_TRANSFORMABLE));
        // Without index/mapper, ServerPlayer is not in the legacy basename set, so it is not falsely called auto-remappable.
        // With the authoritative mapper saying it is unknown, it becomes a needs-patch NMS reflection risk.
        MappingProbe authoritativeEmpty = new MappingProbe() {
            @Override
            public MappingProbeResult probeClass(byte[] classBytes) {
                return MappingProbeResult.notAvailable("test");
            }

            @Override
            public boolean supportsClassNameMapping() {
                return true;
            }

            @Override
            public Optional<String> mapClassName(String internalName) {
                if ("net/minecraft/server/level/EntityPlayer".equals(internalName)) {
                    return Optional.of("net/minecraft/server/level/ServerPlayer");
                }
                return Optional.empty();
            }
        };
        // Fake target index that contains ServerPlayer (and the legacy EntityPlayer is absent).
        Map<String, byte[]> targetEntries = new LinkedHashMap<>();
        targetEntries.put("net/minecraft/server/level/ServerPlayer.class", new byte[]{1});
        Path targetJar = TestPluginJar.writeJar(tempDir.resolve("target.jar"), targetEntries);
        ScanReport indexed = scanner(ScanLimits.defaults(), targetJar, authoritativeEmpty).scan(jar);
        Finding legacy = singleFinding(indexed, "ref.ForNameLegacy", "reflection.class-name-remap");
        assertEquals(FindingCategory.AUTO_TRANSFORMABLE, legacy.category());
        assertTrue(findingsOfClass(indexed, "ref.ForNameTargetNms").isEmpty(),
                () -> findingsOfClass(indexed, "ref.ForNameTargetNms").toString());

        // Without the mapper, target-index membership marks ServerPlayer as a current NMS name (not legacy).
        ScanReport heuristicWithIndex = scanner(ScanLimits.defaults(), targetJar, null).scan(jar);
        assertTrue(findingsOfClass(heuristicWithIndex, "ref.ForNameTargetNms").isEmpty());
        assertEquals(FindingCategory.AUTO_TRANSFORMABLE,
                singleFinding(heuristicWithIndex, "ref.ForNameLegacy", "reflection.class-name-remap").category());
    }

    @Test
    void versionHintsAreReportedAndNeverFailTheScan() throws Exception {
        byte[] oldVersion = TestPluginJar.stringMethodClass("ver/OldString", "check", "1.20.4-R0.1-SNAPSHOT");
        byte[] versionCall = TestPluginJar.bukkitVersionCallClass("ver/ApiCall");
        byte[] harmless = TestPluginJar.stringMethodClass("ver/Harmless", "check", "hello world");

        Path jar = writePluginWithClasses("versions.jar", TestPluginJar.pluginYml("VersionPlugin", "1.0.0", "com.example.Main", "1.21"),
                classes("com/example/Main", TestPluginJar.simpleClass("com/example/Main"),
                        "ver/OldString", oldVersion,
                        "ver/ApiCall", versionCall,
                        "ver/Harmless", harmless));

        ScanReport report = scanner(ScanLimits.defaults(), null, null).scan(jar);

        Finding oldString = singleFinding(report, "ver.OldString", "version.check.string");
        assertEquals(FindingCategory.POTENTIAL_RISK, oldString.category());
        assertEquals(Severity.MEDIUM, oldString.severity());
        assertTrue(oldString.location().contains("#check()V"));
        assertTrue(oldString.evidence().contains("1.20.4-R0.1-SNAPSHOT"));

        Finding apiCall = singleFinding(report, "ver.ApiCall", "version.check.api");
        assertEquals(FindingCategory.POTENTIAL_RISK, apiCall.category());
        assertEquals(Severity.MEDIUM, apiCall.severity());
        assertTrue(apiCall.detail().contains("getBukkitVersion"));

        assertTrue(findingsOfClass(report, "ver.Harmless").isEmpty());
        assertTrue(findingsOfKind(report, "metadata.api-version.older").size() == 1);
        assertTrue(report.references().versionCheckHints().stream()
                .anyMatch(h -> h.kind().equals("version-string") && h.target().equals("1.20.4-R0.1-SNAPSHOT")));
        assertTrue(report.references().versionCheckHints().stream()
                .anyMatch(h -> h.kind().equals("version-method") && h.target().equals("org.bukkit.Bukkit#getBukkitVersion")));
        assertEquals(ScanReport.STATUS_REVIEW_REQUIRED, report.compatibilityStatus());
    }

    @Test
    void defaultConstructorScannerWorksOnSyntheticJar() throws Exception {
        Path jar = TestPluginJar.writeBasicPlugin(tempDir, "default.jar", "DefaultPlugin", "1.0", "26.1", null);
        ScanReport report = new ViaScanner().scan(jar);
        assertTrue(report.scanned());
        assertEquals("DefaultPlugin", report.metadata().name());
        assertEquals(1, report.classCount());
        assertNotNull(report.compatibilityStatus());
        assertTrue(report.mappingProbe().contains("available") || report.mappingProbe().contains("custom"));
        assertNotNull(report.summary());
    }

    private static String hex(byte[] digest) {
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
