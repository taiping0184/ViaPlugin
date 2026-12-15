package viaplugin.mapping;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.HashMap;
import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.util.CheckClassAdapter;

/** Shared helpers for bytecode tests: synthetic target stubs, in-memory class loader, ASM verification. */
final class MappingTestSupport {
    private MappingTestSupport() {
    }

    /** In-memory class loader: defines generated/stub classes and delegates everything else. */
    static final class MemoryClassLoader extends ClassLoader {
        private final Map<String, byte[]> generated = new HashMap<>();

        MemoryClassLoader() {
            super(MappingTestSupport.class.getClassLoader());
        }

        void add(String internalName, byte[] bytes) {
            generated.put(internalName, bytes);
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            // add() is keyed by internal name (slashes); ClassLoader.findClass receives binary names (dots).
            byte[] bytes = generated.get(name.replace('.', '/'));
            if (bytes != null) {
                return defineClass(name, bytes, 0, bytes.length);
            }
            throw new ClassNotFoundException(name);
        }
    }

    private static void defaultCtor(ClassWriter cw, String superName) {
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(1, 1);
        mv.visitEnd();
    }

    /** Minimal target-side classes with the members our synthetic test classes call after remapping. */
    static void installTargetStubs(MemoryClassLoader loader) {
        // net/minecraft/stats/ServerStatsCounter
        {
            ClassWriter cw = new ClassWriter(0);
            cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "net/minecraft/stats/ServerStatsCounter", null,
                    "java/lang/Object", null);
            defaultCtor(cw, "java/lang/Object");
            cw.visitEnd();
            loader.add("net/minecraft/stats/ServerStatsCounter", cw.toByteArray());
        }
        // net/minecraft/world/entity/Entity
        {
            ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "net/minecraft/world/entity/Entity", null,
                    "java/lang/Object", null);
            defaultCtor(cw, "java/lang/Object");
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "removeVehicle", "()V", null, null);
            mv.visitCode();
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
            cw.visitEnd();
            loader.add("net/minecraft/world/entity/Entity", cw.toByteArray());
        }
        // net/minecraft/server/level/ServerPlayer
        {
            ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "net/minecraft/server/level/ServerPlayer", null,
                    "net/minecraft/world/entity/Entity", null);
            defaultCtor(cw, "net/minecraft/world/entity/Entity");
            cw.visitField(Opcodes.ACC_PUBLIC, "containerCounter", "I", null, null).visitEnd();
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "getStats",
                    "()Lnet/minecraft/stats/ServerStatsCounter;", null, null);
            mv.visitCode();
            mv.visitTypeInsn(Opcodes.NEW, "net/minecraft/stats/ServerStatsCounter");
            mv.visitInsn(Opcodes.DUP);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "net/minecraft/stats/ServerStatsCounter", "<init>", "()V",
                    false);
            mv.visitInsn(Opcodes.ARETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
            cw.visitEnd();
            loader.add("net/minecraft/server/level/ServerPlayer", cw.toByteArray());
        }
        // net/minecraft/nbt/CompoundTag
        {
            ClassWriter cw = new ClassWriter(0);
            cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "net/minecraft/nbt/CompoundTag", null, "java/lang/Object",
                    null);
            defaultCtor(cw, "java/lang/Object");
            cw.visitEnd();
            loader.add("net/minecraft/nbt/CompoundTag", cw.toByteArray());
        }
        // org/bukkit/craftbukkit/CraftServer
        {
            ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "org/bukkit/craftbukkit/CraftServer", null,
                    "java/lang/Object", null);
            defaultCtor(cw, "java/lang/Object");
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "getName", "()Ljava/lang/String;", null, null);
            mv.visitCode();
            mv.visitLdcInsn("craft");
            mv.visitInsn(Opcodes.ARETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
            cw.visitEnd();
            loader.add("org/bukkit/craftbukkit/CraftServer", cw.toByteArray());
        }
        // com/example/LegacyMarker annotation
        {
            ClassWriter cw = new ClassWriter(0);
            cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_INTERFACE | Opcodes.ACC_ABSTRACT
                    | Opcodes.ACC_ANNOTATION, "com/example/LegacyMarker", null, "java/lang/Object",
                    new String[] {"java/lang/annotation/Annotation"});
            cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "value", "()Ljava/lang/Class;", null, null)
                    .visitEnd();
            cw.visitEnd();
            loader.add("com/example/LegacyMarker", cw.toByteArray());
        }
    }

    /**
     * Runs {@link CheckClassAdapter#verify} against {@code loader} and asserts it reports no errors.
     * Also performs a structural pass through {@link CheckClassAdapter} as a visitor.
     */
    static void assertVerified(byte[] classBytes, ClassLoader loader, String label) {
        // Structural pass (throws on malformed class structure).
        new ClassReader(classBytes).accept(new CheckClassAdapter(new ClassWriter(0), false), 0);

        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        try {
            CheckClassAdapter.verify(new ClassReader(classBytes), loader, false, pw);
        } catch (Throwable t) {
            pw.println("CheckClassAdapter.verify threw: " + t);
        }
        pw.flush();
        String report = sw.toString().trim();
        assertEquals("", report, "CheckClassAdapter reported problems for " + label + ":\n" + report);
    }

    static String latin1(byte[] bytes) {
        return new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    static void assertNoLegacyNames(String bytecodeText, String label, String... legacyNames) {
        for (String legacy : legacyNames) {
            assertTrue(!bytecodeText.contains(legacy),
                    label + " still contains legacy name after remapping: " + legacy);
        }
    }
}
