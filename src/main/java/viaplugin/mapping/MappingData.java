package viaplugin.mapping;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import viaplugin.core.Hashing;
import java.io.ByteArrayInputStream;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * Immutable in-memory view of the compressed mapping resources bundled on the classpath.
 *
 * <p>This class is package-private: the public surface is {@link MappingEngine}.</p>
 */
final class MappingData {
    static final String METADATA_RESOURCE = "mappings/metadata.json";
    static final String TARGET_RESOURCE = "mappings/target-index.bin.gz";
    static final String SOURCE_1111_RESOURCE = "mappings/source-1.21.11.bin.gz";
    static final String SOURCE_112_RESOURCE = "mappings/source-1.21.8.bin.gz";

    static final int FORMAT_VERSION = 3;
    static final int LEGACY_FORMAT_VERSION = 2;
    static final int MAGIC_TARGET = 0x56504D54; // VPMT
    static final int MAGIC_SOURCE = 0x56504D53; // VPMS

    // Trust is anchored in the reviewed release, never in a hash supplied by an untrusted pack.
    static final String V3 = "88e0bb66be75a03581eedcee075a611342d2ccf4e045032d9e56f506d2e7d56a";
    static final String V2 = "0c7e24736e3925ddb672d0016a84c73db1c9f575bfd35ab58afc33defe2601b3";
    final MappingMetadata metadata;
    final TargetIndex target;
    /** Source mappings in ascending version order (for vpm-3: all sources listed in metadata). */
    final Map<String, SourceMapping> sources;
    final List<SourceMapping> sourceList;
    /** Source mappings sharing a CraftBukkit token; R6 has both 1.21.9 and 1.21.10. */
    final Map<String, List<SourceMapping>> sourcesByToken;
    // Compatibility aliases used by existing tests/reflection helpers; null if that source is absent.
    final SourceMapping source1111;
    final SourceMapping source112;

    private MappingData(MappingMetadata metadata, TargetIndex target, Map<String, SourceMapping> sources) {
        this.metadata = metadata;
        this.target = target;
        this.sources = Collections.unmodifiableMap(sources);
        List<SourceMapping> list = new ArrayList<>(sources.values());
        list.sort(Comparator.comparing(s -> s.version, MappingData::compareVersions));
        this.sourceList = Collections.unmodifiableList(list);
        Map<String, List<SourceMapping>> byToken = new LinkedHashMap<>();
        for (SourceMapping s : list) {
            if (s.token != null && !s.token.isEmpty()) {
                byToken.computeIfAbsent(s.token, k -> new ArrayList<>()).add(s);
            }
        }
        for (Map.Entry<String, List<SourceMapping>> e : byToken.entrySet()) {
            e.setValue(Collections.unmodifiableList(e.getValue()));
        }
        this.sourcesByToken = Collections.unmodifiableMap(byToken);
        this.source1111 = sources.get("1.21.11");
        this.source112 = sources.get("1.21.8");
    }

    static MappingData load() {
        return load(externalMappingsDir());
    }

