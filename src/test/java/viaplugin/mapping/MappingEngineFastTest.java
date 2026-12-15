package viaplugin.mapping;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import viaplugin.core.ViaConstants;

/** Fast unit tests (no bytecode verification / class loading) for the mapping engine. */
class MappingEngineFastTest {
    private static MappingEngine engine;
    private static MappingResolver resolver;

    @BeforeAll
    static void setUp() {
        engine = MappingEngine.loadBundled();
        resolver = new MappingResolver(MappingData.load());
    }

    // ------------------------------------------------------------------ data / metadata

    @Test
    void loadsMetadataAndReportsStats() {
        assertEquals("vpm-3", engine.dataVersion());
        assertEquals(String.valueOf(ViaConstants.RULESET_VERSION), engine.rulesetVersion());
        MappingMetadata md = engine.metadata();
        assertEquals("vpm-3", md.dataVersion());
        assertEquals(3, md.formatVersion());
        assertEquals("1", md.rulesetVersion());
        assertEquals("26.1.2", md.targetServer());
        for (String role : List.of("target-server", "target-api", "source-1.21.11-server", "source-1.21.11-reobf",
                "source-1.21.8-server", "source-1.21.8-reobf")) {
            String sha = md.inputSha256().get(role);
            assertNotNull(sha, "missing sha256 for " + role);
            assertTrue(sha.matches("[0-9a-f]{64}"), "bad sha256 for " + role + ": " + sha);
        }
        MappingStats stats = engine.stats();
        assertEquals("vpm-3", stats.dataVersion());
        assertEquals(java.util.List.of("1.21.8", "1.21.9", "1.21.10", "1.21.11"), engine.sourceVersions());
        assertTrue(stats.sources().containsKey("1.21.9"));
        assertTrue(stats.sources().containsKey("1.21.10"));
        assertTrue(stats.targetClassCount() > 12_000, "target classes " + stats.targetClassCount());
        assertTrue(stats.targetMethodCount() > 100_000, "target methods " + stats.targetMethodCount());
        assertTrue(stats.targetFieldCount() > 20_000, "target fields " + stats.targetFieldCount());
        assertTrue(stats.sourceClassCount1111() > 7_000);
        assertTrue(stats.sourceClassCount112() > 7_000);
        assertTrue(stats.sourceMethodCount1111() > 40_000);
        assertTrue(stats.sourceMethodCount112() > 40_000);
        assertTrue(stats.toString().contains("targetClassCount"));
    }

    @Test
    void mapsLegacyClassNamesOnlyWhenTargetExists() {
        assertEquals(Optional.of("net/minecraft/server/level/ServerPlayer"),
                engine.mapClassName("net/minecraft/server/level/EntityPlayer"));
        assertEquals(Optional.of("net/minecraft/nbt/CompoundTag"),
                engine.mapClassName("net/minecraft/nbt/NBTTagCompound"));
        assertEquals(Optional.of("org/bukkit/craftbukkit/CraftServer"),
                engine.mapClassName("org/bukkit/craftbukkit/v1_21_R7/CraftServer"));
        assertEquals(Optional.of("org/bukkit/craftbukkit/CraftServer"),
                engine.mapClassName("org/bukkit/craftbukkit/v1_21_R5/CraftServer"));
        assertEquals(Optional.of("net/minecraft/server/level/ServerPlayer$RespawnConfig"),
                engine.mapClassName("net/minecraft/server/level/EntityPlayer$RespawnConfig"));

        // Target-existing classes must never be mapped.
        for (String existing : List.of("net/minecraft/server/level/ServerPlayer", "net/minecraft/nbt/CompoundTag",
                "org/bukkit/craftbukkit/CraftServer", "org/bukkit/Bukkit", "org/bukkit/entity/Player",
                "org/bukkit/craftbukkit/CraftGameRule", "java/lang/String", "javax/swing/JComponent",
                "viaplugin/paper/ViaPluginPlugin", "com/example/MyPlugin")) {
            assertEquals(Optional.empty(), engine.mapClassName(existing), "must stay unchanged: " + existing);
        }

        // Legacy mapping whose target is missing in 26.1.2 must not be returned.
        assertEquals(Optional.empty(), engine.mapClassName("net/minecraft/core/cauldron/CauldronInteraction$a"));
        assertEquals(Optional.empty(), engine.mapClassName("net/minecraft/DoesNotExist"));
        assertEquals(Optional.empty(), engine.mapClassName(""));
        assertEquals(Optional.empty(), engine.mapClassName(null));
    }

