package viaplugin.mapping;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static viaplugin.mapping.MappingTestSupport.assertNoLegacyNames;
import static viaplugin.mapping.MappingTestSupport.assertVerified;
import static viaplugin.mapping.MappingTestSupport.latin1;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import viaplugin.mapping.MappingTestSupport.MemoryClassLoader;

/** Bytecode verification tests: ASM CheckClassAdapter + in-memory ClassLoader execution. */
@Tag("bytecode")
class MappingEngineBytecodeTest {
    private static MappingEngine engine;

    @BeforeAll
    static void setUp() {
        engine = MappingEngine.loadBundled();
    }

    @Test
    void richLegacyClassRemapsConsistentlyAndExecutesAgainstTargetStubs() throws Exception {
        byte[] input = buildRichLegacyClass();
        RemapResult result = engine.remapClass(input, "1.21.11");
        assertEquals(RemapResult.Status.TRANSFORMED, result.status(), issuesText(result));
        assertTrue(result.issues().isEmpty());

        String text = latin1(result.bytes());
        assertTrue(text.contains("net/minecraft/server/level/ServerPlayer"));
        assertTrue(text.contains("net/minecraft/stats/ServerStatsCounter"));
        assertTrue(text.contains("net/minecraft/nbt/CompoundTag"));
        assertTrue(text.contains("getStats"));
        assertTrue(text.contains("removeVehicle"));
        assertTrue(text.contains("containerCounter"));
        assertNoLegacyNames(text, "RichLegacy", "EntityPlayer", "NBTTagCompound", "ServerStatisticManager");

        // Generic signature and annotation class value must be remapped too.
        AtomicReference<String> fieldSignature = new AtomicReference<>();
        AtomicReference<Object> annotationValue = new AtomicReference<>();
        new ClassReader(result.bytes()).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public FieldVisitor visitField(int access, String name, String descriptor, String signature,
                    Object value) {
                if (name.equals("map")) {
                    fieldSignature.set(signature);
                }
                return null;
            }

            @Override
            public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                return new AnnotationVisitor(Opcodes.ASM9) {
                    @Override
                    public void visit(String name, Object value) {
                        if (name.equals("value")) {
                            annotationValue.set(value);
                        }
                    }
                };
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        assertEquals("Ljava/util/Map<Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/nbt/CompoundTag;>;",
                fieldSignature.get());
        assertTrue(annotationValue.get() instanceof Type, "annotation value should be a Type: "
                + annotationValue.get());
        assertEquals("net/minecraft/server/level/ServerPlayer",
                ((Type) annotationValue.get()).getInternalName());

        // Changes should mention class, method, field and inherited-method remaps.
        assertTrue(result.changes().stream().anyMatch(c -> c.kind().equals("METHOD") && c.fromName().equals("K")
                && c.toName().equals("getStats") && c.toOwner().equals("net/minecraft/server/level/ServerPlayer")));
        assertTrue(result.changes().stream().anyMatch(c -> c.kind().equals("FIELD") && c.fromName().equals("dJ")
                && c.toName().equals("containerCounter")));
        assertTrue(result.changes().stream().anyMatch(c -> c.kind().equals("METHOD") && c.fromName().equals("ad")
                && c.toName().equals("removeVehicle")
                && c.toOwner().equals("net/minecraft/server/level/ServerPlayer")));

        MemoryClassLoader loader = new MemoryClassLoader();
        MappingTestSupport.installTargetStubs(loader);
        loader.add("com/example/RichLegacy", result.bytes());
        assertVerified(result.bytes(), loader, "RichLegacy");

        Class<?> rich = Class.forName("com.example.RichLegacy", true, loader);
        Method run = rich.getMethod("run", Object.class);
        Class<?> playerClass = loader.loadClass("net.minecraft.server.level.ServerPlayer");
        Object player = playerClass.getConstructor().newInstance();
        Object value = run.invoke(null, player);
        assertNotNull(value);
        assertEquals("net.minecraft.stats.ServerStatsCounter", value.getClass().getName());
        // The null branch also exercises the remapped stack-map frame (EntityPlayer -> ServerPlayer).
        assertNull(run.invoke(null, new Object[] {null}));

        // Idempotency on the transformed bytes, including frames/signatures/annotations.
        RemapResult second = engine.remapClass(result.bytes());
        assertEquals(RemapResult.Status.UNCHANGED, second.status());
        assertTrue(second.changes().isEmpty());
        assertTrue(second.issues().isEmpty());
    }