    static MappingData load(Path directory) {
        byte[] bytes = read(directory, METADATA_RESOURCE, 256 * 1024);
        String digest = Hashing.sha256(bytes);
        if (!V3.equals(digest) && !V2.equals(digest)) {
            throw new IllegalStateException("Untrusted mapping metadata SHA-256: " + digest);
        }
        JsonObject root = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
        MappingMetadata metadata = readMetadata(root);
        int fmt = metadata.formatVersion();
        if (fmt != FORMAT_VERSION && fmt != LEGACY_FORMAT_VERSION) {
            throw new IllegalStateException("Unsupported mapping data format version "
                    + fmt + " (expected " + FORMAT_VERSION + " or legacy " + LEGACY_FORMAT_VERSION + ")");
        }
        boolean v3 = fmt == FORMAT_VERSION;
        if (v3 && !"vpm-3".equals(metadata.dataVersion())) {
            throw new IllegalStateException("Unexpected mapping data version '" + metadata.dataVersion()
                    + "' for format 3 (expected 'vpm-3')");
        }
        if (!v3 && !"vpm-2".equals(metadata.dataVersion())) {
            throw new IllegalStateException("Unexpected mapping data version '" + metadata.dataVersion()
                    + "' for format 2 (expected 'vpm-2')");
        }
        String targetResource = metadata.targetResource();
        if (!v3 && (targetResource == null || targetResource.isEmpty())) {
            targetResource = TARGET_RESOURCE;
        }
        String targetHash = v3 ? root.getAsJsonObject("target").get("sha256").getAsString()
                : "5ea126555dd5961a5fc03ce1110b67dbdcb6f3d87b6d401c427135ca44cf3b79";
        if (v3) verified(directory, "mappings/conflicts.json", root.getAsJsonObject("conflicts").get("sha256").getAsString());
        TargetIndex target = readTarget(verified(directory, targetResource, targetHash));
        Map<String, SourceMapping> loaded = new LinkedHashMap<>();
        if (v3) {
            if (metadata.sourceResources().isEmpty()) {
                throw new IllegalStateException("vpm-3 metadata has no sources array");
            }
            for (Map.Entry<String, String> e : metadata.sourceResources().entrySet()) {
                String version = e.getKey();
                String resource = e.getValue();
                if (!resource.startsWith("mappings/")) {
                    resource = "mappings/" + resource;
                }
                String token = metadata.sourceTokens().get(version);
                loaded.put(version, readSource(verified(directory, resource, metadata.sourceSha256().get(version)), version, token));
            }
        } else {
            // Legacy vpm-2 package: fixed two-source layout, compatible with the previously released data.
            loaded.put("1.21.8", readSource(verified(directory, SOURCE_112_RESOURCE, "289e0b35a37cdaba599b8433549dc094d19282d5617e2bf4e3bd04c94fd13cf1"), "1.21.8", "v1_21_R5"));
            loaded.put("1.21.11", readSource(verified(directory, SOURCE_1111_RESOURCE, "3842ef7e40f0a0f3345c3f34d25f5780509a6ec584dcf17ab616c6d2e55d2f1f"), "1.21.11", "v1_21_R7"));
        }
        return new MappingData(metadata, target, loaded);
    }

    /** Compares numeric dot-separated version labels (1.21.9 < 1.21.10 < 1.21.11). */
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

    private static Map<String, String> sortVersionMap(Map<String, String> input) {
        Map<String, String> sorted = new LinkedHashMap<>();
        input.keySet().stream().sorted(MappingData::compareVersions).forEach(k -> sorted.put(k, input.get(k)));
        return sorted;
    }

    /** Returns the source mapping for an exact version, or null when absent. */
    SourceMapping source(String version) {
        return version == null ? null : sources.get(version);
    }

    /** Returns all source mappings in ascending version order. */
    List<SourceMapping> allSources() {
        return sourceList;
    }

    /** Returns source mappings for a CraftBukkit token (e.g. R5/R6/R7), empty when unknown. */
    List<SourceMapping> sourcesForToken(String token) {
        return token == null ? List.of() : sourcesByToken.getOrDefault(token, List.of());
    }

    /**
     * Resolves an explicit source hint: an exact Minecraft version (e.g. 1.21.10) or a CraftBukkit
     * token (e.g. v1_21_R6). Returns an empty list when the hint is absent/unknown.
     */
    List<SourceMapping> sourcesForHint(String hint) {
        if (hint == null || hint.isBlank()) {
            return List.of();
        }
        SourceMapping exact = sources.get(hint);
        if (exact != null) {
            return List.of(exact);
        }
        List<SourceMapping> byToken = sourcesForToken(hint);
        if (!byToken.isEmpty()) {
            return byToken;
        }
        // Accept hints like "1.21.9" / "v1_21_R6" embedded in a longer label only when unambiguous.
        if (hint.startsWith("v")) {
            return sourcesForToken(hint);
        }
        return List.of();
    }

