package viaplugin.mapping;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Regression tests for the vpm-3 multi-source package (1.21.8 / 1.21.9 / 1.21.10 / 1.21.11). */
class MappingMultiVersionTest {
    private static final MappingEngine ENGINE = MappingEngine.loadBundled();

    private static byte[] classWithToken(String token, String callOwner, String callName, String callDesc) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "test/Multi", null, "java/lang/Object", null);
        // A field referencing the versioned CraftBukkit class embeds the token in the constant pool.
        cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "server",
                "Lorg/bukkit/craftbukkit/" + token + "/CraftServer;", null, null).visitEnd();
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "probe",
                "(L" + callOwner + ";)I", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, callOwner, callName, callDesc, false);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static List<String> invokedTargets(byte[] bytes) {
        List<String> out = new ArrayList<>();
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
                        out.add(owner + "#" + name + descriptor);
                    }
                };
            }
        }, 0);
        return out;
    }

    @Test
    void everyPublishedConflictIsRejectedWithoutSourceEvidence() throws Exception {
        var entries = com.google.gson.JsonParser.parseString(java.nio.file.Files.readString(
                java.nio.file.Path.of("src/main/resources/mappings/conflicts.json")))
                .getAsJsonObject().getAsJsonArray("conflicts");
        assertEquals(8980, entries.size());
        MappingResolver resolver = new MappingResolver(MappingData.load());
        for (var entry : entries) {
            String key = entry.getAsJsonObject().get("key").getAsString();
            int hash = key.indexOf('#');
            int space = key.indexOf(' ');
            RemapIssue issue = hash < 0 ? resolver.resolveClass(key).issue
                    : resolver.resolveMember(key.substring(0, hash), key.substring(hash + 3, space),
                            key.substring(space + 1), key.charAt(hash + 1) == 'm').issue;
            org.junit.jupiter.api.Assertions.assertNotNull(issue, key);
        }
    }

    @Test
    void stringLiteralCannotSelectAnAdapter() {
        byte[] original = classWithToken("v1_21_R5", "net/minecraft/world/item/ItemStack", "M", "()I");
        ClassWriter writer = new ClassWriter(0);
        new ClassReader(original).accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override public org.objectweb.asm.FieldVisitor visitField(int access, String name, String desc,
                    String signature, Object value) {
                return super.visitField(access | Opcodes.ACC_FINAL, name, "Ljava/lang/String;", null, desc);
            }
        }, 0);
        assertEquals(RemapResult.Status.UNSUPPORTED, ENGINE.remapClass(writer.toByteArray()).status());
    }

    @Test
    void r6SharedSymbolResolvesWhen1219And12110Agree() {
        byte[] bytes = classWithToken("v1_21_R6", "net/minecraft/world/item/ItemStack", "M", "()I");
        RemapResult result = ENGINE.remapClass(bytes);
        assertEquals(RemapResult.Status.TRANSFORMED, result.status(),
                "R6 ItemStack.M()I should be agreed by 1.21.9 and 1.21.10; issues=" + result.issues());
        assertEquals(List.of("net/minecraft/world/item/ItemStack#getCount()I"), invokedTargets(result.bytes()));
    }

    @Test
    void r6ConflictingSymbolFailsClosedAndExplicitVersionSelectsTheRightTarget() {
        // 1.21.9: EntityItemFrame.y()I -> ItemFrame.getAnalogOutput()I
        // 1.21.10: EntityItemFrame.y()I -> ItemFrame.getRotation()I
        byte[] bytes = classWithToken("v1_21_R6",
                "net/minecraft/world/entity/decoration/EntityItemFrame", "y", "()I");

        RemapResult ambiguous = ENGINE.remapClass(bytes);
        assertEquals(RemapResult.Status.UNSUPPORTED, ambiguous.status());
        assertTrue(ambiguous.issues().stream().anyMatch(i -> i.kind().equals(RemapIssue.AMBIGUOUS_MAPPING)),
                "expected AMBIGUOUS_MAPPING, got " + ambiguous.issues());

        RemapResult r1219 = ENGINE.remapClass(bytes, "1.21.9");
        assertEquals(RemapResult.Status.TRANSFORMED, r1219.status(), "issues=" + r1219.issues());
        assertEquals(List.of("net/minecraft/world/entity/decoration/ItemFrame#getAnalogOutput()I"),
                invokedTargets(r1219.bytes()));

        RemapResult r12110 = ENGINE.remapClass(bytes, "1.21.10");
        assertEquals(RemapResult.Status.TRANSFORMED, r12110.status(), "issues=" + r12110.issues());
        assertEquals(List.of("net/minecraft/world/entity/decoration/ItemFrame#getRotation()I"),
                invokedTargets(r12110.bytes()));
    }

    @Test
    void allFourSourcesAreLoadedAndR6AliasesBothVersions() {
        assertEquals(List.of("1.21.8", "1.21.9", "1.21.10", "1.21.11"), ENGINE.sourceVersions());
        MappingData data = MappingData.load();
        assertNotNull(data.source("1.21.9"));
        assertNotNull(data.source("1.21.10"));
        assertNotNull(data.source("1.21.8"));
        assertNotNull(data.source("1.21.11"));
        assertEquals(2, data.sourcesForToken("v1_21_R6").size());
        assertEquals("1.21.9", data.sourcesForToken("v1_21_R6").get(0).version);
        assertEquals("1.21.10", data.sourcesForToken("v1_21_R6").get(1).version);
    }
}