    @Test
    void invokedynamicLambdaBootstrapHandleAndArgsAreRemappedAndExecutable() throws Exception {
        byte[] fnInterface = buildLambdaInterface();
        byte[] lambdaClass = buildLambdaClass();

        RemapResult fnResult = engine.remapClass(fnInterface);
        assertEquals(RemapResult.Status.TRANSFORMED, fnResult.status(), issuesText(fnResult));
        RemapResult lambdaResult = engine.remapClass(lambdaClass, "1.21.11");
        assertEquals(RemapResult.Status.TRANSFORMED, lambdaResult.status(), issuesText(lambdaResult));

        String fnText = latin1(fnResult.bytes());
        String lambdaText = latin1(lambdaResult.bytes());
        assertNoLegacyNames(fnText, "LegacyFn", "EntityPlayer");
        assertNoLegacyNames(lambdaText, "LambdaLegacy", "EntityPlayer", "ServerStatisticManager");
        assertTrue(fnText.contains("(Lnet/minecraft/server/level/ServerPlayer;)Ljava/lang/Object;"));
        assertTrue(lambdaText.contains("java/lang/invoke/LambdaMetafactory"));
        assertTrue(lambdaText.contains("(Lnet/minecraft/server/level/ServerPlayer;)Ljava/lang/Object;"));
        assertTrue(lambdaText.contains("getStats"));
        assertTrue(lambdaText.contains("ServerStatsCounter"));
        // The bootstrap argument descriptor and the implementation handle descriptor must both be mapped.
        assertFalse(lambdaText.contains("(Lnet/minecraft/server/level/EntityPlayer;)"));
        assertTrue(lambdaResult.changes().stream().anyMatch(c -> c.kind().equals("CLASS")
                && c.fromOwner().equals("net/minecraft/server/level/EntityPlayer")
                && c.toOwner().equals("net/minecraft/server/level/ServerPlayer")));

        MemoryClassLoader loader = new MemoryClassLoader();
        MappingTestSupport.installTargetStubs(loader);
        loader.add("com/example/LegacyFn", fnResult.bytes());
        loader.add("com/example/LambdaLegacy", lambdaResult.bytes());
        assertVerified(fnResult.bytes(), loader, "LegacyFn");
        assertVerified(lambdaResult.bytes(), loader, "LambdaLegacy");

        Class<?> fnClass = Class.forName("com.example.LegacyFn", true, loader);
        Class<?> lambda = Class.forName("com.example.LambdaLegacy", true, loader);
        Object fn = lambda.getMethod("make").invoke(null);
        assertNotNull(fn);
        assertTrue(fnClass.isInstance(fn));

        Class<?> playerClass = loader.loadClass("net.minecraft.server.level.ServerPlayer");
        Object player = playerClass.getConstructor().newInstance();
        Method apply = fnClass.getMethod("apply", playerClass);
        Object value = apply.invoke(fn, player);
        assertNotNull(value);
        assertEquals("net.minecraft.stats.ServerStatsCounter", value.getClass().getName());
    }

    @Test
    void versionedCraftBukkitReferenceRemapsToUnversionedTargetAndExecutes() throws Exception {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "com/example/CraftCall", null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "call",
                "(Ljava/lang/Object;)Ljava/lang/String;", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitTypeInsn(Opcodes.CHECKCAST, "org/bukkit/craftbukkit/v1_21_R7/CraftServer");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "org/bukkit/craftbukkit/v1_21_R7/CraftServer", "getName",
                "()Ljava/lang/String;", false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();

        RemapResult result = engine.remapClass(cw.toByteArray());
        assertEquals(RemapResult.Status.TRANSFORMED, result.status(), issuesText(result));
        String text = latin1(result.bytes());
        assertTrue(text.contains("org/bukkit/craftbukkit/CraftServer"));
        assertTrue(text.contains("getName"));
        assertNoLegacyNames(text, "CraftCall", "v1_21_R7");
        assertTrue(result.changes().stream().anyMatch(c -> c.kind().equals("CLASS")
                && c.fromOwner().equals("org/bukkit/craftbukkit/v1_21_R7/CraftServer")
                && c.toOwner().equals("org/bukkit/craftbukkit/CraftServer")));
        assertTrue(result.changes().stream().anyMatch(c -> c.kind().equals("METHOD")
                && c.fromOwner().equals("org/bukkit/craftbukkit/v1_21_R7/CraftServer")
                && c.toOwner().equals("org/bukkit/craftbukkit/CraftServer")
                && c.fromName().equals("getName") && c.toName().equals("getName")));

        MemoryClassLoader loader = new MemoryClassLoader();
        MappingTestSupport.installTargetStubs(loader);
        loader.add("com/example/CraftCall", result.bytes());
        assertVerified(result.bytes(), loader, "CraftCall");

        Class<?> callClass = Class.forName("com.example.CraftCall", true, loader);
        Class<?> craftServer = loader.loadClass("org.bukkit.craftbukkit.CraftServer");
        Object server = craftServer.getConstructor().newInstance();
        assertEquals("craft", callClass.getMethod("call", Object.class).invoke(null, server));
    }