    private static InputStream verified(Path directory, String resource, String expected) {
        byte[] bytes = read(directory, resource, 12 * 1024 * 1024);
        if (!Hashing.sha256(bytes).equals(expected)) throw new IllegalStateException("Mapping SHA-256 mismatch: " + resource);
        return new ByteArrayInputStream(bytes);
    }

    private static byte[] read(Path directory, String resource, int limit) {
        try (InputStream in = open(directory, resource)) {
            byte[] bytes = in.readNBytes(limit + 1);
            if (bytes.length > limit) throw new IllegalStateException("Oversize mapping file: " + resource);
            return bytes;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read " + resource, e);
        }
    }

    private static InputStream open(Path externalDir, String resource) {
        if (externalDir != null) {
            Path file = externalDir.resolve(Path.of(resource).getFileName().toString());
            if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Mapping file not found in external mappings directory "
                        + externalDir + ": " + file.getFileName());
            }
            try {
                return Files.newInputStream(file);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to open external mapping file " + file, e);
            }
        }
        ClassLoader cl = MappingData.class.getClassLoader();
        InputStream in = cl == null ? null : cl.getResourceAsStream(resource);
        if (in == null) {
            in = MappingData.class.getResourceAsStream("/" + resource);
        }
        if (in == null) {
            throw new IllegalStateException("Mapping resource not found: " + resource
                    + " (no embedded mappings in this artifact; install the GPL-3.0 mapping data pack at "
                    + "plugins/ViaPlugin/mappings or set -Dviaplugin.mappingsDir=<dir>)");
        }
        return in;
    }

    /**
     * Mapping data may be embedded on the classpath (development/test build) or supplied as a
     * separately licensed external data pack (release build). Resolution order:
     * system property {@code viaplugin.mappingsDir}, environment {@code VIAPLUGIN_MAPPINGS_DIR},
     * then {@code plugins/ViaPlugin/mappings} and {@code mapping-data} relative to the server
     * working directory. An explicit setting must contain metadata.json (otherwise it fails closed).
     */
    private static Path externalMappingsDir() {
        String prop = System.getProperty("viaplugin.mappingsDir");
        if (prop != null && !prop.isBlank()) {
            Path dir = Path.of(prop).toAbsolutePath().normalize();
            if (!Files.isRegularFile(dir.resolve("metadata.json"))) {
                throw new IllegalStateException("External mappings directory has no metadata.json: " + dir);
            }
            return dir;
        }
        String env = System.getenv("VIAPLUGIN_MAPPINGS_DIR");
        if (env != null && !env.isBlank()) {
            Path dir = Path.of(env).toAbsolutePath().normalize();
            if (!Files.isRegularFile(dir.resolve("metadata.json"))) {
                throw new IllegalStateException("VIAPLUGIN_MAPPINGS_DIR has no metadata.json: " + dir);
            }
            return dir;
        }
        for (String candidate : new String[]{"plugins/ViaPlugin/mappings", "mapping-data"}) {
            Path dir = Path.of(candidate).toAbsolutePath().normalize();
            if (Files.isRegularFile(dir.resolve("metadata.json"))) {
                return dir;
            }
        }
        return null;
    }

    private static MappingMetadata readMetadata(JsonObject root) {
        String dataVersion = root.get("dataVersion").getAsString();
        int formatVersion = root.get("formatVersion").getAsInt();
        String rulesetVersion = root.get("rulesetVersion").getAsString();
        String targetServer = root.get("targetServer").getAsString();
        Map<String, String> inputSha = new LinkedHashMap<>();
        if (root.has("inputs")) {
            for (JsonElement element : root.getAsJsonArray("inputs")) {
                JsonObject o = element.getAsJsonObject();
                inputSha.put(o.get("role").getAsString(), o.get("sha256").getAsString());
            }
        }
        Map<String, Long> counts = new LinkedHashMap<>();
        if (root.has("counts")) {
            for (Map.Entry<String, JsonElement> e : root.getAsJsonObject("counts").entrySet()) {
                if (e.getValue().isJsonPrimitive() && e.getValue().getAsJsonPrimitive().isNumber()) {
                    counts.put(e.getKey(), e.getValue().getAsLong());
                }
            }
        }
        String targetResource = TARGET_RESOURCE;
        Map<String, String> sourceResources = new LinkedHashMap<>();
        Map<String, String> sourceTokens = new LinkedHashMap<>();
        Map<String, String> sourceSha = new LinkedHashMap<>();
        if (root.has("target") && root.get("target").isJsonObject()) {
            JsonObject targetObj = root.getAsJsonObject("target");
            if (targetObj.has("resource") && targetObj.get("resource").isJsonPrimitive()) {
                String res = targetObj.get("resource").getAsString();
                targetResource = res.startsWith("mappings/") ? res : "mappings/" + res;
            }
        }
        if (root.has("sources") && root.get("sources").isJsonArray()) {
            for (JsonElement element : root.getAsJsonArray("sources")) {
                JsonObject s = element.getAsJsonObject();
                String version = s.get("version").getAsString();
                String res = s.get("resource").getAsString();
                sourceResources.put(version, res);
                if (s.has("craftBukkitToken") && !s.get("craftBukkitToken").isJsonNull()) {
                    sourceTokens.put(version, s.get("craftBukkitToken").getAsString());
                }
                if (s.has("sha256") && !s.get("sha256").isJsonNull()) {
                    sourceSha.put(version, s.get("sha256").getAsString());
                }
            }
        }
        // Sort by version so loading order is deterministic even if metadata was hand-edited.
        Map<String, String> sortedSources = new LinkedHashMap<>();
        new java.util.TreeMap<>(sourceResources).forEach(sortedSources::put);
        return new MappingMetadata(dataVersion, formatVersion, rulesetVersion, targetServer,
                Collections.unmodifiableMap(inputSha), Collections.unmodifiableMap(counts),
                targetResource, Collections.unmodifiableMap(sortVersionMap(sortedSources)),
                Collections.unmodifiableMap(sourceTokens), Collections.unmodifiableMap(sourceSha));
    }

    private static TargetIndex readTarget(InputStream raw) {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(raw)))) {
            int magic = in.readInt();
            int format = in.readInt();
            if (magic != MAGIC_TARGET) {
                throw new IllegalStateException("Bad target index magic: 0x" + Integer.toHexString(magic));
            }
            if (format != FORMAT_VERSION && format != LEGACY_FORMAT_VERSION) {
                throw new IllegalStateException("Bad target index format: " + format);
            }
            int classCount = in.readInt();
            if (classCount < 0) {
                throw new IllegalStateException("Negative target class count");
            }
            Map<String, TargetClass> classes = new HashMap<>(classCount * 2);
            long methodCount = 0;
            long fieldCount = 0;
            for (int i = 0; i < classCount; i++) {
                String name = in.readUTF();
                String superName = in.readUTF();
                if (superName.isEmpty()) {
                    superName = null;
                }
                int ifaceCount = in.readInt();
                String[] interfaces = new String[ifaceCount];
                for (int j = 0; j < ifaceCount; j++) {
                    interfaces[j] = in.readUTF();
                }
                int methods = in.readInt();
                Map<String, Integer> methodSet = new HashMap<>(Math.max(16, methods * 2));
                for (int j = 0; j < methods; j++) {
                    String mName = in.readUTF();
                    String mDesc = in.readUTF();
                    methodSet.put(memberKey(mName, mDesc), in.readInt());
                }
                int fields = in.readInt();
                Map<String, Integer> fieldSet = new HashMap<>(Math.max(16, fields * 2));
                for (int j = 0; j < fields; j++) {
                    String fName = in.readUTF();
                    String fDesc = in.readUTF();
                    fieldSet.put(memberKey(fName, fDesc), in.readInt());
                }
                methodCount += methods;
                fieldCount += fields;
                classes.put(name, new TargetClass(name, superName, interfaces,
                        Collections.unmodifiableMap(methodSet), Collections.unmodifiableMap(fieldSet)));
            }
            return new TargetIndex(Collections.unmodifiableMap(classes), methodCount, fieldCount);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read bundled target index", e);
        }
    }

    private static SourceMapping readSource(InputStream raw, String version, String token) {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new GZIPInputStream(raw)))) {
            int magic = in.readInt();
            int format = in.readInt();
            if (magic != MAGIC_SOURCE) {
                throw new IllegalStateException("Bad source mapping magic: 0x" + Integer.toHexString(magic));
            }
            if (format != FORMAT_VERSION && format != LEGACY_FORMAT_VERSION) {
                throw new IllegalStateException("Bad source mapping format: " + format);
            }
            int classCount = in.readInt();
            Map<String, SourceClass> classes = new HashMap<>(classCount * 2);
            long methodCount = 0;
            long fieldCount = 0;
            for (int i = 0; i < classCount; i++) {
                String spigot = in.readUTF();
                String mojang = in.readUTF();
                int methods = in.readInt();
                Map<String, MemberTarget> methodMap = new HashMap<>(Math.max(16, methods * 2));
                for (int j = 0; j < methods; j++) {
                    String spigotName = in.readUTF();
                    String spigotDesc = in.readUTF();
                    String targetName = in.readUTF();
                    String targetDesc = in.readUTF();
                    methodMap.put(memberKey(spigotName, spigotDesc), new MemberTarget(targetName, targetDesc, in.readInt()));
                }
                int fields = in.readInt();
                Map<String, MemberTarget> fieldMap = new HashMap<>(Math.max(16, fields * 2));
                for (int j = 0; j < fields; j++) {
                    String spigotName = in.readUTF();
                    String spigotDesc = in.readUTF();
                    String targetName = in.readUTF();
                    String targetDesc = in.readUTF();
                    fieldMap.put(memberKey(spigotName, spigotDesc), new MemberTarget(targetName, targetDesc, in.readInt()));
                }
                methodCount += methods;
                fieldCount += fields;
                classes.put(spigot, new SourceClass(spigot, mojang,
                        Collections.unmodifiableMap(methodMap), Collections.unmodifiableMap(fieldMap)));
            }
            int hierarchyCount = in.readInt();
            Map<String, String[]> hierarchy = new HashMap<>(hierarchyCount * 2);
            for (int i = 0; i < hierarchyCount; i++) {
                String className = in.readUTF();
                String superName = in.readUTF();
                int ifaceCount = in.readInt();
                String[] node = new String[1 + ifaceCount];
                node[0] = superName;
                for (int j = 0; j < ifaceCount; j++) {
                    node[j + 1] = in.readUTF();
                }
                hierarchy.put(className, node);
            }
            return new SourceMapping(version, token, Collections.unmodifiableMap(classes),
                    Collections.unmodifiableMap(hierarchy), methodCount, fieldCount);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read bundled source mapping " + version, e);
        }
    }

    static String memberKey(String name, String desc) {
        return name + '\0' + desc;
    }

    // ------------------------------------------------------------------ data holders

    record MemberTarget(String name, String desc, int access) {
    }

    static final class TargetClass {
        final String name;
        final String superName;
        final String[] interfaces;
        final Map<String, Integer> methods;
        final Map<String, Integer> fields;

        TargetClass(String name, String superName, String[] interfaces, Map<String, Integer> methods, Map<String, Integer> fields) {
            this.name = name;
            this.superName = superName;
            this.interfaces = interfaces;
            this.methods = methods;
            this.fields = fields;
        }
    }

    static final class TargetIndex {
        final Map<String, TargetClass> classes;
        final long methodCount;
        final long fieldCount;

        TargetIndex(Map<String, TargetClass> classes, long methodCount, long fieldCount) {
            this.classes = classes;
            this.methodCount = methodCount;
            this.fieldCount = fieldCount;
        }

        boolean hasClass(String internalName) {
            return internalName != null && classes.containsKey(internalName);
        }

        boolean hasMethod(String owner, String name, String desc) {
            return memberExists(owner, name, desc, true);
        }

        boolean hasField(String owner, String name, String desc) {
            return memberExists(owner, name, desc, false);
        }

        boolean hasMember(String owner, String name, String desc, boolean method) {
            return memberExists(owner, name, desc, method);
        }

        private boolean memberExists(String owner, String name, String desc, boolean method) {
            if (owner == null || name == null || desc == null) {
                return false;
            }
            boolean constructor = method && "<init>".equals(name);
            if (method && "<clinit>".equals(name)) {
                return true;
            }
            if (!classes.containsKey(owner)) {
                if (!JdkIndex.isJdkClassName(owner)) {
                    return false;
                }
                JdkIndex.Kind kind = method
                        ? (constructor ? JdkIndex.Kind.CONSTRUCTOR : JdkIndex.Kind.METHOD)
                        : JdkIndex.Kind.FIELD;
                return JdkIndex.hasMember(owner, name, desc, kind);
            }
            String key = memberKey(name, desc);
            if (constructor) {
                TargetClass tc = classes.get(owner);
                return tc != null && tc.methods.containsKey(key);
            }
            ArrayDeque<String> work = new ArrayDeque<>();
            Set<String> seen = new HashSet<>();
            work.push(owner);

            while (!work.isEmpty()) {
                String current = work.pop();
                if (!seen.add(current)) {
                    continue;
                }
                TargetClass tc = classes.get(current);
                if (tc == null) {
                    if (JdkIndex.isJdkClassName(current)) {
                        JdkIndex.Kind kind = method ? JdkIndex.Kind.METHOD : JdkIndex.Kind.FIELD;
                        if (JdkIndex.hasMember(current, name, desc, kind)) {
                            return true;
                        }
                        // JdkIndex resolves the full JDK supertype closure itself.
                        continue;
                    }
                    // No positive evidence on this branch.
                    continue;
                }
                if (method ? tc.methods.containsKey(key) : tc.fields.containsKey(key)) {
                    return true;
                }
                if (tc.superName != null && !tc.superName.isEmpty()) {
                    work.push(tc.superName);
                }
                for (String iface : tc.interfaces) {
                    if (iface != null && !iface.isEmpty()) {
                        work.push(iface);
                    }
                }
            }
            return false;
        }
    }

    static final class SourceClass {
        final String spigot;
        final String mojang;
        final Map<String, MemberTarget> methods;
        final Map<String, MemberTarget> fields;

        SourceClass(String spigot, String mojang, Map<String, MemberTarget> methods,
                Map<String, MemberTarget> fields) {
            this.spigot = spigot;
            this.mojang = mojang;
            this.methods = methods;
            this.fields = fields;
        }
    }

    static final class SourceMapping {
        final String version;
        /** CraftBukkit token associated with this source mapping (e.g. v1_21_R6); may be null. */
        final String token;
        final Map<String, SourceClass> classes;
        final Map<String, String[]> hierarchy;
        final long methodCount;
        final long fieldCount;

        SourceMapping(String version, String token, Map<String, SourceClass> classes, Map<String, String[]> hierarchy,
                long methodCount, long fieldCount) {
            this.version = version;
            this.token = token;
            this.classes = classes;
            this.hierarchy = hierarchy;
            this.methodCount = methodCount;
            this.fieldCount = fieldCount;
        }
    }
}
