import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Offline generator for ViaPlugin's bundled mapping data.
 *
 * <p>Inputs are the already-cached Paper jars and mapping files under {@code .cache/}. No network
 * access is performed. Run from the project root with JDK 25 and ASM 9.9.1 on the classpath:
 *
 * <pre>
 *   java -cp .cache/deps/asm-9.9.1.jar tools/mapping/GenerateMappings.java
 * </pre>
 *
 * <p>Outputs (written to {@code src/main/resources/mappings/}):
 * <ul>
 *   <li>{@code target-index.bin.gz} - classes, hierarchy and declared members of Paper 26.1.2
 *       (server jar + paper-api jar).</li>
 *   <li>{@code source-1.21.11.bin.gz}, {@code source-1.21.8.bin.gz} - reversed reobf.tiny
 *       (spigot -> mojang) with spigot-domain member descriptors, plus the old class hierarchy
 *       translated into the spigot name space.</li>
 *   <li>{@code metadata.json} - data format version, ruleset version, input SHA-256 hashes and
 *       counts.</li>
 * </ul>
 */
public final class GenerateMappings {
    private static final String DATA_VERSION = "vpm-2";
    private static final int FORMAT_VERSION = 2;
    private static final int MAGIC_TARGET = 0x56504D54; // VPMT
    private static final int MAGIC_SOURCE = 0x56504D53; // VPMS

    private GenerateMappings() {
    }

    public static void main(String[] args) throws Exception {
        Path root = Paths.get(args.length > 0 ? args[0] : ".").toAbsolutePath().normalize();
        System.out.println("Project root: " + root);

        Path paper262 = root.resolve(".cache/paper-bootstrap-26.1.2/versions/26.1.2/paper-26.1.2.jar");
        Path paperApi = findPaperApi(root.resolve(".cache/paper-bootstrap-26.1.2/libraries/io/papermc/paper/paper-api"));
        Path paper1111 = root.resolve(".cache/paper-bootstrap-1.21.11/versions/1.21.11/paper-1.21.11.jar");
        Path tiny1111 = root.resolve(".cache/paper-bootstrap-1.21.11/META-INF/mappings/reobf.tiny");
        Path paper112 = root.resolve(".cache/paper-bootstrap-1.21.8/versions/1.21.8/paper-1.21.8.jar");
        Path tiny112 = root.resolve(".cache/paper-bootstrap-1.21.8/META-INF/mappings/reobf.tiny");
        for (Path p : List.of(paper262, paperApi, paper1111, tiny1111, paper112, tiny112)) {
            if (!Files.isRegularFile(p)) {
                throw new IllegalStateException("Missing required input: " + p);
            }
        }
        verifyTinyInsideJar(paper1111, tiny1111);
        verifyTinyInsideJar(paper112, tiny112);

        Path outDir = root.resolve("src/main/resources/mappings");
        Files.createDirectories(outDir);

        // ---------------------------------------------------------------- target index
        Map<String, ClassInfo> target = new TreeMap<>();
        readJar(paper262, target, "target-server");
        readJar(paperApi, target, "target-api");
        List<Path> targetLibraryJars = completeExternalHierarchy(root, target);
        System.out.println("Target classes: " + target.size());

        // ---------------------------------------------------------------- sources
        SourceData s1111 = buildSource("1.21.11", paper1111, tiny1111, target);
        SourceData s112 = buildSource("1.21.8", paper112, tiny112, target);

        // ---------------------------------------------------------------- diagnostics
        diagnoseTargetHierarchy(target);
        diagnoseSources(s1111, target);
        diagnoseSources(s112, target);

        // ---------------------------------------------------------------- write
        writeTarget(outDir.resolve("target-index.bin.gz"), target);
        writeSource(outDir.resolve("source-1.21.11.bin.gz"), s1111);
        writeSource(outDir.resolve("source-1.21.8.bin.gz"), s112);
        Map<String, Input> inputs = new LinkedHashMap<>();
        inputs.put("target-server", new Input(paper262, sha256(paper262)));
        inputs.put("target-api", new Input(paperApi, sha256(paperApi)));
        Path librariesRoot = root.resolve(".cache/paper-bootstrap-26.1.2/libraries");
        for (Path libJar : targetLibraryJars) {
            String rel = librariesRoot.relativize(libJar).toString().replace('\\', '/');
            inputs.put("target-library:" + rel, new Input(libJar, sha256(libJar)));
        }
        inputs.put("source-1.21.11-server", new Input(paper1111, sha256(paper1111)));
        inputs.put("source-1.21.11-reobf", new Input(tiny1111, sha256(tiny1111)));
        inputs.put("source-1.21.8-server", new Input(paper112, sha256(paper112)));
        inputs.put("source-1.21.8-reobf", new Input(tiny112, sha256(tiny112)));
        writeMetadata(outDir.resolve("metadata.json"), inputs, target, s1111, s112);

        long total = 0;
        try (Stream<Path> files = Files.list(outDir)) {
            for (Path f : (Iterable<Path>) files::iterator) {
                if (Files.isRegularFile(f)) {
                    long size = Files.size(f);
                    System.out.printf("  %-28s %,d bytes%n", f.getFileName(), size);
                }
            }
        }
        try (Stream<Path> files = Files.list(outDir)) {
            total = files.filter(Files::isRegularFile).mapToLong(p -> {
                try {
                    return Files.size(p);
                } catch (IOException e) {
                    return 0;
                }
            }).sum();
        }
        System.out.printf("Total mapping resources: %,d bytes%n", total);
    }