    @Test
    void versionedCraftBukkitMissingTargetAndUnknownVersionClassesAreUnsupported() {
        // v1_21_R5 selects the 1.21.8 mapping, which maps CraftPortalEvent to a target class missing in 26.1.2.
        byte[] r5 = classCasting("com/example/CraftPortalR5", "org/bukkit/craftbukkit/v1_21_R5/event/CraftPortalEvent");
        RemapResult r5Result = engine.remapClass(r5);
        assertEquals(RemapResult.Status.UNSUPPORTED, r5Result.status());
        assertEquals(RemapIssue.MISSING_TARGET_CLASS, r5Result.issues().get(0).kind());

        // v1_21_R7 selects the 1.21.11 mapping, which has no entry named CraftPortalEvent.
        byte[] r7 = classCasting("com/example/CraftPortalR7", "org/bukkit/craftbukkit/v1_21_R7/event/CraftPortalEvent");
        RemapResult r7Result = engine.remapClass(r7);
        assertEquals(RemapResult.Status.UNSUPPORTED, r7Result.status());
        assertEquals(RemapIssue.UNKNOWN_LEGACY_CLASS, r7Result.issues().get(0).kind());
    }

    // ------------------------------------------------------------------ synthetic class builders

    private static byte[] classCasting(String className, String castType) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, className, null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "m",
                "(Ljava/lang/Object;)Ljava/lang/Object;", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitTypeInsn(Opcodes.CHECKCAST, castType);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildRichLegacyClass() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "com/example/RichLegacy", null, "java/lang/Object", null);

        // Generic field signature referencing legacy types.
        FieldVisitor fv = cw.visitField(Opcodes.ACC_PRIVATE, "map", "Ljava/util/Map;",
                "Ljava/util/Map<Lnet/minecraft/server/level/EntityPlayer;Lnet/minecraft/nbt/NBTTagCompound;>;", null);
        fv.visitEnd();

        // Class annotation with a Class value referencing a legacy type.
        AnnotationVisitor av = cw.visitAnnotation("Lcom/example/LegacyMarker;", true);
        av.visit("value", Type.getObjectType("net/minecraft/server/level/EntityPlayer"));
        av.visitEnd();

        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run",
                "(Ljava/lang/Object;)Ljava/lang/Object;", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitTypeInsn(Opcodes.CHECKCAST, "net/minecraft/server/level/EntityPlayer");
        mv.visitVarInsn(Opcodes.ASTORE, 1);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        Label notNull = new Label();
        mv.visitJumpInsn(Opcodes.IFNONNULL, notNull);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitLabel(notNull);
        mv.visitFrame(Opcodes.F_NEW, 2, new Object[] {"java/lang/Object", "net/minecraft/server/level/EntityPlayer"},
                0, new Object[0]);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "net/minecraft/server/level/EntityPlayer", "K",
                "()Lnet/minecraft/stats/ServerStatisticManager;", false);
        mv.visitVarInsn(Opcodes.ASTORE, 2);
        mv.visitTypeInsn(Opcodes.NEW, "net/minecraft/nbt/NBTTagCompound");
        mv.visitInsn(Opcodes.DUP);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "net/minecraft/nbt/NBTTagCompound", "<init>", "()V", false);
        mv.visitVarInsn(Opcodes.ASTORE, 3);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "net/minecraft/server/level/EntityPlayer", "ad", "()V", false);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitFieldInsn(Opcodes.GETFIELD, "net/minecraft/server/level/EntityPlayer", "dJ", "I");
        mv.visitInsn(Opcodes.POP);
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildLambdaInterface() {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT,
                "com/example/LegacyFn", null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "apply",
                "(Lnet/minecraft/server/level/EntityPlayer;)Ljava/lang/Object;", null, null);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static byte[] buildLambdaClass() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "com/example/LambdaLegacy", null, "java/lang/Object", null);

        String implDesc = "(Lnet/minecraft/server/level/EntityPlayer;)Ljava/lang/Object;";
        MethodVisitor impl = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "lambda$make$0", implDesc,
                null, null);
        impl.visitCode();
        impl.visitVarInsn(Opcodes.ALOAD, 0);
        impl.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "net/minecraft/server/level/EntityPlayer", "K",
                "()Lnet/minecraft/stats/ServerStatisticManager;", false);
        impl.visitInsn(Opcodes.ARETURN);
        impl.visitMaxs(0, 0);
        impl.visitEnd();

        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "make",
                "()Lcom/example/LegacyFn;", null, null);
        mv.visitCode();
        Handle bsm = new Handle(Opcodes.H_INVOKESTATIC, "java/lang/invoke/LambdaMetafactory", "metafactory",
                "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                        + "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodType;)"
                        + "Ljava/lang/invoke/CallSite;",
                false);
        Type samType = Type.getMethodType(implDesc);
        Handle implementation = new Handle(Opcodes.H_INVOKESTATIC, "com/example/LambdaLegacy", "lambda$make$0",
                implDesc, false);
        mv.visitInvokeDynamicInsn("apply", "()Lcom/example/LegacyFn;", bsm, samType, implementation, samType);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static String issuesText(RemapResult result) {
        return "issues=" + result.issues() + " changes=" + result.changes();
    }
}
