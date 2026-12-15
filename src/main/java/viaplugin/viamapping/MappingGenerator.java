package viaplugin.viamapping;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayDeque;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Version-agnostic offline mapping generator for the vpm-3 mapping package format.
 *
 * <p>Inputs are real Paper server/API jars (plus the source version's reobf.tiny mapping) already
 * present in the local bootstrap cache. The generator never launches a Minecraft server and never
 * performs network access. Output is deterministic for identical inputs and tool version: all
 * collections are sorted and no timestamp is embedded in the package.</p>
 *
 * <p>The vpm-3 package keeps the vpm-2 binary record layout for target/source files (with format
 * header 3) and replaces hardcoded source lists in metadata with an ordered {@code sources} array.
 * Unsupported target/member mappings stay in the source data for diagnostics, but runtime
 * resolution only succeeds when the mapped target symbol exists (fail-closed).</p>
 */
public final class MappingGenerator {
    public static final int FORMAT_VERSION = 3;
    public static final String DATA_VERSION = "vpm-3";
    static final int MAGIC_TARGET = 0x56504D54; // VPMT
    static final int MAGIC_SOURCE = 0x56504D53; // VPMS
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().serializeNulls().create();
    private static final Pattern CB_TOKEN = Pattern.compile("org/bukkit/craftbukkit/(v[0-9A-Za-z_]+)/");

    private MappingGenerator() {
    }

    public record SourceSpec(String version, Path bootstrapDir) {
    }

    public record SourceInfo(String version, String craftBukkitToken, String mappingKind, String namingSystem,
                             String apiVersion, int classes, int renamedClasses, int methods, int fields, int hierarchy,
                             int ambiguousMemberKeys, int renamedClassesWithTarget, int renamedClassesMissingTarget,
                             int methodsResolved, int methodsMissingTarget, int methodsOwnerClassMissing,
                             int fieldsResolved, int fieldsMissingTarget, int fieldsOwnerClassMissing,
                             String resource, String resourceSha256, String serverSha256, String reobfSha256) {
    }

    public record Result(String dataVersion, int formatVersion, String targetVersion, String targetResource,
                         String targetSha256, int targetClasses, long targetMethods, long targetFields,
                         List<SourceInfo> sources, int conflicts, Map<String, Integer> conflictsByKind,
                         List<String> writtenFiles) {
    }

    public static Result generate(String targetVersion, Path targetBootstrapDir, List<SourceSpec> sources,
                                  Path outputDir) throws Exception {
        if (targetVersion == null || targetVersion.isBlank()) {
            throw new IllegalArgumentException("targetVersion is required");
        }
        if (sources == null || sources.isEmpty()) {
            throw new IllegalArgumentException("At least one source version is required");
        }
        List<SourceSpec> orderedSources = new ArrayList<>(sources);
        orderedSources.sort(Comparator.comparing(SourceSpec::version, MappingGenerator::compareVersions));
        Set<String> seenVersions = new TreeSet<>();
        for (SourceSpec s : orderedSources) {
            if (!seenVersions.add(s.version())) {
                throw new IllegalArgumentException("Duplicate source version: " + s.version());
            }
        }
        Files.createDirectories(outputDir);

        Path targetServer = findServerJar(targetBootstrapDir, targetVersion);
        Path targetApi = findPaperApi(targetBootstrapDir);
        Map<String, ClassInfo> target = new TreeMap<>();
        readJar(targetServer, target, "target-server");
        readJar(targetApi, target, "target-api");
        List<Path> targetLibraries = completeExternalHierarchy(targetBootstrapDir, target);
        System.out.printf("Target %s: classes=%,d methods=%,d fields=%,d (external hierarchy jars=%d)%n",
                targetVersion, target.size(), countMethods(target), countFields(target), targetLibraries.size());

        Map<String, SourceData> built = new LinkedHashMap<>();
        Map<String, String> tinyHashes = new LinkedHashMap<>();
        Map<String, String> serverHashes = new LinkedHashMap<>();
        Map<String, String> sourceResources = new LinkedHashMap<>();
        Map<String, SourceInfo> infos = new LinkedHashMap<>();

        for (SourceSpec spec : orderedSources) {
            Path srcServer = findServerJar(spec.bootstrapDir(), spec.version());
            Path tiny = resolveTiny(spec.bootstrapDir(), srcServer, spec.version());
            String tinySha = sha256(tiny);
            String serverSha = sha256(srcServer);
            SourceData src = buildSource(spec.version(), srcServer, tiny, target);
            built.put(spec.version(), src);
            tinyHashes.put(spec.version(), tinySha);
            serverHashes.put(spec.version(), serverSha);
            String token = detectToken(src);
            String resource = "source-" + spec.version() + ".bin.gz";
            Path out = outputDir.resolve(resource);
            writeSource(out, src);
            String resSha = sha256(out);
            sourceResources.put(spec.version(), resSha);
            String apiVersion = findApiVersion(spec.bootstrapDir());
            Coverage coverage = computeCoverage(src, target);
            SourceInfo info = new SourceInfo(spec.version(), token, "spigot-reobf-tiny",
                    "MOJANG_CLASS_NAMES_SPIGOT_MEMBERS", apiVersion, src.classes.size(), src.classRenameCount,
                    src.methodCount, src.fieldCount, src.hierarchy.size(), src.ambiguousMemberKeys,
                    coverage.renamedWithTarget, coverage.renamedMissingTarget,
                    coverage.methodsResolved, coverage.methodsMissing, coverage.methodsOwnerMissing,
                    coverage.fieldsResolved, coverage.fieldsMissing, coverage.fieldsOwnerMissing,
                    resource, resSha, serverSha, tinySha);
            infos.put(spec.version(), info);
            System.out.printf("Source %-8s token=%s classes=%,d renamed=%,d methods=%,d fields=%,d resolved(m/f)=%,d/%,d "
                            + "missing(m/f)=%,d/%,d ownerMissing(m/f)=%,d/%,d%n",
                    spec.version(), token, src.classes.size(), src.classRenameCount, src.methodCount, src.fieldCount,
                    coverage.methodsResolved, coverage.fieldsResolved, coverage.methodsMissing, coverage.fieldsMissing,
                    coverage.methodsOwnerMissing, coverage.fieldsOwnerMissing);
        }

        // ---------------------------------------------------------------- conflicts across source versions
        List<Map<String, Object>> conflicts = computeConflicts(built);
        Map<String, Integer> byKind = new TreeMap<>();
        for (Map<String, Object> c : conflicts) {
            byKind.merge(String.valueOf(c.get("kind")), 1, Integer::sum);
        }
        Path conflictsFile = outputDir.resolve("conflicts.json");
        JsonArray conflictsJson = new JsonArray();
        for (Map<String, Object> c : conflicts) {
            conflictsJson.add(GSON.toJsonTree(c));
        }
        JsonObject conflictsRoot = new JsonObject();
        conflictsRoot.addProperty("schema", "via-mapping-conflicts/v1");
        conflictsRoot.addProperty("target", targetVersion);
        conflictsRoot.addProperty("count", conflicts.size());
        conflictsRoot.add("byKind", GSON.toJsonTree(byKind));
        conflictsRoot.add("conflicts", conflictsJson);
        Files.writeString(conflictsFile, GSON.toJson(conflictsRoot) + "\n", StandardCharsets.UTF_8);
        String conflictsSha = sha256(conflictsFile);

        // ---------------------------------------------------------------- target index
        Path targetFile = outputDir.resolve("target-index.bin.gz");
        writeTarget(targetFile, target);
        String targetSha = sha256(targetFile);

        // ---------------------------------------------------------------- metadata
        JsonObject metadata = buildMetadata(targetVersion, targetBootstrapDir, targetServer, targetApi, targetLibraries,
                target, targetFile, targetSha, orderedSources, infos, sourceResources, tinyHashes, serverHashes,
                conflictsFile, conflictsSha, conflicts, byKind);
        Path metadataFile = outputDir.resolve("metadata.json");
        Files.writeString(metadataFile, GSON.toJson(metadata) + "\n", StandardCharsets.UTF_8);

        List<String> written = new ArrayList<>();
        try (Stream<Path> s = Files.list(outputDir)) {
            s.filter(Files::isRegularFile).sorted().forEach(p -> written.add(p.getFileName().toString()));
        }
        List<SourceInfo> sourceInfos = new ArrayList<>(infos.values());
        Result result = new Result(DATA_VERSION, FORMAT_VERSION, targetVersion, "target-index.bin.gz", targetSha,
                target.size(), countMethods(target), countFields(target), sourceInfos, conflicts.size(), byKind, written);
        System.out.printf("Package: dataVersion=%s format=%d target=%s conflicts=%,d %s written=%s%n",
                DATA_VERSION, FORMAT_VERSION, targetVersion, conflicts.size(), byKind, written);
        return result;
    }

    static int compareVersions(String a, String b) {
        String[] pa = a.split("[^0-9A-Za-z]+");
        String[] pb = b.split("[^0-9A-Za-z]+");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            String x = i < pa.length ? pa[i] : "0";
            String y = i < pb.length ? pb[i] : "0";
            int c;
            try {
                c = Long.compare(Long.parseLong(x), Long.parseLong(y));
            } catch (NumberFormatException ex) {
                c = x.compareTo(y);
            }
            if (c != 0) return c;
        }
        return a.compareTo(b);
    }

    // ------------------------------------------------------------------ input resolution

    static Path findServerJar(Path bootstrapDir, String version) throws IOException {
        Path expected = bootstrapDir.resolve("versions").resolve(version).resolve("paper-" + version + ".jar");
        if (Files.isRegularFile(expected)) {
            return expected;
        }
        Path versions = bootstrapDir.resolve("versions");
        if (Files.isDirectory(versions)) {
            try (Stream<Path> s = Files.walk(versions, 3)) {
                Path found = s.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().matches("paper-.+\\.jar"))
                        .max(Comparator.comparing(p -> p.getFileName().toString())).orElse(null);
                if (found != null) {
                    return found;
                }
            }
        }
        throw new IOException("No patched Paper server jar for " + version + " under " + bootstrapDir
                + " (expected versions/" + version + "/paper-" + version + ".jar; run ViaMapping fetch first)");
    }

    static Path findPaperApi(Path bootstrapDir) throws IOException {
        Path libs = bootstrapDir.resolve("libraries");
        if (!Files.isDirectory(libs)) {
            throw new IOException("Paper API libraries directory missing: " + libs);
        }
        try (Stream<Path> s = Files.walk(libs, 8)) {
            return s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().matches("paper-api-.+\\.jar"))
                    .filter(p -> !p.getFileName().toString().contains("-sources")
                            && !p.getFileName().toString().contains("-javadoc"))
                    .max(Comparator.comparing(p -> p.getFileName().toString()))
                    .orElseThrow(() -> new IOException("paper-api jar not found under " + libs));
        }
    }

    static String findApiVersion(Path bootstrapDir) {
        try {
            String name = findPaperApi(bootstrapDir).getFileName().toString();
            if (name.startsWith("paper-api-") && name.endsWith(".jar")) {
                return name.substring("paper-api-".length(), name.length() - 4);
            }
        } catch (IOException ignored) {
            // optional metadata
        }
        return null;
    }

    static Path resolveTiny(Path bootstrapDir, Path serverJar, String version) throws IOException {
        Path cached = bootstrapDir.resolve("META-INF").resolve("mappings").resolve("reobf.tiny");
        if (Files.isRegularFile(cached)) {
            return cached;
        }
        try (ZipFile zip = new ZipFile(serverJar.toFile())) {
            ZipEntry entry = zip.getEntry("META-INF/mappings/reobf.tiny");
            if (entry == null) {
                throw new IOException("No reobf.tiny in " + serverJar + " (unsupported mapping mechanism for " + version + ")");
            }
            Files.createDirectories(cached.getParent());
            try (InputStream in = zip.getInputStream(entry)) {
                Files.copy(in, cached, StandardCopyOption.REPLACE_EXISTING);
            }
            return cached;
        }
    }

    private static String detectToken(SourceData src) {
        Set<String> tokens = new TreeSet<>();
        for (SourceClass sc : src.classes.values()) {
            Matcher m = CB_TOKEN.matcher(sc.spigot);
            if (m.find()) {
                tokens.add(m.group(1));
            }
        }
        return tokens.size() == 1 ? tokens.iterator().next() : (tokens.isEmpty() ? null : String.join("|", tokens));
    }

    // ------------------------------------------------------------------ class reading

    static final class ClassInfo {
        String name;
        String superName;
        List<String> interfaces = List.of();
        List<String[]> methods = new ArrayList<>();
        List<String[]> fields = new ArrayList<>();

        boolean sameShape(ClassInfo o) {
            return name.equals(o.name) && java.util.Objects.equals(superName, o.superName)
                    && interfaces.equals(o.interfaces) && sameMembers(methods, o.methods)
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
            public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
                info.name = name;
                info.superName = superName;
                info.interfaces = interfaces == null ? List.of() : List.of(interfaces);
            }

            @Override
            public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
                info.fields.add(new String[]{name, descriptor, Integer.toString(access)});
                return null;
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                info.methods.add(new String[]{name, descriptor, Integer.toString(access)});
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
                ClassInfo info = readClass(bytes, jar.getFileName() + "!" + entryName);
                ClassInfo prior = into.get(info.name);
                if (prior != null) {
                    duplicates++;
                } else {
                    into.put(info.name, info);
                    added++;
                }
            }
        }
        System.out.printf("Read %-14s %-40s classes=%,d added=%,d duplicates=%,d%n",
                role, jar.getFileName(), added + duplicates, added, duplicates);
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
        List<String[]> methods = new ArrayList<>(); // spigotName, spigotDesc, targetName, targetDesc, access
        List<String[]> fields = new ArrayList<>();
    }

    static final class SourceData {
        String version;
        Path tinyPath;
        Path serverJar;
        Map<String, SourceClass> classes = new TreeMap<>();
        Map<String, String[]> hierarchy = new TreeMap<>();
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
        Map<String, String> forward = new HashMap<>();
        for (ClassBlock b : blocks) {
            String prior = forward.put(b.mojang, b.spigot);
            if (prior != null && !prior.equals(b.spigot)) {
                throw new IllegalStateException("Conflicting mojang class mapping for " + b.mojang);
            }
        }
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
                if (!b.mojang.equals(b.spigot)) {
                    src.classRenameCount++;
                }
            }
            Set<String> keys = seenMemberKeys.computeIfAbsent(b.spigot, k -> new HashSet<>());
            for (MemberLine m : b.methods) {
                String spigotDesc = mapMethodDesc(m.mojangDesc, forward);
                String key = "m\0" + m.spigotName + "\0" + spigotDesc;
                if (!keys.add(key)) {
                    boolean same = false;
                    for (String[] existing : sc.methods) {
                        if (existing[0].equals(m.spigotName) && existing[1].equals(spigotDesc)) {
                            if (existing[2].equals(m.mojangName) && existing[3].equals(m.mojangDesc)) {
                                same = true;
                            }
                            break;
                        }
                    }
                    if (same) {
                        continue;
                    }
                    src.ambiguousMemberKeys++;
                }
                sc.methods.add(new String[]{m.spigotName, spigotDesc, m.mojangName, m.mojangDesc, "-1"});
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
                }
                sc.fields.add(new String[]{f.spigotName, spigotDesc, f.mojangName, f.mojangDesc, "-1"});
                src.fieldCount++;
            }
        }
        for (SourceClass sc : src.classes.values()) {
            sc.methods.sort(Comparator.comparing((String[] a) -> a[0]).thenComparing(a -> a[1]));
            sc.fields.sort(Comparator.comparing((String[] a) -> a[0]).thenComparing(a -> a[1]));
        }

        // old hierarchy in the spigot name space; also attach declaration access flags.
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
            }
        }
        System.out.printf("Source %-8s classes=%,d renamed=%,d methods=%,d fields=%,d hierarchy=%,d mappedFromJar=%,d missingFromJar=%,d ambiguous=%,d%n",
                version, src.classes.size(), src.classRenameCount, src.methodCount, src.fieldCount,
                src.hierarchy.size(), mappedFromJar, missingFromJar, src.ambiguousMemberKeys);
        return src;
    }

    private static void appendAccess(List<String[]> mappings, List<String[]> declarations) {
        Map<String, String> flags = new HashMap<>();
        for (String[] d : declarations) {
            flags.put(d[0] + "\0" + d[1], d[2]);
        }
        mappings.replaceAll(m -> new String[]{m[0], m[1], m[2], m[3], flags.getOrDefault(m[2] + "\0" + m[3], "-1")});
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

    // ------------------------------------------------------------------ hierarchy closure

    private static boolean isJdkName(String name) {
        return name.startsWith("java/") || name.startsWith("javax/") || name.startsWith("jdk/")
                || name.startsWith("sun/") || name.startsWith("com/sun/");
    }

    private static List<Path> completeExternalHierarchy(Path bootstrapDir, Map<String, ClassInfo> target) throws IOException {
        Path libs = bootstrapDir.resolve("libraries");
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
                // skip unreadable zip
            }
        }
        ArrayDeque<String> queue = new ArrayDeque<>();
        Set<String> queued = new HashSet<>();
        for (ClassInfo ci : target.values()) {
            enqueueMissing(ci, target, queue, queued);
        }
        Map<Path, ZipFile> open = new HashMap<>();
        Set<Path> used = new TreeSet<>();
        try {
            while (!queue.isEmpty()) {
                String name = queue.poll();
                if (target.containsKey(name) || isJdkName(name)) {
                    continue;
                }
                Path jar = classToJar.get(name);
                if (jar == null) {
                    continue;
                }
                ZipFile zf = open.get(jar);
                if (zf == null) {
                    zf = new ZipFile(jar.toFile());
                    open.put(jar, zf);
                }
                ZipEntry entry = zf.getEntry(name + ".class");
                if (entry == null) {
                    continue;
                }
                byte[] bytes;
                try (InputStream in = zf.getInputStream(entry)) {
                    bytes = in.readAllBytes();
                }
                ClassInfo info = readClass(bytes, jar.getFileName() + "!" + name + ".class");
                target.put(info.name, info);
                used.add(jar);
                enqueueMissing(info, target, queue, queued);
            }
        } finally {
            for (ZipFile zf : open.values()) {
                zf.close();
            }
        }
        usedJars.addAll(used);
        return usedJars;
    }

    private static void enqueueMissing(ClassInfo ci, Map<String, ClassInfo> target, ArrayDeque<String> queue, Set<String> queued) {
        enqueueOne(ci.superName, target, queue, queued);
        for (String i : ci.interfaces) {
            enqueueOne(i, target, queue, queued);
        }
    }

    private static void enqueueOne(String name, Map<String, ClassInfo> target, ArrayDeque<String> queue, Set<String> queued) {
        if (name != null && !name.isEmpty() && !target.containsKey(name) && queued.add(name)) {
            queue.add(name);
        }
    }

    // ------------------------------------------------------------------ coverage / diagnostics

    private record Coverage(int renamedWithTarget, int renamedMissingTarget,
                            int methodsResolved, int methodsMissing, int methodsOwnerMissing,
                            int fieldsResolved, int fieldsMissing, int fieldsOwnerMissing) {
    }

    private static Coverage computeCoverage(SourceData src, Map<String, ClassInfo> target) {
        int renamedWithTarget = 0;
        int renamedMissing = 0;
        int methodsResolved = 0;
        int methodsMissing = 0;
        int methodsOwnerMissing = 0;
        int fieldsResolved = 0;
        int fieldsMissing = 0;
        int fieldsOwnerMissing = 0;
        for (SourceClass sc : src.classes.values()) {
            boolean renamed = !sc.spigot.equals(sc.mojang);
            boolean classExists = target.containsKey(sc.mojang);
            if (renamed) {
                if (classExists) {
                    renamedWithTarget++;
                } else {
                    renamedMissing++;
                }
            }
            if (!classExists) {
                methodsOwnerMissing += sc.methods.size();
                fieldsOwnerMissing += sc.fields.size();
                continue;
            }
            for (String[] m : sc.methods) {
                if (findMember(target, sc.mojang, m[2], m[3], true) != null) {
                    methodsResolved++;
                } else {
                    methodsMissing++;
                }
            }
            for (String[] f : sc.fields) {
                if (findMember(target, sc.mojang, f[2], f[3], false) != null) {
                    fieldsResolved++;
                } else {
                    fieldsMissing++;
                }
            }
        }
        return new Coverage(renamedWithTarget, renamedMissing, methodsResolved, methodsMissing, methodsOwnerMissing,
                fieldsResolved, fieldsMissing, fieldsOwnerMissing);
    }

    private static ClassInfo findMember(Map<String, ClassInfo> target, String owner, String name, String desc, boolean method) {
        ArrayDeque<String> work = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        work.push(owner);
        while (!work.isEmpty()) {
            String cur = work.pop();
            if (!seen.add(cur)) {
                continue;
            }
            ClassInfo ci = target.get(cur);
            if (ci == null) {
                continue;
            }
            List<String[]> list = method ? ci.methods : ci.fields;
            for (String[] m : list) {
                if (m[0].equals(name) && m[1].equals(desc)) {
                    return ci;
                }
            }
            if (ci.superName != null) {
                work.push(ci.superName);
            }
            for (String iface : ci.interfaces) {
                work.push(iface);
            }
        }
        return null;
    }

    private static long countMethods(Map<String, ClassInfo> target) {
        long n = 0;
        for (ClassInfo ci : target.values()) {
            n += ci.methods.size();
        }
        return n;
    }

    private static long countFields(Map<String, ClassInfo> target) {
        long n = 0;
        for (ClassInfo ci : target.values()) {
            n += ci.fields.size();
        }
        return n;
    }

    // ------------------------------------------------------------------ conflicts

    private static List<Map<String, Object>> computeConflicts(Map<String, SourceData> sources) {
        List<Map<String, Object>> out = new ArrayList<>();
        TreeMap<String, TreeMap<String, String>> classTargets = new TreeMap<>();
        TreeMap<String, TreeMap<String, String>> memberTargets = new TreeMap<>();
        TreeMap<String, String> memberKind = new TreeMap<>();
        for (Map.Entry<String, SourceData> e : sources.entrySet()) {
            String version = e.getKey();
            for (SourceClass sc : e.getValue().classes.values()) {
                classTargets.computeIfAbsent(sc.spigot, k -> new TreeMap<>()).put(version, sc.mojang);
                for (String[] m : sc.methods) {
                    String key = sc.spigot + "#m:" + m[0] + " " + m[1];
                    memberTargets.computeIfAbsent(key, k -> new TreeMap<>())
                            .put(version, sc.mojang + "#" + m[2] + " " + m[3]);
                    memberKind.put(key, "METHOD");
                }
                for (String[] f : sc.fields) {
                    String key = sc.spigot + "#f:" + f[0] + " " + f[1];
                    memberTargets.computeIfAbsent(key, k -> new TreeMap<>())
                            .put(version, sc.mojang + "#" + f[2] + " " + f[3]);
                    memberKind.put(key, "FIELD");
                }
            }
        }
        for (Map.Entry<String, TreeMap<String, String>> e : classTargets.entrySet()) {
            if (new HashSet<>(e.getValue().values()).size() > 1) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("kind", "CLASS_TARGET_CONFLICT");
                c.put("key", e.getKey());
                c.put("byVersion", e.getValue());
                c.put("runtimePolicy", "per-class/plugin source lock; ambiguous source without agreement fails closed");
                out.add(c);
            }
        }
        for (Map.Entry<String, TreeMap<String, String>> e : memberTargets.entrySet()) {
            if (new HashSet<>(e.getValue().values()).size() > 1) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("kind", "MEMBER_TARGET_CONFLICT");
                c.put("memberKind", memberKind.get(e.getKey()));
                c.put("key", e.getKey());
                c.put("byVersion", e.getValue());
                c.put("runtimePolicy", "per-class/plugin source lock; ambiguous source without agreement fails closed");
                out.add(c);
            }
        }
        out.sort(Comparator.comparing((Map<String, Object> c) -> String.valueOf(c.get("kind")))
                .thenComparing(c -> String.valueOf(c.get("key"))));
        return out;
    }

    // ------------------------------------------------------------------ writers

    private static void writeTarget(Path out, Map<String, ClassInfo> target) throws IOException {
        try (DataOutputStream d = new DataOutputStream(new BufferedOutputStream(
                new GZIPOutputStream(new BufferedOutputStream(Files.newOutputStream(out)))))) {
            d.writeInt(MAGIC_TARGET);
            d.writeInt(FORMAT_VERSION);
            d.writeInt(target.size());
            for (ClassInfo ci : target.values()) {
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
            for (SourceClass sc : src.classes.values()) {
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

    private static JsonObject buildMetadata(String targetVersion, Path targetBootstrapDir, Path targetServer,
                                            Path targetApi, List<Path> targetLibraries, Map<String, ClassInfo> target,
                                            Path targetFile, String targetSha, List<SourceSpec> orderedSources,
                                            Map<String, SourceInfo> infos, Map<String, String> sourceResources,
                                            Map<String, String> tinyHashes, Map<String, String> serverHashes,
                                            Path conflictsFile, String conflictsSha,
                                            List<Map<String, Object>> conflicts, Map<String, Integer> byKind) throws IOException {
        JsonObject root = new JsonObject();
        root.addProperty("dataVersion", DATA_VERSION);
        root.addProperty("formatVersion", FORMAT_VERSION);
        root.addProperty("rulesetVersion", "1");
        root.addProperty("targetServer", targetVersion);
        root.addProperty("targetBuild", detectBuild(targetBootstrapDir));
        root.addProperty("targetRuntimeMapping", "mojang-unversioned");
        JsonObject targetObj = new JsonObject();
        targetObj.addProperty("resource", "target-index.bin.gz");
        targetObj.addProperty("sha256", targetSha);
        targetObj.addProperty("classes", target.size());
        targetObj.addProperty("methods", countMethods(target));
        targetObj.addProperty("fields", countFields(target));
        targetObj.addProperty("serverFile", targetServer.getFileName().toString());
        targetObj.addProperty("serverSha256", sha256(targetServer));
        targetObj.addProperty("apiFile", targetApi.getFileName().toString());
        targetObj.addProperty("apiSha256", sha256(targetApi));
        targetObj.addProperty("license", "Paper server/API jars are not redistributed; see THIRD_PARTY_NOTICES.md");
        root.add("target", targetObj);

        JsonArray sources = new JsonArray();
        for (SourceSpec spec : orderedSources) {
            SourceInfo info = infos.get(spec.version());
            JsonObject s = new JsonObject();
            s.addProperty("version", spec.version());
            s.addProperty("resource", info.resource());
            s.addProperty("sha256", info.resourceSha256());
            s.addProperty("classes", info.classes());
            s.addProperty("renamedClasses", info.renamedClasses());
            s.addProperty("methods", info.methods());
            s.addProperty("fields", info.fields());
            s.addProperty("hierarchy", info.hierarchy());
            s.addProperty("ambiguousMemberKeys", info.ambiguousMemberKeys());
            s.addProperty("craftBukkitToken", info.craftBukkitToken());
            s.addProperty("mappingKind", info.mappingKind());
            s.addProperty("namingSystem", info.namingSystem());
            s.addProperty("apiVersion", info.apiVersion());
            s.addProperty("javaRequirement", detectJavaRequirement(spec.version()));
            s.addProperty("serverJar", "paper-" + spec.version() + ".jar");
            s.addProperty("serverSha256", info.serverSha256());
            s.addProperty("reobfSha256", info.reobfSha256());
            s.addProperty("license", "reobf.tiny-derived mapping data: GPL-3.0 provenance; separate data pack");
            JsonObject cov = new JsonObject();
            cov.addProperty("renamedClassesWithTarget", info.renamedClassesWithTarget());
            cov.addProperty("renamedClassesMissingTarget", info.renamedClassesMissingTarget());
            cov.addProperty("methodsResolved", info.methodsResolved());
            cov.addProperty("methodsMissingTarget", info.methodsMissingTarget());
            cov.addProperty("methodsOwnerClassMissing", info.methodsOwnerClassMissing());
            cov.addProperty("fieldsResolved", info.fieldsResolved());
            cov.addProperty("fieldsMissingTarget", info.fieldsMissingTarget());
            cov.addProperty("fieldsOwnerClassMissing", info.fieldsOwnerClassMissing());
            s.add("coverage", cov);
            sources.add(s);
        }
        root.add("sources", sources);

        JsonObject counts = new JsonObject();
        counts.addProperty("targetClasses", target.size());
        counts.addProperty("sourceVersions", orderedSources.size());
        for (SourceInfo info : infos.values()) {
            String suffix = info.version().replace('.', '_').replace('-', '_');
            counts.addProperty("source" + suffix + "Classes", info.classes());
            counts.addProperty("source" + suffix + "Methods", info.methods());
            counts.addProperty("source" + suffix + "Fields", info.fields());
            counts.addProperty("source" + suffix + "Hierarchy", info.hierarchy());
            counts.addProperty("source" + suffix + "MissingClasses", info.renamedClassesMissingTarget());
            counts.addProperty("source" + suffix + "MissingMethods", info.methodsMissingTarget());
            counts.addProperty("source" + suffix + "MissingFields", info.fieldsMissingTarget());
            counts.addProperty("source" + suffix + "OwnerMissingMethods", info.methodsOwnerClassMissing());
            counts.addProperty("source" + suffix + "OwnerMissingFields", info.fieldsOwnerClassMissing());
        }
        counts.addProperty("conflictCount", conflicts.size());
        root.add("counts", counts);

        JsonObject conflictMeta = new JsonObject();
        conflictMeta.addProperty("resource", "conflicts.json");
        conflictMeta.addProperty("sha256", conflictsSha);
        conflictMeta.addProperty("count", conflicts.size());
        conflictMeta.add("byKind", GSON.toJsonTree(byKind));
        root.add("conflicts", conflictMeta);

        // Legacy-compatible inputs array (role -> file + sha256) used by existing tooling/tests.
        JsonArray inputs = new JsonArray();
        inputs.add(inputEntry("target-server", targetServer, targetServer.getFileName().toString()));
        inputs.add(inputEntry("target-api", targetApi, targetApi.getFileName().toString()));
        Path targetLibs = targetBootstrapDir.resolve("libraries");
        for (Path lib : targetLibraries) {
            String rel = targetLibs.relativize(lib).toString().replace('\\', '/');
            inputs.add(inputEntry("target-library:" + rel, lib, lib.getFileName().toString()));
        }
        for (SourceSpec spec : orderedSources) {
            Path srcServer = findServerJar(spec.bootstrapDir(), spec.version());
            Path tiny = resolveTiny(spec.bootstrapDir(), srcServer, spec.version());
            inputs.add(inputEntry("source-" + spec.version() + "-server", srcServer, srcServer.getFileName().toString()));
            inputs.add(inputEntry("source-" + spec.version() + "-reobf", tiny, "reobf.tiny"));
        }
        root.add("inputs", inputs);

        JsonObject provenance = new JsonObject();
        JsonArray resources = new JsonArray();
        resources.add(resource("target-server", targetServer, "Paper server jar (not redistributed)"));
        resources.add(resource("target-api", targetApi, "Paper API jar (not redistributed)"));
        for (Path lib : targetLibraries) {
            resources.add(resource("target-library", lib, "Paper dependency jar used for hierarchy closure (not redistributed)"));
        }
        for (SourceSpec spec : orderedSources) {
            Path srcServer = findServerJar(spec.bootstrapDir(), spec.version());
            Path tiny = resolveTiny(spec.bootstrapDir(), srcServer, spec.version());
            resources.add(resource("source-" + spec.version() + "-server", srcServer, "Paper server jar (not redistributed)"));
            resources.add(resource("source-" + spec.version() + "-reobf", tiny, "reobf.tiny (GPL-3.0-provenance mapping input; not Apache-2.0)"));
        }
        provenance.add("resources", resources);
        provenance.addProperty("note", "No timestamp is embedded so identical inputs/tools/config produce identical bytes. Fetch timestamps are kept in the local resource cache manifest.");
        root.add("provenance", provenance);
        return root;
    }

    private static JsonObject inputEntry(String role, Path file, String displayFile) throws IOException {
        JsonObject o = new JsonObject();
        o.addProperty("role", role);
        o.addProperty("file", displayFile);
        o.addProperty("sha256", sha256(file));
        return o;
    }

    private static JsonObject resource(String role, Path file, String license) throws IOException {
        JsonObject o = new JsonObject();
        o.addProperty("role", role);
        o.addProperty("file", file.getFileName().toString());
        o.addProperty("size", Files.size(file));
        o.addProperty("sha256", sha256(file));
        o.addProperty("license", license);
        return o;
    }

    private static String detectBuild(Path bootstrapDir) {
        try {
            Path versionJson = bootstrapDir.resolve("versions");
            if (Files.isDirectory(versionJson)) {
                try (Stream<Path> s = Files.walk(versionJson, 3)) {
                    Path jar = s.filter(Files::isRegularFile)
                            .filter(p -> p.getFileName().toString().matches("paper-.+\\.jar"))
                            .findFirst().orElse(null);
                    if (jar != null) {
                        try (ZipFile zip = new ZipFile(jar.toFile())) {
                            ZipEntry e = zip.getEntry("META-INF/MANIFEST.MF");
                            if (e != null) {
                                try (InputStream in = zip.getInputStream(e)) {
                                    for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\\r?\\n")) {
                                        if (line.startsWith("Implementation-Version:")) {
                                            return line.substring(line.indexOf(':') + 1).trim();
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (IOException ignored) {
            // optional metadata
        }
        return "unknown";
    }

    private static int detectJavaRequirement(String version) {
        try {
            String[] parts = version.split("\\.");
            int major = Integer.parseInt(parts[0]);
            if (major >= 26) {
                return 25;
            }
            if (major == 1 && parts.length > 1) {
                int minor = Integer.parseInt(parts[1]);
                if (minor >= 21) {
                    return 21;
                }
                if (minor >= 20) {
                    return 17;
                }
            }
        } catch (RuntimeException ignored) {
            // fall through
        }
        return 0;
    }

    public static String sha256(Path path) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new BufferedInputStream(Files.newInputStream(path))) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                }
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) {
                sb.append(String.format("%02x", b & 0xff));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