    private static Path findPaperApi(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            throw new IllegalStateException("paper-api library directory missing: " + dir);
        }
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(p -> {
                String n = p.getFileName().toString();
                return n.startsWith("paper-api-") && n.endsWith(".jar") && !n.contains("-sources")
                        && !n.contains("-javadoc");
            }).sorted().findFirst().orElseThrow(() -> new IllegalStateException("paper-api jar not found under " + dir));
        }
    }

    private static void verifyTinyInsideJar(Path serverJar, Path tinyFile) throws IOException {
        try (ZipFile zip = new ZipFile(serverJar.toFile())) {
            ZipEntry entry = zip.getEntry("META-INF/mappings/reobf.tiny");
            if (entry == null) {
                throw new IllegalStateException("No META-INF/mappings/reobf.tiny in " + serverJar);
            }
            byte[] embedded;
            try (InputStream in = zip.getInputStream(entry)) {
                embedded = in.readAllBytes();
            }
            byte[] extracted = Files.readAllBytes(tinyFile);
            if (!Arrays.equals(embedded, extracted)) {
                throw new IllegalStateException("Extracted reobf.tiny does not match the copy inside " + serverJar);
            }
            System.out.println("Verified embedded reobf.tiny matches " + tinyFile.getFileName() + " for " + serverJar.getFileName());
        }
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new DigestInputStream(Files.newInputStream(path), md)) {
            byte[] buf = new byte[1 << 16];
            while (in.read(buf) >= 0) {
                // digest
            }
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ class reading

    static final class ClassInfo {
        String name;
        String superName;
        List<String> interfaces = List.of();
        List<String[]> methods = new ArrayList<>();
        List<String[]> fields = new ArrayList<>();

        boolean sameShape(ClassInfo o) {
            return name.equals(o.name)
                    && java.util.Objects.equals(superName, o.superName)
                    && interfaces.equals(o.interfaces)
                    && sameMembers(methods, o.methods)
                    && sameMembers(fields, o.fields);
        }

        private static boolean sameMembers(List<String[]> a, List<String[]> b) {
            if (a.size() != b.size()) {
                return false;
            }
            Set<String> sa = new HashSet<>();
            for (String[] x : a) {
                sa.add(String.join("\0", x));
            }
            Set<String> sb = new HashSet<>();
            for (String[] x : b) {
                sb.add(String.join("\0", x));
            }
            return sa.equals(sb);
        }
    }

    private static ClassInfo readClass(byte[] bytes, String origin) {
        ClassInfo info = new ClassInfo();
        ClassReader reader = new ClassReader(bytes);
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visit(int version, int access, String name, String signature, String superName,
                    String[] interfaces) {
                info.name = name;
                info.superName = superName;
                info.interfaces = interfaces == null ? List.of() : List.of(interfaces);
            }

            @Override
            public FieldVisitor visitField(int access, String name, String descriptor, String signature,
                    Object value) {
                info.fields.add(new String[] {name, descriptor, Integer.toString(access)});
                return null;
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                    String[] exceptions) {
                info.methods.add(new String[] {name, descriptor, Integer.toString(access)});
                return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (info.name == null) {
            throw new IllegalStateException("No class name in " + origin);
        }
        return info;
    }

    private static void readJar(Path jar, Map<String, ClassInfo> into, String role) throws IOException {
        int added = 0;
        int duplicates = 0;
        int conflicts = 0;
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            List<? extends ZipEntry> entries = Collections.list(zip.entries());
            entries.sort(Comparator.comparing(ZipEntry::getName));
            for (ZipEntry entry : entries) {
                String entryName = entry.getName();
                if (entry.isDirectory() || !entryName.endsWith(".class")) {
                    continue;
                }
                if (entryName.equals("module-info.class") || entryName.startsWith("META-INF/versions/")) {
                    continue;
                }
                byte[] bytes;
                try (InputStream in = zip.getInputStream(entry)) {
                    bytes = in.readAllBytes();
                }
                ClassInfo info;
                try {
                    info = readClass(bytes, jar.getFileName() + "!" + entryName);
                } catch (RuntimeException e) {
                    throw new IllegalStateException("Failed to parse " + entryName + " in " + jar, e);
                }
                ClassInfo prior = into.get(info.name);
                if (prior != null) {
                    duplicates++;
                    if (!prior.sameShape(info)) {
                        conflicts++;
                        if (conflicts <= 10) {
                            System.out.println("  [warn] class conflict for " + info.name + " (" + role + " vs earlier jar)");
                        }
                    }
                } else {
                    into.put(info.name, info);
                    added++;
                }
            }
        }
        System.out.printf("Read %-14s %-40s classes=%,d added=%,d duplicates=%,d conflicts=%,d%n",
                role, jar.getFileName(), added + duplicates, added, duplicates, conflicts);
    }

    // ------------------------------------------------------------------ tiny mappings

    static final class MemberLine {
        String mojangName;
        String spigotName;
        String mojangDesc;
        String spigotDesc;
    }

    static final class ClassBlock {
        String mojang;
        String spigot;
        List<MemberLine> methods = new ArrayList<>();
        List<MemberLine> fields = new ArrayList<>();
    }

    static final class SourceClass {
        String spigot;
        String mojang;
        List<String[]> methods = new ArrayList<>(); // spigotName, spigotDesc, targetName, targetDesc
        List<String[]> fields = new ArrayList<>();
    }

    static final class SourceData {
        String version;
        Path tinyPath;
        Path serverJar;
        Map<String, SourceClass> classes = new TreeMap<>(); // keyed by spigot name
        Map<String, String[]> hierarchy = new TreeMap<>(); // spigot class -> [super, iface...]
        int methodCount;
        int fieldCount;
        int classRenameCount;
        int ambiguousMemberKeys;
    }

    private static SourceData buildSource(String version, Path serverJar, Path tinyFile,
            Map<String, ClassInfo> target) throws IOException {
        SourceData src = new SourceData();
        src.version = version;
        src.tinyPath = tinyFile;
        src.serverJar = serverJar;

        List<String> lines = Files.readAllLines(tinyFile, StandardCharsets.UTF_8);
        if (lines.isEmpty() || !lines.get(0).startsWith("tiny\t2\t0\t")) {
            throw new IllegalStateException("Unexpected tiny header in " + tinyFile);
        }
        List<ClassBlock> blocks = new ArrayList<>();
        ClassBlock current = null;
        int unknownLines = 0;
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isEmpty()) {
                continue;
            }
            String[] p = line.split("\t", -1);
            if (p[0].equals("c") && p.length == 3) {
                current = new ClassBlock();
                current.mojang = p[1];
                current.spigot = p[2];
                blocks.add(current);
            } else if (p.length == 5 && p[0].isEmpty() && (p[1].equals("m") || p[1].equals("f")) && current != null) {
                MemberLine m = new MemberLine();
                m.mojangDesc = p[2];
                m.mojangName = p[3];
                m.spigotName = p[4];
                if (p[1].equals("m")) {
                    current.methods.add(m);
                } else {
                    current.fields.add(m);
                }
            } else {
                unknownLines++;
            }
        }
        if (unknownLines > 0) {
            System.out.println("  [warn] ignored " + unknownLines + " unrecognized lines in " + tinyFile.getFileName());
        }

        Map<String, String> forward = new HashMap<>(); // mojang -> spigot
        for (ClassBlock b : blocks) {
            String prior = forward.put(b.mojang, b.spigot);
            if (prior != null && !prior.equals(b.spigot)) {
                throw new IllegalStateException("Conflicting mojang class mapping for " + b.mojang);
            }
        }

        Map<String, SourceClass> bySpigot = new HashMap<>();
        Map<String, Set<String>> seenMemberKeys = new HashMap<>();
        for (ClassBlock b : blocks) {
            SourceClass sc = src.classes.get(b.spigot);
            if (sc != null) {
                if (!sc.mojang.equals(b.mojang)) {
                    throw new IllegalStateException("Conflicting spigot class mapping for " + b.spigot + ": "
                            + sc.mojang + " vs " + b.mojang);
                }
            } else {
                sc = new SourceClass();
                sc.spigot = b.spigot;
                sc.mojang = b.mojang;
                src.classes.put(b.spigot, sc);
                bySpigot.put(b.spigot, sc);
                if (!b.mojang.equals(b.spigot)) {
                    src.classRenameCount++;
                }
            }
            Set<String> keys = seenMemberKeys.computeIfAbsent(b.spigot, k -> new HashSet<>());
            for (MemberLine m : b.methods) {
                MemberLine copy = new MemberLine();
                copy.mojangName = m.mojangName;
                copy.spigotName = m.spigotName;
                copy.mojangDesc = m.mojangDesc;
                copy.spigotDesc = mapMethodDesc(m.mojangDesc, forward);
                String key = "m\0" + copy.spigotName + "\0" + copy.spigotDesc;
                if (!keys.add(key)) {
                    // Duplicate spigot-side key: only a problem if it maps somewhere else.
                    boolean same = false;
                    for (String[] existing : sc.methods) {
                        if (existing[0].equals(copy.spigotName) && existing[1].equals(copy.spigotDesc)) {
                            if (existing[2].equals(copy.mojangName) && existing[3].equals(copy.mojangDesc)) {
                                same = true;
                            }
                            break;
                        }
                    }
                    if (same) {
                        continue;
                    }
                    src.ambiguousMemberKeys++;
                    if (src.ambiguousMemberKeys <= 5) {
                        System.out.println("  [warn] ambiguous method key in " + version + ": " + b.spigot + "."
                                + copy.spigotName + copy.spigotDesc + " -> " + copy.mojangName + copy.mojangDesc
                                + " (also mapped earlier)");
                    }
                    // Keep the first mapping deterministically; duplicates are reported in metadata.
                }
                sc.methods.add(new String[] {copy.spigotName, copy.spigotDesc, copy.mojangName, copy.mojangDesc});
                src.methodCount++;
            }
            for (MemberLine f : b.fields) {
                String spigotDesc = mapFieldDesc(f.mojangDesc, forward);
                String key = "f\0" + f.spigotName + "\0" + spigotDesc;
                if (!keys.add(key)) {
                    boolean same = false;
                    for (String[] existing : sc.fields) {
                        if (existing[0].equals(f.spigotName) && existing[1].equals(spigotDesc)) {
                            if (existing[2].equals(f.mojangName) && existing[3].equals(f.mojangDesc)) {
                                same = true;
                            }
                            break;
                        }
                    }
                    if (same) {
                        continue;
                    }
                    src.ambiguousMemberKeys++;
                    if (src.ambiguousMemberKeys <= 5) {
                        System.out.println("  [warn] ambiguous field key in " + version + ": " + b.spigot + "."
                                + f.spigotName + ":" + spigotDesc + " -> " + f.mojangName + ":" + f.mojangDesc
                                + " (also mapped earlier)");
                    }
                }
                sc.fields.add(new String[] {f.spigotName, spigotDesc, f.mojangName, f.mojangDesc});
                src.fieldCount++;
            }
        }
        for (SourceClass sc : src.classes.values()) {
            sc.methods.sort(Comparator.comparing((String[] a) -> a[0]).thenComparing(a -> a[1]));
            sc.fields.sort(Comparator.comparing((String[] a) -> a[0]).thenComparing(a -> a[1]));
        }

        // old hierarchy in the spigot name space
        Map<String, ClassInfo> oldClasses = new TreeMap<>();
        readJar(serverJar, oldClasses, "source-" + version);
        for (SourceClass sc : src.classes.values()) {
            ClassInfo old = oldClasses.get(sc.mojang);
            appendAccess(sc.methods, old == null ? List.of() : old.methods);
            appendAccess(sc.fields, old == null ? List.of() : old.fields);
        }
        int mappedFromJar = 0;
        for (ClassInfo ci : oldClasses.values()) {
            String spigotName = forward.getOrDefault(ci.name, ci.name);
            String spigotSuper = ci.superName == null ? null : forward.getOrDefault(ci.superName, ci.superName);
            String[] node = new String[1 + ci.interfaces.size()];
            node[0] = spigotSuper == null ? "" : spigotSuper;
            for (int i = 0; i < ci.interfaces.size(); i++) {
                node[i + 1] = forward.getOrDefault(ci.interfaces.get(i), ci.interfaces.get(i));
            }
            String[] prior = src.hierarchy.put(spigotName, node);
            if (prior != null && !Arrays.equals(prior, node)) {
                throw new IllegalStateException("Conflicting old hierarchy node for " + spigotName + " in " + version);
            }
            if (forward.containsKey(ci.name)) {
                mappedFromJar++;
            }
        }
        int missingFromJar = 0;
        for (String spigot : src.classes.keySet()) {
            if (!src.hierarchy.containsKey(spigot)) {
                missingFromJar++;
                if (missingFromJar <= 5) {
                    System.out.println("  [warn] mapped class missing from old jar hierarchy: " + spigot + " (" + version + ")");
                }
            }
        }
        System.out.printf("Source %-8s classes=%,d renamed=%,d methods=%,d fields=%,d hierarchy=%,d mappedFromJar=%,d missingFromJar=%,d ambiguous=%,d%n",
                version, src.classes.size(), src.classRenameCount, src.methodCount, src.fieldCount,
                src.hierarchy.size(), mappedFromJar, missingFromJar, src.ambiguousMemberKeys);
        return src;
    }

    static Type mapType(Type type, Map<String, String> classMap) {
        switch (type.getSort()) {
            case Type.ARRAY: {
                int dims = type.getDimensions();
                Type elem = type.getElementType();
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < dims; i++) {
                    sb.append('[');
                }
                if (elem.getSort() == Type.OBJECT) {
                    sb.append('L').append(classMap.getOrDefault(elem.getInternalName(), elem.getInternalName())).append(';');
                } else {
                    sb.append(elem.getDescriptor());
                }
                return Type.getType(sb.toString());
            }
            case Type.OBJECT:
                return Type.getObjectType(classMap.getOrDefault(type.getInternalName(), type.getInternalName()));
            default:
                return type;
        }
    }

    // Keep the source declaration flags alongside each Tiny entry. Some entries only
    // exist in the mapping, so distinguish absent declarations from package access.
    private static void appendAccess(List<String[]> mappings, List<String[]> declarations) {
        Map<String, String> flags = new HashMap<>();
        for (String[] d : declarations) flags.put(d[0] + "\0" + d[1], d[2]);
        mappings.replaceAll(m -> new String[] {m[0], m[1], m[2], m[3],
                flags.getOrDefault(m[2] + "\0" + m[3], "-1")});
    }

    static String mapMethodDesc(String desc, Map<String, String> classMap) {
        Type[] args = Type.getArgumentTypes(desc);
        Type ret = Type.getReturnType(desc);
        StringBuilder sb = new StringBuilder("(");
        for (Type arg : args) {
            sb.append(mapType(arg, classMap).getDescriptor());
        }
        sb.append(')').append(mapType(ret, classMap).getDescriptor());
        return sb.toString();
    }

    static String mapFieldDesc(String desc, Map<String, String> classMap) {
        return mapType(Type.getType(desc), classMap).getDescriptor();
    }

    // ------------------------------------------------------------------ diagnostics

    private static boolean isJdkName(String name) {
        return name.startsWith("java/") || name.startsWith("javax/") || name.startsWith("jdk/")
                || name.startsWith("sun/") || name.startsWith("com/sun/");
    }

    /**
     * Adds the transitive closure of non-JDK, non-server-library classes referenced as supertypes by
     * the target classes (Guava, authlib, ...), read from the cached Paper 26.1.2 libraries.
     */
    private static List<Path> completeExternalHierarchy(Path root, Map<String, ClassInfo> target) throws IOException {
        Path libs = root.resolve(".cache/paper-bootstrap-26.1.2/libraries");
        List<Path> usedJars = new ArrayList<>();
        if (!Files.isDirectory(libs)) {
            return usedJars;
        }
        List<Path> jars = new ArrayList<>();
        try (Stream<Path> s = Files.walk(libs)) {
            s.filter(Files::isRegularFile).filter(p -> {
                String n = p.getFileName().toString();
                return n.endsWith(".jar") && !n.contains("-sources") && !n.contains("-javadoc");
            }).sorted().forEach(jars::add);
        }
        Map<String, Path> classToJar = new HashMap<>();
        for (Path jar : jars) {
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                for (ZipEntry e : Collections.list(zip.entries())) {
                    String n = e.getName();
                    if (n.endsWith(".class") && !n.equals("module-info.class") && !n.startsWith("META-INF/versions/")) {
                        classToJar.putIfAbsent(n.substring(0, n.length() - 6), jar);
                    }
                }
            } catch (IOException ignored) {
                // not a readable zip; skip
            }
        }
        java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
        Set<String> queued = new HashSet<>();
        for (ClassInfo ci : target.values()) {
            enqueueMissing(ci, target, queue, queued);
        }
        Map<Path, ZipFile> open = new HashMap<>();
        int added = 0;
        int unresolved = 0;
        List<String> unresolvedNames = new ArrayList<>();
        Set<Path> used = new TreeSet<>();
        try {
            while (!queue.isEmpty()) {
                String name = queue.poll();
                if (target.containsKey(name) || isJdkName(name)) {
                    continue;
                }
                Path jar = classToJar.get(name);
                if (jar == null) {
                    unresolved++;
                    if (unresolvedNames.size() < 20) {
                        unresolvedNames.add(name);
                    }
                    continue;
                }
                ZipFile zf = open.get(jar);
                if (zf == null) {
                    zf = new ZipFile(jar.toFile());
                    open.put(jar, zf);
                }
                ZipEntry entry = zf.getEntry(name + ".class");
                if (entry == null) {
                    unresolved++;
                    continue;
                }
                byte[] bytes;
                try (InputStream in = zf.getInputStream(entry)) {
                    bytes = in.readAllBytes();
                }
                ClassInfo info = readClass(bytes, jar.getFileName() + "!" + name + ".class");
                target.put(info.name, info);
                added++;
                used.add(jar);
                enqueueMissing(info, target, queue, queued);
            }
        } finally {
            for (ZipFile zf : open.values()) {
                try {
                    zf.close();
                } catch (IOException ignored) {
                    // ignore
                }
            }
        }
        System.out.println("Target external hierarchy closure: added=" + added + " libraryJarsUsed=" + used.size()
                + " unresolved=" + unresolved);
        if (!unresolvedNames.isEmpty()) {
            System.out.println("  unresolved external ancestors: " + unresolvedNames);
        }
        usedJars.addAll(used);
        return usedJars;
    }

    private static void enqueueMissing(ClassInfo ci, Map<String, ClassInfo> target, java.util.ArrayDeque<String> queue,
            Set<String> queued) {
        if (ci.superName != null) {
            enqueueOne(ci.superName, target, queue, queued);
        }
        for (String i : ci.interfaces) {
            enqueueOne(i, target, queue, queued);
        }
    }

    private static void enqueueOne(String name, Map<String, ClassInfo> target, java.util.ArrayDeque<String> queue,
            Set<String> queued) {
        if (name != null && !name.isEmpty() && !target.containsKey(name) && !isJdkName(name) && queued.add(name)) {
            queue.add(name);
        }
    }

    private static void diagnoseTargetHierarchy(Map<String, ClassInfo> target) {
        int externalClasses = 0;
        Map<String, Integer> externalNames = new TreeMap<>();
        for (ClassInfo ci : target.values()) {
            List<String> supers = new ArrayList<>();
            if (ci.superName != null) {
                supers.add(ci.superName);
            }
            supers.addAll(ci.interfaces);
            boolean external = false;
            for (String s : supers) {
                if (!target.containsKey(s) && !isJdkName(s)) {
                    external = true;
                    externalNames.merge(s, 1, Integer::sum);
                }
            }
            if (external) {
                externalClasses++;
            }
        }
        System.out.println("Target classes with unindexed non-JDK ancestors/interfaces: " + externalClasses
                + " (distinct names: " + externalNames.size() + ")");
        int n = 0;
        for (Map.Entry<String, Integer> e : externalNames.entrySet()) {
            if (n++ < 15) {
                System.out.println("  external super/interface: " + e.getKey() + " (" + e.getValue() + ")");
            }
        }
        // Sanity: key target symbols must exist.
        String[][] checks = {
                {"net/minecraft/server/level/ServerPlayer", "getStats", "()Lnet/minecraft/stats/ServerStatsCounter;"},
                {"net/minecraft/nbt/CompoundTag", "<init>", "()V"},
                {"net/minecraft/nbt/CompoundTag", "get", "(Ljava/lang/String;)Lnet/minecraft/nbt/Tag;"},
                {"org/bukkit/craftbukkit/CraftServer", "getName", "()Ljava/lang/String;"},
        };
        for (String[] c : checks) {
            ClassInfo ci = target.get(c[0]);
            boolean found = false;
            if (ci != null) {
                for (String[] m : ci.methods) {
                    if (m[0].equals(c[1]) && m[1].equals(c[2])) {
                        found = true;
                        break;
                    }
                }
            }
            System.out.println("  target check " + c[0] + "." + c[1] + c[2] + " -> " + (found ? "OK" : "MISSING"));
        }
    }

    private static void diagnoseSources(SourceData src, Map<String, ClassInfo> target) {
        // Count mapped classes whose target exists, and sample examples for tests.
        int classTargetExists = 0;
        int classTargetMissing = 0;
        List<String> missingExamples = new ArrayList<>();
        for (SourceClass sc : src.classes.values()) {
            if (!sc.spigot.equals(sc.mojang)) {
                if (target.containsKey(sc.mojang)) {
                    classTargetExists++;
                } else {
                    classTargetMissing++;
                    if (missingExamples.size() < 5) {
                        missingExamples.add(sc.spigot + " -> " + sc.mojang);
                    }
                }
            }
        }
        System.out.println("  [" + src.version + "] renamed classes with target=" + classTargetExists
                + " missingTarget=" + classTargetMissing);
        for (String s : missingExamples) {
            System.out.println("    missing class target example: " + s);
        }
        // Find concrete member mapping examples (target method/field present) and inheritance examples.
        int sampleCount = 0;
        int inheritableSamples = 0;
        for (SourceClass sc : src.classes.values()) {
            if (sampleCount < 8 && !sc.spigot.equals(sc.mojang) && target.containsKey(sc.mojang)) {
                for (String[] m : sc.methods) {
                    ClassInfo ti = findMember(target, sc.mojang, m[2], m[3], true);
                    if (ti != null) {
                        System.out.println("    example method: " + sc.spigot + "." + m[0] + m[1] + " -> "
                                + sc.mojang + "." + m[2] + m[3]);
                        sampleCount++;
                        break;
                    }
                }
            }
            // sample where target declares the member in a supertype (simple inheritance example)
            if (inheritableSamples < 3 && !sc.spigot.equals(sc.mojang) && target.containsKey(sc.mojang)) {
                for (String[] m : sc.methods) {
                    if (m[2].equals("<init>") || m[2].equals("<clinit>")) {
                        continue;
                    }
                    ClassInfo ownerInfo = target.get(sc.mojang);
                    DirectMember direct = directMember(ownerInfo, m[2], m[3], true);
                    if (direct == null) {
                        ClassInfo inherited = findMember(target, sc.mojang, m[2], m[3], true);
                        if (inherited != null) {
                            System.out.println("    possible inherited example: " + sc.spigot + "." + m[0] + m[1]
                                    + " (declared on " + inherited.name + " as " + m[2] + m[3] + ") target class "
                                    + sc.mojang);
                            inheritableSamples++;
                            break;
                        }
                    }
                }
            }
        }
    }

    private record DirectMember(ClassInfo owner, String name, String desc) {
    }

    private static DirectMember directMember(ClassInfo ci, String name, String desc, boolean method) {
        if (ci == null) {
            return null;
        }
        List<String[]> list = method ? ci.methods : ci.fields;
        for (String[] m : list) {
            if (m[0].equals(name) && m[1].equals(desc)) {
                return new DirectMember(ci, name, desc);
            }
        }
        return null;
    }

    private static ClassInfo findMember(Map<String, ClassInfo> target, String owner, String name, String desc,
            boolean method) {
        List<String> work = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        work.add(owner);
        while (!work.isEmpty()) {
            String cur = work.remove(work.size() - 1);
            if (!seen.add(cur)) {
                continue;
            }
            ClassInfo ci = target.get(cur);
            if (ci == null) {
                continue;
            }
            if (directMember(ci, name, desc, method) != null) {
                return ci;
            }
            if (ci.superName != null) {
                work.add(ci.superName);
            }
            work.addAll(ci.interfaces);
        }
        return null;
    }

    // ------------------------------------------------------------------ writers

    private static void writeTarget(Path out, Map<String, ClassInfo> target) throws IOException {
        try (DataOutputStream d = new DataOutputStream(new BufferedOutputStream(
                new GZIPOutputStream(new BufferedOutputStream(Files.newOutputStream(out)))))) {
            d.writeInt(MAGIC_TARGET);
            d.writeInt(FORMAT_VERSION);
            d.writeInt(target.size());
            for (ClassInfo ci : target.values()) { // TreeMap sorted by name
                d.writeUTF(ci.name);
                d.writeUTF(ci.superName == null ? "" : ci.superName);
                d.writeInt(ci.interfaces.size());
                for (String i : ci.interfaces) {
                    d.writeUTF(i);
                }
                List<String[]> methods = new ArrayList<>(ci.methods);
                methods.sort(Comparator.comparing((String[] a) -> a[0]).thenComparing(a -> a[1]));
                d.writeInt(methods.size());
                for (String[] m : methods) {
                    d.writeUTF(m[0]);
                    d.writeUTF(m[1]);
                    d.writeInt(Integer.parseInt(m[2]));
                }
                List<String[]> fields = new ArrayList<>(ci.fields);
                fields.sort(Comparator.comparing((String[] a) -> a[0]).thenComparing(a -> a[1]));
                d.writeInt(fields.size());
                for (String[] f : fields) {
                    d.writeUTF(f[0]);
                    d.writeUTF(f[1]);
                    d.writeInt(Integer.parseInt(f[2]));
                }
            }
        }
    }

    private static void writeSource(Path out, SourceData src) throws IOException {
        try (DataOutputStream d = new DataOutputStream(new BufferedOutputStream(
                new GZIPOutputStream(new BufferedOutputStream(Files.newOutputStream(out)))))) {
            d.writeInt(MAGIC_SOURCE);
            d.writeInt(FORMAT_VERSION);
            d.writeInt(src.classes.size());
            for (SourceClass sc : src.classes.values()) { // TreeMap sorted by spigot
                d.writeUTF(sc.spigot);
                d.writeUTF(sc.mojang);
                d.writeInt(sc.methods.size());
                for (String[] m : sc.methods) {
                    d.writeUTF(m[0]);
                    d.writeUTF(m[1]);
                    d.writeUTF(m[2]);
                    d.writeUTF(m[3]);
                    d.writeInt(Integer.parseInt(m[4]));
                }
                d.writeInt(sc.fields.size());
                for (String[] f : sc.fields) {
                    d.writeUTF(f[0]);
                    d.writeUTF(f[1]);
                    d.writeUTF(f[2]);
                    d.writeUTF(f[3]);
                    d.writeInt(Integer.parseInt(f[4]));
                }
            }
            d.writeInt(src.hierarchy.size());
            for (Map.Entry<String, String[]> e : src.hierarchy.entrySet()) {
                d.writeUTF(e.getKey());
                String[] node = e.getValue();
                d.writeUTF(node[0] == null ? "" : node[0]);
                d.writeInt(node.length - 1);
                for (int i = 1; i < node.length; i++) {
                    d.writeUTF(node[i]);
                }
            }
        }
    }

    private record Input(Path path, String sha256) {
    }

    private static void writeMetadata(Path out, Map<String, Input> inputs, Map<String, ClassInfo> target,
            SourceData s1111, SourceData s112) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"dataVersion\": \"").append(DATA_VERSION).append("\",\n");
        sb.append("  \"formatVersion\": ").append(FORMAT_VERSION).append(",\n");
        sb.append("  \"rulesetVersion\": \"1\",\n");
        sb.append("  \"targetServer\": \"26.1.2\",\n");
        sb.append("  \"inputs\": [\n");
        List<String> roles = new ArrayList<>(inputs.keySet());
        for (int i = 0; i < roles.size(); i++) {
            String role = roles.get(i);
            Input input = inputs.get(role);
            sb.append("    {\"role\": \"").append(role).append("\", \"file\": \"")
                    .append(input.path().getFileName().toString()).append("\", \"sha256\": \"")
                    .append(input.sha256()).append("\"}");
            sb.append(i + 1 < roles.size() ? ",\n" : "\n");
        }
        sb.append("  ],\n");
        sb.append("  \"counts\": {\n");
        sb.append("    \"targetClasses\": ").append(target.size()).append(",\n");
        sb.append("    \"source1_21_11Classes\": ").append(s1111.classes.size()).append(",\n");
        sb.append("    \"source1_21_11Methods\": ").append(s1111.methodCount).append(",\n");
        sb.append("    \"source1_21_11Fields\": ").append(s1111.fieldCount).append(",\n");
        sb.append("    \"source1_21_11Hierarchy\": ").append(s1111.hierarchy.size()).append(",\n");
        sb.append("    \"source1_21_8Classes\": ").append(s112.classes.size()).append(",\n");
        sb.append("    \"source1_21_8Methods\": ").append(s112.methodCount).append(",\n");
        sb.append("    \"source1_21_8Fields\": ").append(s112.fieldCount).append(",\n");
        sb.append("    \"source1_21_8Hierarchy\": ").append(s112.hierarchy.size()).append(",\n");
        sb.append("    \"source1_21_11AmbiguousMemberKeys\": ").append(s1111.ambiguousMemberKeys).append(",\n");
        sb.append("    \"source1_21_8AmbiguousMemberKeys\": ").append(s112.ambiguousMemberKeys).append("\n");
        sb.append("  }\n");
        sb.append("}\n");
        Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
    }
}