    @Test
    void versionedCraftBukkitNamesSelectTheirVersionSet() {
        // CraftGameRule exists only in the 1.21.11 mapping (v1_21_R7).
        assertEquals(Optional.of("org/bukkit/craftbukkit/CraftGameRule"),
                engine.mapClassName("org/bukkit/craftbukkit/v1_21_R7/CraftGameRule"));
        assertEquals(Optional.empty(), engine.mapClassName("org/bukkit/craftbukkit/v1_21_R5/CraftGameRule"));
        // CraftPortalEvent exists in the 1.21.8 mapping (v1_21_R5) but is absent from the 26.1.2 target.
        MappingResolver.ClassResolution r5 = resolver.resolveClass("org/bukkit/craftbukkit/v1_21_R5/event/CraftPortalEvent");
        assertNotNull(r5.issue);
        assertEquals(RemapIssue.MISSING_TARGET_CLASS, r5.issue.kind());
        MappingResolver.ClassResolution r7 = resolver.resolveClass("org/bukkit/craftbukkit/v1_21_R7/event/CraftPortalEvent");
        assertNotNull(r7.issue);
        assertEquals(RemapIssue.UNKNOWN_LEGACY_CLASS, r7.issue.kind());
        MappingResolver.ClassResolution r5only = resolver.resolveClass("org/bukkit/craftbukkit/v1_21_R5/CraftGameRule");
        assertEquals(RemapIssue.UNKNOWN_LEGACY_CLASS, r5only.issue.kind());
    }

    @Test
    void pureNmsWithConflictingSourceMappingsFailsClosedWithoutAHint() {
        // 1.21.11 maps this to DimensionType$CardinalLightType (missing in 26.1.2), while
        // 1.21.8/1.21.9/1.21.10 map it to DimensionType$MonsterSettings (present). With multiple
        // source versions loaded, an unversioned reference must not silently pick whichever target
        // happens to exist; it is ambiguous until the source version is established.
        MappingResolver.ClassResolution cr = resolver.resolveClass("net/minecraft/world/level/dimension/DimensionManager$a");
        assertNotNull(cr.issue);
        assertEquals(RemapIssue.AMBIGUOUS_MAPPING, cr.issue.kind());
        // Explicit source version hints resolve to their own version's target (or fail if missing).
        MappingResolver r112 = new MappingResolver(resolver.data(), resolver.data().source("1.21.8"));
        MappingResolver.ClassResolution cr112 = r112.resolveClass("net/minecraft/world/level/dimension/DimensionManager$a");
        assertNull(cr112.issue);
        assertEquals("net/minecraft/world/level/dimension/DimensionType$MonsterSettings", cr112.mapped);
        MappingResolver r1111 = new MappingResolver(resolver.data(), resolver.data().source("1.21.11"));
        MappingResolver.ClassResolution cr1111 = r1111.resolveClass("net/minecraft/world/level/dimension/DimensionManager$a");
        assertNotNull(cr1111.issue);
        assertEquals(RemapIssue.MISSING_TARGET_CLASS, cr1111.issue.kind());
    }

    @Test
    void mapsDottedClassNamesIncludingInnerClasses() {
        assertEquals(Optional.of("net.minecraft.nbt.CompoundTag"),
                engine.mapClassNameByDottedName("net.minecraft.nbt.NBTTagCompound"));
        assertEquals(Optional.of("net.minecraft.server.level.ServerPlayer$RespawnConfig"),
                engine.mapClassNameByDottedName("net.minecraft.server.level.EntityPlayer$RespawnConfig"));
        assertEquals(Optional.of("org.bukkit.craftbukkit.CraftServer"),
                engine.mapClassNameByDottedName("org.bukkit.craftbukkit.v1_21_R7.CraftServer"));
        assertEquals(Optional.empty(), engine.mapClassNameByDottedName("net.minecraft.server.level.ServerPlayer"));
        assertEquals(Optional.empty(), engine.mapClassNameByDottedName("java.lang.String"));
        assertEquals(Optional.empty(), engine.mapClassNameByDottedName("not a class"));
        assertEquals(Optional.empty(), engine.mapClassNameByDottedName(""));
        assertEquals(Optional.empty(), engine.mapClassNameByDottedName(null));
    }

