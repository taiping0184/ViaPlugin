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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression test for a real runtime failure found on Paper 26.1.2 (2026-12-15):
 * the 1.21.8 NMS fixture called {@code ItemStack.M()I} (1.21.8 Spigot name for
 * {@code getCount}); the engine previously interpreted {@code M} via the 1.21.11 mapping
 * ({@code getPopTime}) because the class also contained an unchanged target class reference.
 * A class that references versioned CraftBukkit classes must have all NMS/unversioned member
 * lookups locked to the matching source mapping.
 */
class MappingSourceVersionLockTest {
    private static final MappingEngine ENGINE = MappingEngine.loadBundled();

    /** Generates a class that references the given CraftBukkit token class and invokes targetMethod. */
    private static byte[] syntheticClass(String cbToken, String methodName, String methodDesc) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "test/SourceLock", null, "java/lang/Object", null);
        String cbClass = "org/bukkit/craftbukkit/" + cbToken + "/CraftServer";
        cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "server", "L" + cbClass + ";", null, null).visitEnd();
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "probe",
                "(Lnet/minecraft/world/item/ItemStack;)I", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "net/minecraft/world/item/ItemStack", methodName, methodDesc, false);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static List<String> invokeTargets(byte[] bytes) {
        List<String> out = new ArrayList<>();
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
                        if (owner.equals("net/minecraft/world/item/ItemStack")) {
                            out.add(name + descriptor);
                        }
                    }
                };
            }
        }, 0);
        return out;
    }

    @Test
    void itemStackMResolvesToGetCountFor1218ClassAndGetPopTimeFor1211Class() {
        // 1.21.8: M()I is getCount, N()I is getPlayerCount? On ItemStack, 1.21.8 M is getCount.
        byte[] class1218 = syntheticClass("v1_21_R5", "M", "()I");
        RemapResult r1218 = ENGINE.remapClass(class1218);
        assertEquals(RemapResult.Status.TRANSFORMED, r1218.status(), "issues=" + r1218.issues());
        assertEquals(List.of("getCount()I"), invokeTargets(r1218.bytes()),
                "1.21.8 class must resolve M()I to getCount, not 1.21.11's getPopTime; changes=" + r1218.changes());

        // 1.21.11: M()I is getPopTime, N()I is getCount.
        byte[] class1211 = syntheticClass("v1_21_R7", "M", "()I");
        RemapResult r1211 = ENGINE.remapClass(class1211);
        assertEquals(RemapResult.Status.TRANSFORMED, r1211.status(), "issues=" + r1211.issues());
        assertEquals(List.of("getPopTime()I"), invokeTargets(r1211.bytes()));

        byte[] class1211count = syntheticClass("v1_21_R7", "N", "()I");
        RemapResult r1211c = ENGINE.remapClass(class1211count);
        assertEquals(RemapResult.Status.TRANSFORMED, r1211c.status(), "issues=" + r1211c.issues());
        assertEquals(List.of("getCount()I"), invokeTargets(r1211c.bytes()));

        // 1.21.8: N()I is getPlayerCount on ItemStack? Actually for ItemStack 1.21.8 N is not a valid member;
        // the engine must not silently borrow the 1.21.11 mapping for N()I when locked to 1.21.8.
        byte[] class1218N = syntheticClass("v1_21_R5", "N", "()I");
        RemapResult r1218N = ENGINE.remapClass(class1218N);
        assertTrue(r1218N.status() == RemapResult.Status.UNSUPPORTED,
                "1.21.8 class using 1.21.11-only ItemStack.N()I must fail closed, got " + r1218N.status()
                        + " changes=" + r1218N.changes());
    }

    @Test
    void pluginWideHintLocksClassesWithoutVersionedCraftBukkitTokens() {
        // A pure-NMS/shared utility class has no CraftBukkit token of its own. Without a plugin-wide
        // hint, M()I would be interpreted as 1.21.11 getPopTime; with the 1.21.8 hint it must be getCount.
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "test/PureNms", null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "probe",
                "(Lnet/minecraft/world/item/ItemStack;)I", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "net/minecraft/world/item/ItemStack", "M", "()I", false);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        byte[] bytes = cw.toByteArray();

        RemapResult r1218 = ENGINE.remapClass(bytes, MappingEngine.SOURCE_HINT_1218);
        assertEquals(RemapResult.Status.TRANSFORMED, r1218.status(), "issues=" + r1218.issues());
        assertEquals(List.of("getCount()I"), invokeTargets(r1218.bytes()));

        RemapResult r1211 = ENGINE.remapClass(bytes, MappingEngine.SOURCE_HINT_12111);
        assertEquals(RemapResult.Status.TRANSFORMED, r1211.status(), "issues=" + r1211.issues());
        assertEquals(List.of("getPopTime()I"), invokeTargets(r1211.bytes()));

        // A versioned token inside the class still overrides the hint (mixed plugin safety).
        RemapResult override = ENGINE.remapClass(syntheticClass("v1_21_R5", "M", "()I"), MappingEngine.SOURCE_HINT_12111);
        assertEquals(RemapResult.Status.TRANSFORMED, override.status(), "issues=" + override.issues());
        assertEquals(List.of("getCount()I"), invokeTargets(override.bytes()));
    }

    @Test
    void real1218FixtureMapsItemStackCountToGetCount() throws Exception {
        java.nio.file.Path jar = java.nio.file.Path.of("test-fixtures", "plugins-built", "legacy-1.21.8-nms.jar");
        assertTrue(java.nio.file.Files.isRegularFile(jar), "fixture missing: " + jar);
        boolean found = false;
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(jar.toFile())) {
            for (var entry : java.util.Collections.list(zip.entries())) {
                if (!entry.getName().endsWith(".class")) {
                    continue;
                }
                byte[] bytes;
                try (var in = zip.getInputStream(entry)) {
                    bytes = in.readAllBytes();
                }
                RemapResult result = ENGINE.remapClass(bytes);
                if (result.status() == RemapResult.Status.TRANSFORMED) {
                    for (RemapChange change : result.changes()) {
                        if (change.fromOwner().equals("net/minecraft/world/item/ItemStack") && change.fromName().equals("M")) {
                            assertEquals("getCount", change.toName(),
                                    "1.21.8 ItemStack.M must map to getCount, got " + change);
                            found = true;
                        }
                        if (change.fromOwner().equals("net/minecraft/world/item/ItemStack")
                                && change.toName().equals("getPopTime")) {
                            throw new AssertionError("1.21.8 fixture was wrongly mapped to getPopTime: " + change);
                        }
                    }
                }
            }
        }
        assertTrue(found, "Expected an ItemStack.M -> getCount change in legacy-1.21.8-nms.jar");
    }
}
