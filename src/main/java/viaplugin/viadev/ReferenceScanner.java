package viaplugin.viadev;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Extracts statically visible class/method/field reference sites from a plugin JAR, including
 * source line numbers from the LineNumberTable when present, and references embedded in
 * invokedynamic bootstrap handles and descriptors.
 */
public final class ReferenceScanner {
    public record Ref(String refType, String owner, String name, String descriptor, int line, String pluginClass) {
    }

    private ReferenceScanner() {
    }

    public static List<Ref> scanJar(Path jar) throws IOException {
        List<Ref> refs = new ArrayList<>();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            long remaining = viaplugin.core.ViaConstants.MAX_ZIP_UNCOMPRESSED_BYTES;
            if (zip.size() > viaplugin.core.ViaConstants.MAX_ZIP_ENTRIES) throw new IOException("too many JAR entries");
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory() || !entry.getName().endsWith(".class")) {
                    continue;
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    long cap = Math.min(remaining, viaplugin.core.ViaConstants.MAX_CLASS_BYTES);
                    byte[] bytes = in.readNBytes((int) cap + 1);
                    if (bytes.length > cap) throw new IOException("class expansion limit exceeded");
                    remaining -= bytes.length;
                    ClassReader reader = new ClassReader(bytes);
                    String internalName = reader.getClassName();
                    String pluginClass = internalName.replace('/', '.');
                    reader.accept(new RefVisitor(pluginClass, refs), ClassReader.SKIP_FRAMES);
                } catch (RuntimeException failure) {
                    throw new IOException("cannot scan " + entry.getName(), failure);
                }
            }
        }
        return refs;
    }

    private static final class RefVisitor extends ClassVisitor {
        private final String pluginClass;
        private final List<Ref> refs;

        RefVisitor(String pluginClass, List<Ref> refs) {
            super(Opcodes.ASM9);
            this.pluginClass = pluginClass;
            this.refs = refs;
        }

        @Override
        public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
            if (superName != null) {
                addClass(Type.getObjectType(superName).getClassName(), 0);
            }
            if (interfaces != null) {
                for (String iface : interfaces) {
                    addClass(Type.getObjectType(iface).getClassName(), 0);
                }
            }
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
            addDescriptorTypes(descriptor, 0);
            return new MethodVisitor(Opcodes.ASM9) {
                private int line;

                @Override
                public void visitLineNumber(int lineNumber, Label start) {
                    this.line = lineNumber;
                }

                @Override
                public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
                    refs.add(new Ref("METHOD", owner.replace('/', '.'), name, descriptor, line, pluginClass));
                    addDescriptorTypes(descriptor, line);
                }

                @Override
                public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
                    refs.add(new Ref("FIELD", owner.replace('/', '.'), name, descriptor, line, pluginClass));
                    addDescriptorTypes(descriptor, line);
                }

                @Override
                public void visitTypeInsn(int opcode, String type) {
                    addType(type, line);
                }

                @Override
                public void visitLdcInsn(Object value) {
                    if (value instanceof Type t) {
                        addType(t, line);
                    }
                }

                @Override
                public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
                    addDescriptorTypes(descriptor, line);
                }

                @Override
                public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrapMethodHandle, Object... bootstrapMethodArguments) {
                    addDescriptorTypes(descriptor, line);
                    if (bootstrapMethodHandle != null) {
                        refs.add(new Ref("METHOD", bootstrapMethodHandle.getOwner().replace('/', '.'),
                                bootstrapMethodHandle.getName(), bootstrapMethodHandle.getDesc(), line, pluginClass));
                    }
                    if (bootstrapMethodArguments != null) {
                        for (Object arg : bootstrapMethodArguments) {
                            if (arg instanceof Handle h) {
                                refs.add(new Ref("METHOD", h.getOwner().replace('/', '.'), h.getName(), h.getDesc(), line, pluginClass));
                            } else if (arg instanceof Type t) {
                                addType(t, line);
                            }
                        }
                    }
                }

                private void addType(Type type, int line) {
                    Type t = type;
                    while (t.getSort() == Type.ARRAY) {
                        t = t.getElementType();
                    }
                    if (t.getSort() == Type.OBJECT) {
                        refs.add(new Ref("CLASS", t.getClassName(), "", "", line, pluginClass));
                    }
                }

                private void addType(String internalOrDescriptor, int line) {
                    if (internalOrDescriptor.startsWith("[")) {
                        addType(Type.getType(internalOrDescriptor), line);
                    } else {
                        refs.add(new Ref("CLASS", Type.getObjectType(internalOrDescriptor).getClassName(), "", "", line, pluginClass));
                    }
                }

                private void addClass(String dotted, int line) {
                    refs.add(new Ref("CLASS", dotted, "", "", line, pluginClass));
                }

                private void addDescriptorTypes(String descriptor, int line) {
                    try {
                        Type method = Type.getMethodType(descriptor);
                        addType(method.getReturnType(), line);
                        for (Type arg : method.getArgumentTypes()) {
                            addType(arg, line);
                        }
                    } catch (RuntimeException ignored) {
                        // Not a method descriptor; try a field descriptor.
                        try {
                            addType(Type.getType(descriptor), line);
                        } catch (RuntimeException ignoredAgain) {
                            // Unknown descriptor shape; skip.
                        }
                    }
                }
            };
        }

        private void addType(Type type, int line) {
            Type t = type;
            while (t.getSort() == Type.ARRAY) {
                t = t.getElementType();
            }
            if (t.getSort() == Type.OBJECT) {
                refs.add(new Ref("CLASS", t.getClassName(), "", "", line, pluginClass));
            }
        }

        private void addClass(String dotted, int line) {
            refs.add(new Ref("CLASS", dotted, "", "", line, pluginClass));
        }

        private void addDescriptorTypes(String descriptor, int line) {
            try {
                Type method = Type.getMethodType(descriptor);
                addType(method.getReturnType(), line);
                for (Type arg : method.getArgumentTypes()) {
                    addType(arg, line);
                }
            } catch (RuntimeException ignored) {
                try {
                    addType(Type.getType(descriptor), line);
                } catch (RuntimeException ignoredAgain) {
                    // Skip unknown descriptor.
                }
            }
        }
    }
}