    // ------------------------------------------------------------------ descriptor and member lookup

    @Test
    void remapsDescriptorsWithArraysPrimitivesAndObjects() {
        MappingResolver.DescResult r = resolver.remapDescriptor(
                "(Lnet/minecraft/nbt/NBTTagCompound;[Lnet/minecraft/server/level/EntityPlayer;I[[Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/nbt/NBTTagCompound;");
        assertNull(r.issue);
        assertEquals(
                "(Lnet/minecraft/nbt/CompoundTag;[Lnet/minecraft/server/level/ServerPlayer;I[[Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/nbt/CompoundTag;",
                r.mapped);
        MappingResolver.DescResult prim = resolver.remapDescriptor("(IJZD)V");
        assertNull(prim.issue);
        assertEquals("(IJZD)V", prim.mapped);
        MappingResolver.DescResult identity = resolver.remapDescriptor("(Ljava/lang/String;)Ljava/util/List;");
        assertNull(identity.issue);
        assertEquals("(Ljava/lang/String;)Ljava/util/List;", identity.mapped);
    }

    @Test
    void unresolvedTypesInDescriptorsProduceClassIssues() {
        MappingResolver.DescResult missing = resolver.remapDescriptor("(Lnet/minecraft/core/cauldron/CauldronInteraction$a;)V");
        assertNotNull(missing.issue);
        assertEquals(RemapIssue.MISSING_TARGET_CLASS, missing.issue.kind());
        assertEquals("net/minecraft/core/cauldron/CauldronInteraction$a", missing.issue.owner());

        MappingResolver.DescResult unknown = resolver.remapDescriptor("(Lnet/minecraft/NoSuchLegacyThing;)V");
        assertNotNull(unknown.issue);
        assertEquals(RemapIssue.UNKNOWN_LEGACY_CLASS, unknown.issue.kind());
        assertEquals("net/minecraft/NoSuchLegacyThing", unknown.issue.owner());
    }

    @Test
    void resolvesMappedMethodsFieldsInheritanceAndIdentityMembers() {
        MappingResolver resolver = new MappingResolver(MappingEngineFastTest.resolver.data(), MappingEngineFastTest.resolver.data().source1111);
        MappingResolver.MemberResolution stats = resolver.resolveMember(
                "net/minecraft/server/level/EntityPlayer", "K", "()Lnet/minecraft/stats/ServerStatisticManager;", true);
        assertNull(stats.issue);
        assertEquals("net/minecraft/server/level/ServerPlayer", stats.targetOwner);
        assertEquals("getStats", stats.targetName);
        assertEquals("()Lnet/minecraft/stats/ServerStatsCounter;", stats.targetDesc);

        // Inherited from net/minecraft/world/entity/Entity (spigot Entity): ad()V -> removeVehicle()V.
        MappingResolver.MemberResolution inherited = resolver.resolveMember(
                "net/minecraft/server/level/EntityPlayer", "ad", "()V", true);
        assertNull(inherited.issue);
        assertEquals("net/minecraft/server/level/ServerPlayer", inherited.targetOwner);
        assertEquals("removeVehicle", inherited.targetName);
        assertEquals("()V", inherited.targetDesc);

        // Field dJ:I -> containerCounter:I on ServerPlayer.
        MappingResolver.MemberResolution field = resolver.resolveMember(
                "net/minecraft/server/level/EntityPlayer", "dJ", "I", false);
        assertNull(field.issue);
        assertEquals("net/minecraft/server/level/ServerPlayer", field.targetOwner);
        assertEquals("containerCounter", field.targetName);
        assertEquals("I", field.targetDesc);

        // Unchanged member name: toString is omitted from reobf.tiny, found via target hierarchy/JDK.
        MappingResolver.MemberResolution toString = resolver.resolveMember(
                "net/minecraft/server/level/EntityPlayer", "toString", "()Ljava/lang/String;", true);
        assertNull(toString.issue);
        assertEquals("net/minecraft/server/level/ServerPlayer", toString.targetOwner);
        assertEquals("toString", toString.targetName);
        assertEquals("()Ljava/lang/String;", toString.targetDesc);

        // Constructor maps via descriptor only.
        MappingResolver.MemberResolution ctor = resolver.resolveMember(
                "net/minecraft/nbt/NBTTagCompound", "<init>", "()V", true);
        assertNull(ctor.issue);
        assertEquals("net/minecraft/nbt/CompoundTag", ctor.targetOwner);
        assertEquals("<init>", ctor.targetName);
        assertEquals("()V", ctor.targetDesc);
    }

