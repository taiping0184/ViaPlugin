import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;

/**
 * Reobfuscates a compiled plugin jar from Mojang dev names to Spigot runtime names using
 * Paper's {@code reobf.tiny} mapping (tiny v2, namespaces {@code mojang -> spigot}).
 *
 * <p>This mirrors what a Paper 1.21.8 / 1.21.11 plugin build does: plugin classes are
 * compiled against the development (Mojang-named, unversioned CraftBukkit) server jar and
 * then reobfuscated to the Spigot-mapped runtime names that the server exposes to plugins
 * (for example {@code org/bukkit/craftbukkit/CraftServer} becomes
 * {@code org/bukkit/craftbukkit/v1_21_R7/CraftServer} and
 * {@code net/minecraft/nbt/CompoundTag} becomes {@code net/minecraft/nbt/NBTTagCompound}).
 *
 * <p>ASM's {@link ClassRemapper} is driven by a {@link Remapper} subclass so that class
 * names, method/field names, descriptors, generic signatures, annotations, invokedynamic
 * bootstrap handles and inner-class metadata are all remapped consistently. String
 * constants (for example reflection class names) are intentionally left untouched.
 *
 * <p>Usage (ASM 9.9.1 on the classpath):
 * <pre>
 *   java -cp "asm-9.9.1.jar;asm-commons-9.9.1.jar;..." ReobfTool.java \
 *        &lt;reobf.tiny&gt; &lt;input.jar&gt; &lt;output.jar&gt;
 * </pre>
 */
public final class ReobfTool {

    /** Fixed timestamp so repeated builds of the same inputs produce identical jar bytes. */
    private static final LocalDateTime FIXED_ENTRY_TIME = LocalDateTime.of(2026, 1, 1, 0, 0, 0);

    public static void main(String[] args) throws Exception {
        if (args.length != 3) {
            System.err.println("Usage: ReobfTool <reobf.tiny> <input.jar> <output.jar>");
            System.exit(2);
        }
        Path tinyPath = Paths.get(args[0]);
        Path inputJar = Paths.get(args[1]);
        Path outputJar = Paths.get(args[2]);

        Mapping mapping = Mapping.load(tinyPath);
        if (mapping.classes.isEmpty()) {
            throw new IOException("No class mappings parsed from " + tinyPath);
        }
        Path parent = outputJar.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        RemapStats stats = new RemapStats();
        remapJar(inputJar, outputJar, new PluginRemapper(mapping, stats), stats);
        System.out.println("ReobfTool: " + inputJar.getFileName() + " -> " + outputJar.getFileName()
                + " mappedClasses=" + mapping.classes.size()
                + " mappedMethodKeys=" + mapping.methods.size()
                + " mappedFieldKeys=" + mapping.fields.size()
                + " classesRemapped=" + stats.classesRemapped
                + " classRefsChanged=" + stats.classRefsChanged
                + " methodRefsChanged=" + stats.methodRefsChanged
                + " fieldRefsChanged=" + stats.fieldRefsChanged
                + " resourcesCopied=" + stats.resourcesCopied);
    }

    private static void remapJar(Path inputJar, Path outputJar, Remapper remapper, RemapStats stats) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Created-By", "ViaPlugin test fixtures ReobfTool (ASM)");

