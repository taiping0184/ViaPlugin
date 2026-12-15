package viaplugin.scan;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Test-only helpers: builds synthetic class files with ASM and synthetic plugin JARs /
 * nested JARs in memory or in a temp directory. No external fixtures or network needed.
 * Generated classes are never loaded by the test JVM.
 */
final class TestPluginJar {
    private TestPluginJar() {
    }

    static final int JAVA_25_MAJOR = 69;
    static final int JAVA_26_MAJOR = 70;

    static String pluginYml(String name, String version, String main, String apiVersion) {
        StringBuilder sb = new StringBuilder();
        sb.append("name: ").append(name).append('\n');
        sb.append("version: '").append(version).append("'\n");
        sb.append("main: ").append(main).append('\n');
        if (apiVersion != null) {
            sb.append("api-version: '").append(apiVersion).append("'\n");
        }
        sb.append("description: synthetic test plugin\n");
        sb.append("authors: [Tester]\n");
        sb.append("depend: [DependencyOne]\n");
        sb.append("softdepend: [SoftDependency]\n");
        sb.append("loadbefore: [LatePlugin]\n");
        return sb.toString();
    }

    static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static byte[] buildClass(String internalName, int major, Consumer<ClassWriter> customizer) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
            @Override
            protected String getCommonSuperClass(String type1, String type2) {
                // Never load synthetic classes (some reference fake NMS names).
                return "java/lang/Object";
            }
        };
        cw.visit(major, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internalName, null, "java/lang/Object", null);
        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
        if (customizer != null) {
            customizer.accept(cw);
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    static void addStaticMethod(ClassWriter cw, String name, String desc, Consumer<MethodVisitor> body) {
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, name, desc, null, null);
        mv.visitCode();
        body.accept(mv);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    /** Class whose onEnable() loads class literals for each reference, producing direct type references. */
    static byte[] referencingClass(String internalName, String... classRefs) {
        return buildClass(internalName, JAVA_25_MAJOR, cw -> addStaticMethod(cw, "onEnable", "()V", mv -> {
            for (String ref : classRefs) {
                mv.visitLdcInsn(Type.getObjectType(ref));
                mv.visitInsn(Opcodes.POP);
            }
        }));
    }

    static byte[] simpleClass(String internalName) {
        return buildClass(internalName, JAVA_25_MAJOR, null);
    }

    static byte[] stringMethodClass(String internalName, String methodName, String value) {
        return buildClass(internalName, JAVA_25_MAJOR, cw -> addStaticMethod(cw, methodName, "()V", mv -> {
            mv.visitLdcInsn(value);
            mv.visitInsn(Opcodes.POP);
        }));
    }

    static byte[] classForNameConstantClass(String internalName, String target) {
        return buildClass(internalName, JAVA_25_MAJOR, cw -> addStaticMethod(cw, "load", "()V", mv -> emitClassForNameConstant(mv, target)));
    }

    static byte[] classForNameDynamicClass(String internalName) {
        return buildClass(internalName, JAVA_25_MAJOR, cw -> addStaticMethod(cw, "load", "(Ljava/lang/String;)V", mv -> {
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Class", "forName",
                    "(Ljava/lang/String;)Ljava/lang/Class;", false);
            mv.visitInsn(Opcodes.POP);
        }));
    }

    static byte[] classLoaderLoadClassConstantClass(String internalName, String target) {
        return buildClass(internalName, JAVA_25_MAJOR, cw -> addStaticMethod(cw, "load", "()V", mv -> {
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/ClassLoader", "getSystemClassLoader",
                    "()Ljava/lang/ClassLoader;", false);
            mv.visitLdcInsn(target);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/ClassLoader", "loadClass",
                    "(Ljava/lang/String;)Ljava/lang/Class;", false);
            mv.visitInsn(Opcodes.POP);
        }));
    }

    static byte[] getFieldReflectionClass(String internalName, String ownerClassLiteral, String fieldName) {
        return buildClass(internalName, JAVA_25_MAJOR, cw -> addStaticMethod(cw, "reflect", "()V", mv -> {
            mv.visitLdcInsn(Type.getObjectType(ownerClassLiteral));
            mv.visitLdcInsn(fieldName);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getField",
                    "(Ljava/lang/String;)Ljava/lang/reflect/Field;", false);
            mv.visitInsn(Opcodes.POP);
        }));
    }

    static byte[] getDeclaredMethodReflectionClass(String internalName, String ownerClassLiteral, String methodName) {
        return buildClass(internalName, JAVA_25_MAJOR, cw -> addStaticMethod(cw, "reflect", "()V", mv -> {
            mv.visitLdcInsn(Type.getObjectType(ownerClassLiteral));
            mv.visitLdcInsn(methodName);
            mv.visitInsn(Opcodes.ICONST_0);
            mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Class");
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getDeclaredMethod",
                    "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", false);
            mv.visitInsn(Opcodes.POP);
        }));
    }

    static byte[] methodHandlesClass(String internalName) {
        return buildClass(internalName, JAVA_25_MAJOR, cw -> addStaticMethod(cw, "handles", "()V", mv -> {
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/invoke/MethodHandles", "lookup",
                    "()Ljava/lang/invoke/MethodHandles$Lookup;", false);
            mv.visitInsn(Opcodes.POP);
        }));
    }

    static byte[] bukkitUnsafeClass(String internalName) {
        return buildClass(internalName, JAVA_25_MAJOR, cw -> addStaticMethod(cw, "unsafe", "()V", mv -> {
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/bukkit/Bukkit", "getUnsafe",
                    "()Ljava/lang/Object;", false);
            mv.visitInsn(Opcodes.POP);
        }));
    }

    static byte[] craftMagicNumbersClass(String internalName) {
        return buildClass(internalName, JAVA_25_MAJOR, cw -> addStaticMethod(cw, "magic", "()V", mv -> {
            mv.visitInsn(Opcodes.ACONST_NULL);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/bukkit/craftbukkit/util/CraftMagicNumbers", "getItemHandle",
                    "(Ljava/lang/Object;)Ljava/lang/Object;", false);
            mv.visitInsn(Opcodes.POP);
        }));
    }

    static byte[] bukkitVersionCallClass(String internalName) {
        return buildClass(internalName, JAVA_25_MAJOR, cw -> addStaticMethod(cw, "version", "()V", mv -> {
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "org/bukkit/Bukkit", "getBukkitVersion",
                    "()Ljava/lang/String;", false);
            mv.visitInsn(Opcodes.POP);
        }));
    }

    private static void emitClassForNameConstant(MethodVisitor mv, String target) {
        mv.visitLdcInsn(target);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Class", "forName",
                "(Ljava/lang/String;)Ljava/lang/Class;", false);
        mv.visitInsn(Opcodes.POP);
    }

    /** Build a JAR in memory from entries (insertion order preserved). */
    static byte[] jarBytes(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                ZipEntry entry = new ZipEntry(e.getKey());
                zos.putNextEntry(entry);
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
        return out.toByteArray();
    }

    /** Write entries as a JAR file at {@code path}. */
    static Path writeJar(Path path, Map<String, byte[]> entries) throws IOException {
        Path parent = path.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        byte[] bytes = jarBytes(entries);
        Files.write(path, bytes);
        return path;
    }

    /** Basic valid plugin JAR with plugin.yml and one harmless class. */
    static Path writeBasicPlugin(Path dir, String fileName, String name, String version, String apiVersion,
                                 Map<String, byte[]> extraEntries) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        String main = "com/example/Main";
        entries.put("plugin.yml", utf8(pluginYml(name, version, main.replace('/', '.'), apiVersion)));
        entries.put(main + ".class", referencingClass(main, "org/bukkit/Bukkit"));
        if (extraEntries != null) {
            entries.putAll(extraEntries);
        }
        return writeJar(dir.resolve(fileName), entries);
    }
}