    @Test
    void distinguishesMissingTargetFromUnknownLegacyMember() {
        // Mapping entry exists and points at ClampedNormalFloat.getMaxValue()F, which is absent in 26.1.2.
        MappingResolver.MemberResolution missingTarget = resolver.resolveMember(
                "net/minecraft/util/valueproviders/ClampedNormalFloat", "b", "()F", true);
        assertNotNull(missingTarget.issue);
        assertEquals(RemapIssue.MISSING_TARGET_MEMBER, missingTarget.issue.kind());
        assertTrue(missingTarget.issue.message().contains("getMaxValue"));

        // No mapping entry and no target member.
        MappingResolver.MemberResolution unknown = resolver.resolveMember(
                "net/minecraft/server/level/EntityPlayer", "zzzNotAMethod", "()V", true);
        assertNotNull(unknown.issue);
        assertEquals(RemapIssue.UNKNOWN_LEGACY_MEMBER, unknown.issue.kind());

        // Target-existing class with a missing member and no mapping entry.
        MappingResolver.MemberResolution missingApi = resolver.resolveMember(
                "org/bukkit/Bukkit", "zzzNoSuchApiMethod", "()V", true);
        assertNotNull(missingApi.issue);
        assertEquals(RemapIssue.UNKNOWN_LEGACY_MEMBER, missingApi.issue.kind());

        // Unknown legacy namespace class reference.
        MappingResolver.ClassResolution unknownClass = resolver.resolveClass("net/minecraft/server/level/NoSuchLegacyEntity");
        assertNotNull(unknownClass.issue);
        assertEquals(RemapIssue.UNKNOWN_LEGACY_CLASS, unknownClass.issue.kind());

        // Known legacy class mapped to a missing target class.
        MappingResolver.ClassResolution missingClass = resolver.resolveClass("net/minecraft/core/cauldron/CauldronInteraction$a");
        assertNotNull(missingClass.issue);
        assertEquals(RemapIssue.MISSING_TARGET_CLASS, missingClass.issue.kind());
    }

    @Test
    void identityNamedClassCanStillUseLegacyMemberRenames() {
        // MinecraftServer has the same Spigot and Mojang class name, but some old method names were renamed.
        MappingResolver.ClassResolution cr = resolver.resolveClass("net/minecraft/server/MinecraftServer");
        assertNull(cr.issue);
        assertFalse(cr.legacyMapped); // already target

        // InlineBlockPosFormatFix.a(Typed)Typed is mapped to a synthetic lambda name that is absent in 26.1.2,
        // while EntityPlayer member handling is covered elsewhere; use a known identity class mapping:
        // MinecraftServer.acceptsFailure? Find an identity-class member mapping dynamically from data.
        MappingData data = resolver.data();
        MappingData.SourceClass sc = data.source1111.classes.get("net/minecraft/server/MinecraftServer");
        assertNotNull(sc);
        boolean checked = false;
        for (var e : sc.methods.entrySet()) {
            String key = e.getKey();
            int z = key.indexOf('\0');
            String spigotName = key.substring(0, z);
            String spigotDesc = key.substring(z + 1);
            MappingData.MemberTarget target = e.getValue();
            if (spigotName.startsWith("<")) {
                continue;
            }
            MappingResolver.MemberResolution res = resolver.resolveMember(sc.spigot, spigotName, spigotDesc, true);
            if (res.issue == null && !res.targetName.equals(spigotName) && res.targetOwner.equals(sc.mojang)) {
                assertEquals(target.name(), res.targetName);
                assertEquals(target.desc(), res.targetDesc);
                checked = true;
                break;
            }
        }
        assertTrue(checked, "expected at least one resolvable renamed method on MinecraftServer");
    }