        try (JarFile in = new JarFile(inputJar.toFile());
             JarOutputStream out = new JarOutputStream(Files.newOutputStream(outputJar))) {
            // Write the manifest ourselves with a fixed timestamp (the JarOutputStream(out,
            // manifest) constructor would stamp it with the current time and make jar bytes
            // non-reproducible).
            JarEntry manifestEntry = new JarEntry("META-INF/MANIFEST.MF");
            manifestEntry.setTimeLocal(FIXED_ENTRY_TIME);
            out.putNextEntry(manifestEntry);
            manifest.write(out);
            out.closeEntry();

            Enumeration<JarEntry> entries = in.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (entry.isDirectory()) {
                    continue;
                }
                // Drop the original manifest and signature files; a fresh manifest is written above.
                if (name.equalsIgnoreCase("META-INF/MANIFEST.MF")
                        || (name.startsWith("META-INF/") && (name.endsWith(".SF") || name.endsWith(".DSA") || name.endsWith(".RSA")))) {
                    continue;
                }
                byte[] bytes;
                try (InputStream is = in.getInputStream(entry)) {
                    bytes = is.readAllBytes();
                }
                byte[] outputBytes;
                if (name.endsWith(".class")) {
                    outputBytes = remapClass(bytes, remapper, stats);
                    stats.classesRemapped++;
                } else {
                    outputBytes = bytes;
                    stats.resourcesCopied++;
                }
                JarEntry outEntry = new JarEntry(name);
                outEntry.setTimeLocal(FIXED_ENTRY_TIME);
                out.putNextEntry(outEntry);
                out.write(outputBytes);
                out.closeEntry();
            }
        }
    }

    private static byte[] remapClass(byte[] bytes, Remapper remapper, RemapStats stats) {
        ClassReader reader = new ClassReader(bytes);
        ClassWriter writer = new ClassWriter(0);
        ClassRemapper visitor = new ClassRemapper(writer, remapper);
        reader.accept(visitor, 0);
        return writer.toByteArray();
    }

    private static String key(String owner, String name, String descriptor) {
        return owner + '\u0000' + name + '\u0000' + descriptor;
    }

    /** Parsed contents of a tiny v2 mapping with namespaces mojang (source) and spigot (target). */
    static final class Mapping {
        final Map<String, String> classes = new HashMap<>();
        final Map<String, String> methods = new HashMap<>();
        final Map<String, String> fields = new HashMap<>();

        static Mapping load(Path path) throws IOException {
            Mapping mapping = new Mapping();
            try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                String header = reader.readLine();
                if (header == null) {
                    throw new IOException("Empty mapping file: " + path);
                }
                String[] headerParts = header.split("\t");
                if (headerParts.length < 5 || !"tiny".equals(headerParts[0]) || !"2".equals(headerParts[1])) {
                    throw new IOException("Unsupported mapping format (expected tiny v2): " + header);
                }
                if (!"mojang".equals(headerParts[3]) || !"spigot".equals(headerParts[4])) {
                    throw new IOException("Unsupported mapping namespaces (expected mojang -> spigot): " + header);
                }
                String currentClass = null;
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.isEmpty()) {
                        continue;
                    }
                    if (line.charAt(0) == 'c') {
                        String[] parts = line.split("\t");
                        if (parts.length < 3) {
                            continue;
                        }
                        String mojang = parts[1];
                        String spigot = parts[2];
                        mapping.classes.put(mojang, spigot);
                        currentClass = mojang;
                    } else if (line.charAt(0) == '\t') {
                        String[] parts = line.split("\t");
                        // Layout: ["", kind, descriptor, mojangName, spigotName]
                        if (currentClass == null || parts.length < 5) {
                            continue;
                        }
                        String kind = parts[1];
                        String descriptor = parts[2];
                        String mojangName = parts[3];
                        String spigotName = parts[4];
                        if ("m".equals(kind)) {
                            mapping.methods.put(key(currentClass, mojangName, descriptor), spigotName);
                        } else if ("f".equals(kind)) {
                            mapping.fields.put(key(currentClass, mojangName, descriptor), spigotName);
                        }
                    }
                }
            }
            return mapping;
        }
    }

    static final class RemapStats {
        int classesRemapped;
        int classRefsChanged;
        int methodRefsChanged;
        int fieldRefsChanged;
        int resourcesCopied;
    }

    /** Remapper backed by reobf.tiny. Keys are the original (mojang/dev) names. */
    static final class PluginRemapper extends Remapper {
        private final Mapping mapping;
        private final RemapStats stats;

        PluginRemapper(Mapping mapping, RemapStats stats) {
            super(Opcodes.ASM9);
            this.mapping = mapping;
            this.stats = stats;
        }

        @Override
        public String map(String internalName) {
            if (internalName == null) {
                return null;
            }
            if (internalName.startsWith("[")) {
                return mapDesc(internalName);
            }
            String mapped = mapping.classes.get(internalName);
            if (mapped == null) {
                return internalName;
            }
            if (!mapped.equals(internalName)) {
                stats.classRefsChanged++;
            }
            return mapped;
        }

        @Override
        public String mapMethodName(String owner, String name, String descriptor) {
            if (name.startsWith("<")) {
                return name;
            }
            String mapped = mapping.methods.get(key(owner, name, descriptor));
            if (mapped == null) {
                return name;
            }
            if (!mapped.equals(name)) {
                stats.methodRefsChanged++;
            }
            return mapped;
        }

        @Override
        public String mapFieldName(String owner, String name, String descriptor) {
            String mapped = mapping.fields.get(key(owner, name, descriptor));
            if (mapped == null) {
                return name;
            }
            if (!mapped.equals(name)) {
                stats.fieldRefsChanged++;
            }
            return mapped;
        }
    }

    private ReobfTool() {
    }
}
