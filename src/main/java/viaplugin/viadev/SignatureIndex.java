package viaplugin.viadev;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Immutable-by-convention signature index for one Paper server/API version. The index is built
 * from real server/API jars (no hardcoded Minecraft version) and intentionally stores only public
 * class/member signatures plus access flags and hierarchy; method bodies are never stored.
 */
public final class SignatureIndex {
    public record MethodSig(String name, String descriptor, int access) {
        public String key() {
            return name + descriptor;
        }
    }

    public record FieldSig(String name, String descriptor, int access) {
        public String key() {
            return name + ":" + descriptor;
        }
    }

    public static final class ClassInfo {
        public final String name;
        public final int access;
        public final String superName;
        public final List<String> interfaces;
        public final Map<String, MethodSig> methods = new LinkedHashMap<>();
        public final Map<String, FieldSig> fields = new LinkedHashMap<>();

        ClassInfo(String name, int access, String superName, List<String> interfaces) {
            this.name = name;
            this.access = access;
            this.superName = superName;
            this.interfaces = interfaces;
        }

        public String simpleName() {
            int i = name.lastIndexOf('.');
            return i < 0 ? name : name.substring(i + 1);
        }

        public String packageName() {
            int i = name.lastIndexOf('.');
            return i < 0 ? "" : name.substring(0, i);
        }
    }

    private final Map<String, ClassInfo> classes;

    private SignatureIndex(Map<String, ClassInfo> classes) {
        this.classes = classes;
    }

    public Map<String, ClassInfo> classes() {
        return classes;
    }

    public int size() {
        return classes.size();
    }

    public static SignatureIndex load(List<Path> jars) throws IOException {
        Map<String, ClassInfo> classes = new LinkedHashMap<>();
        for (Path jar : jars) {
            if (!Files.isRegularFile(jar)) {
                continue;
            }
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                var entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (entry.isDirectory() || !entry.getName().endsWith(".class")
                            || entry.getName().endsWith("/module-info.class")
                            || entry.getName().endsWith("/package-info.class")) {
                        continue;
                    }
                    try (InputStream in = zip.getInputStream(entry)) {
                        byte[] bytes = in.readAllBytes();
                        ClassReader reader = new ClassReader(bytes);
                        reader.accept(new IndexVisitor(classes), ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                    } catch (RuntimeException ignored) {
                        // Malformed or unsupported class file in a third-party jar: skip it; the rest of the index remains usable.
                    }
                }
            }
        }
        return new SignatureIndex(classes);
    }

    private static final class IndexVisitor extends ClassVisitor {
        private final Map<String, ClassInfo> classes;

        IndexVisitor(Map<String, ClassInfo> classes) {
            super(Opcodes.ASM9);
            this.classes = classes;
        }

        @Override
        public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
            String dotted = Type.getObjectType(name).getClassName();
            String superDotted = superName == null ? null : Type.getObjectType(superName).getClassName();
            Set<String> ifaces = new LinkedHashSet<>();
            if (interfaces != null) {
                for (String iface : interfaces) {
                    ifaces.add(Type.getObjectType(iface).getClassName());
                }
            }
            ClassInfo created = new ClassInfo(dotted, access, superDotted, new ArrayList<>(ifaces));
            classes.put(dotted, created);
            current = created;
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
            ClassInfo info = current;
            if (info != null) {
                MethodSig sig = new MethodSig(name, descriptor, access);
                info.methods.put(sig.key(), sig);
            }
            return null;
        }

        @Override
        public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
            ClassInfo info = current;
            if (info != null) {
                FieldSig sig = new FieldSig(name, descriptor, access);
                info.fields.put(sig.key(), sig);
            }
            return null;
        }

        private ClassInfo current;
    }
}