    // ------------------------------------------------------------------ synthetic class remapping (fast)

    @Test
    void remapsSyntheticLegacyClassAndIsIdempotent() {
        byte[] input = syntheticClass("com/example/SimpleLegacy", "run",
                "(Ljava/lang/Object;)Ljava/lang/Object;", mv -> {
                    mv.visitVarInsn(Opcodes.ALOAD, 0);
                    mv.visitTypeInsn(Opcodes.CHECKCAST, "net/minecraft/server/level/EntityPlayer");
                    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "net/minecraft/server/level/EntityPlayer", "K",
                            "()Lnet/minecraft/stats/ServerStatisticManager;", false);
                    mv.visitInsn(Opcodes.ARETURN);
                });
        byte[] copy = input.clone();

        assertEquals(RemapResult.Status.UNSUPPORTED, engine.remapClass(input).status());
        RemapResult result = engine.remapClass(input, "1.21.11");
        assertEquals(RemapResult.Status.TRANSFORMED, result.status());
        assertTrue(result.issues().isEmpty());
        assertTrue(result.changes().stream().anyMatch(c -> c.kind().equals("CLASS")
                && c.fromOwner().equals("net/minecraft/server/level/EntityPlayer")
                && c.toOwner().equals("net/minecraft/server/level/ServerPlayer")));
        assertTrue(result.changes().stream().anyMatch(c -> c.kind().equals("METHOD")
                && c.fromName().equals("K") && c.toName().equals("getStats")
                && c.toOwner().equals("net/minecraft/server/level/ServerPlayer")));
        assertTrue(result.changes().stream().anyMatch(c -> c.kind().equals("CLASS")
                && c.fromOwner().equals("net/minecraft/stats/ServerStatisticManager")
                && c.toOwner().equals("net/minecraft/stats/ServerStatsCounter")));
        String text = new String(result.bytes(), StandardCharsets.ISO_8859_1);
        assertTrue(text.contains("net/minecraft/server/level/ServerPlayer"));
        assertTrue(text.contains("getStats"));
        assertTrue(text.contains("net/minecraft/stats/ServerStatsCounter"));
        assertFalse(text.contains("EntityPlayer"));
        assertFalse(text.contains("ServerStatisticManager"));

        // Input array must not have been mutated.
        org.junit.jupiter.api.Assertions.assertArrayEquals(copy, input);

        // Idempotency: remapping transformed bytes returns UNCHANGED and identical bytes.
        RemapResult second = engine.remapClass(result.bytes());
        assertEquals(RemapResult.Status.UNCHANGED, second.status());
        assertTrue(second.issues().isEmpty());
        assertTrue(second.changes().isEmpty());
        assertSame(result.bytes(), second.bytes());
    }

    @Test
    void remapsConstructorsAndFieldsOnlyViaMapping() {
        byte[] ctor = syntheticClass("com/example/CtorLegacy", "make", "()Ljava/lang/Object;", mv -> {
            mv.visitTypeInsn(Opcodes.NEW, "net/minecraft/nbt/NBTTagCompound");
            mv.visitInsn(Opcodes.DUP);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "net/minecraft/nbt/NBTTagCompound", "<init>", "()V", false);
            mv.visitInsn(Opcodes.ARETURN);
        });
        RemapResult r1 = engine.remapClass(ctor);
        assertEquals(RemapResult.Status.TRANSFORMED, r1.status());
        String t1 = new String(r1.bytes(), StandardCharsets.ISO_8859_1);
        assertTrue(t1.contains("net/minecraft/nbt/CompoundTag"));
        assertTrue(t1.contains("<init>"));
        assertFalse(t1.contains("NBTTagCompound"));

        byte[] field = syntheticClass("com/example/FieldLegacy", "counter", "(Ljava/lang/Object;)I", mv -> {
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitTypeInsn(Opcodes.CHECKCAST, "net/minecraft/server/level/EntityPlayer");
            mv.visitFieldInsn(Opcodes.GETFIELD, "net/minecraft/server/level/EntityPlayer", "dJ", "I");
            mv.visitInsn(Opcodes.IRETURN);
        });
        RemapResult r2 = engine.remapClass(field, "1.21.11");
        assertEquals(RemapResult.Status.TRANSFORMED, r2.status());
        assertTrue(r2.changes().stream().anyMatch(c -> c.kind().equals("FIELD") && c.fromName().equals("dJ")
                && c.toName().equals("containerCounter")
                && c.toOwner().equals("net/minecraft/server/level/ServerPlayer")));
        String t2 = new String(r2.bytes(), StandardCharsets.ISO_8859_1);
        assertTrue(t2.contains("containerCounter"));
        assertFalse(t2.contains("dJ"));
    }

    @Test
    void unrelatedClassStaysUnchangedAndReturnsOriginalBytes() {
        byte[] input = syntheticClass("com/example/Unrelated", "run", "()V", mv -> {
            mv.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
            mv.visitInsn(Opcodes.DUP);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "()V", false);
            mv.visitLdcInsn("viaplugin");
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                    "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
            mv.visitInsn(Opcodes.POP);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/bukkit/Bukkit", "getServer",
                    "()Lorg/bukkit/Server;", false);
            mv.visitInsn(Opcodes.POP);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/example/OtherPluginClass", "helper", "()V", false);
            mv.visitInsn(Opcodes.RETURN);
        });
        byte[] copy = input.clone();
        RemapResult result = engine.remapClass(input);
        assertEquals(RemapResult.Status.UNCHANGED, result.status());
        assertTrue(result.issues().isEmpty());
        assertTrue(result.changes().isEmpty());
        assertSame(input, result.bytes());
        org.junit.jupiter.api.Assertions.assertArrayEquals(copy, input);
    }

    @Test
    void unsupportedMissingTargetClassReturnsOriginalBytes() {
        byte[] input = syntheticClass("com/example/MissingTargetClass", "run",
                "(Ljava/lang/Object;)Ljava/lang/Object;", mv -> {
                    mv.visitVarInsn(Opcodes.ALOAD, 0);
                    mv.visitTypeInsn(Opcodes.CHECKCAST, "net/minecraft/core/cauldron/CauldronInteraction$a");
                    mv.visitInsn(Opcodes.ARETURN);
                });
        byte[] copy = input.clone();
        RemapResult result = engine.remapClass(input);
        assertEquals(RemapResult.Status.UNSUPPORTED, result.status());
        assertSame(input, result.bytes());
        org.junit.jupiter.api.Assertions.assertArrayEquals(copy, input);
        assertTrue(result.changes().isEmpty());
        assertEquals(1, result.issues().size());
        assertEquals(RemapIssue.MISSING_TARGET_CLASS, result.issues().get(0).kind());
        assertEquals("net/minecraft/core/cauldron/CauldronInteraction$a", result.issues().get(0).owner());
    }

    @Test
    void unsupportedUnknownLegacyClassReturnsOriginalBytes() {
        byte[] input = syntheticClass("com/example/UnknownLegacyClass", "run",
                "(Ljava/lang/Object;)Ljava/lang/Object;", mv -> {
                    mv.visitVarInsn(Opcodes.ALOAD, 0);
                    mv.visitTypeInsn(Opcodes.CHECKCAST, "net/minecraft/server/level/NoSuchLegacyEntity");
                    mv.visitInsn(Opcodes.ARETURN);
                });
        RemapResult result = engine.remapClass(input);
        assertEquals(RemapResult.Status.UNSUPPORTED, result.status());
        assertSame(input, result.bytes());
        assertEquals(RemapIssue.UNKNOWN_LEGACY_CLASS, result.issues().get(0).kind());
    }

    @Test
    void unsupportedMissingTargetMemberReturnsOriginalBytes() {
        byte[] input = syntheticClass("com/example/MissingTargetMember", "run", "(Ljava/lang/Object;)F", mv -> {
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitTypeInsn(Opcodes.CHECKCAST, "net/minecraft/util/valueproviders/ClampedNormalFloat");
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "net/minecraft/util/valueproviders/ClampedNormalFloat", "b",
                    "()F", false);
            mv.visitInsn(Opcodes.FRETURN);
        });
        RemapResult result = engine.remapClass(input);
        assertEquals(RemapResult.Status.UNSUPPORTED, result.status());
        assertSame(input, result.bytes());
        assertEquals(1, result.issues().size());
        assertEquals(RemapIssue.MISSING_TARGET_MEMBER, result.issues().get(0).kind());
        assertEquals("b", result.issues().get(0).name());
    }

    @Test
    void unsupportedUnknownLegacyMemberReturnsOriginalBytes() {
        byte[] input = syntheticClass("com/example/UnknownLegacyMember", "run", "(Ljava/lang/Object;)V", mv -> {
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitTypeInsn(Opcodes.CHECKCAST, "net/minecraft/server/level/EntityPlayer");
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "net/minecraft/server/level/EntityPlayer", "zzzNotAMethod",
                    "()V", false);
            mv.visitInsn(Opcodes.RETURN);
        });
        RemapResult result = engine.remapClass(input);
        assertEquals(RemapResult.Status.UNSUPPORTED, result.status());
        assertSame(input, result.bytes());
        assertEquals(RemapIssue.UNKNOWN_LEGACY_MEMBER, result.issues().get(0).kind());
    }

    @Test
    void remappingIsAllOrNothingPerClass() {
        byte[] input = syntheticClass("com/example/MixedLegacy", "run",
                "(Ljava/lang/Object;)Ljava/lang/Object;", mv -> {
                    mv.visitVarInsn(Opcodes.ALOAD, 0);
                    mv.visitTypeInsn(Opcodes.CHECKCAST, "net/minecraft/server/level/EntityPlayer");
                    mv.visitInsn(Opcodes.DUP);
                    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "net/minecraft/server/level/EntityPlayer", "K",
                            "()Lnet/minecraft/stats/ServerStatisticManager;", false);
                    mv.visitInsn(Opcodes.POP);
                    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "net/minecraft/server/level/EntityPlayer", "zzzNotAMethod",
                            "()V", false);
                    mv.visitInsn(Opcodes.ARETURN);
                });
        byte[] copy = input.clone();
        RemapResult result = engine.remapClass(input);
        assertEquals(RemapResult.Status.UNSUPPORTED, result.status());
        assertSame(input, result.bytes());
        org.junit.jupiter.api.Assertions.assertArrayEquals(copy, input);
        assertTrue(result.changes().isEmpty(), "no changes may be reported for an unsupported class");
        assertFalse(result.issues().isEmpty());
        assertTrue(result.issues().stream().anyMatch(i -> i.kind().equals(RemapIssue.UNKNOWN_LEGACY_MEMBER)));
    }

    @Test
    void invalidClassBytesReturnUnsupportedWithInvalidClassIssue() {
        byte[] bogus = new byte[] {1, 2, 3, 4, 5};
        byte[] copy = bogus.clone();
        RemapResult result = engine.remapClass(bogus);
        assertEquals(RemapResult.Status.UNSUPPORTED, result.status());
        assertSame(bogus, result.bytes());
        org.junit.jupiter.api.Assertions.assertArrayEquals(copy, bogus);
        assertEquals(RemapIssue.INVALID_CLASS, result.issues().get(0).kind());
    }

    @Test
    void statsCountRemapCallsByStatus() {
        MappingStats before = engine.stats();
        RemapResult unchanged = engine.remapClass(syntheticClass("com/example/StatsUnchanged", "m", "()V",
                mv -> mv.visitInsn(Opcodes.RETURN)));
        assertEquals(RemapResult.Status.UNCHANGED, unchanged.status());
        RemapResult unsupported = engine.remapClass(new byte[] {0});
        assertEquals(RemapResult.Status.UNSUPPORTED, unsupported.status());
        MappingStats after = engine.stats();
        assertEquals(before.remapCalls() + 2, after.remapCalls());
        assertEquals(before.unchangedClasses() + 1, after.unchangedClasses());
        assertEquals(before.unsupportedClasses() + 1, after.unsupportedClasses());
        assertEquals(before.transformedClasses(), after.transformedClasses());
    }

    // ------------------------------------------------------------------ helpers

    private static byte[] syntheticClass(String internalName, String methodName, String methodDesc,
            Consumer<MethodVisitor> body) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, methodName, methodDesc, null, null);
        mv.visitCode();
        body.accept(mv);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }
}
