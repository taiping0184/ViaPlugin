package viaplugin.viamapping;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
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
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipFile;

/**
 * Read-only view of a vpm-3 (or legacy vpm-2) mapping package, shared by ViaMapping analysis,
 * coverage, candidate search, the CLI and ViaDev/installer integration. It reads the same binary
 * records as the ViaPlugin runtime but keeps them in a version-agnostic public model.
 */
public final class MappingPack {
    static final int MAGIC_TARGET = 0x56504D54;
    static final int MAGIC_SOURCE = 0x56504D53;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public record TargetMember(String name, String descriptor, int access) {
    }

    public static final class TargetClass {
        public final String name;
        public final String superName;
        public final List<String> interfaces;
        public final Map<String, TargetMember> methods = new LinkedHashMap<>();
        public final Map<String, TargetMember> fields = new LinkedHashMap<>();

        TargetClass(String name, String superName, List<String> interfaces) {
            this.name = name;
            this.superName = superName;
            this.interfaces = interfaces;
        }
    }

    public record SourceMember(String spigotName, String spigotDescriptor, String targetName, String targetDescriptor,
                               int access) {
    }

    public static final class SourceClass {
        public final String spigot;
        public final String mojang;
        public final List<SourceMember> methods = new ArrayList<>();
        public final List<SourceMember> fields = new ArrayList<>();

        SourceClass(String spigot, String mojang) {
            this.spigot = spigot;
            this.mojang = mojang;
        }
    }

    public static final class SourceData {
        public final String version;
        public final String token;
        public final String resource;
        public final String sha256;
        public final Map<String, SourceClass> classes = new TreeMap<>();
        public final Map<String, String[]> hierarchy = new TreeMap<>();
        public final Map<String, String> metadata;
        public int methodCount;
        public int fieldCount;
        public int renamedClassCount;
        public int ambiguousMemberKeys;

        SourceData(String version, String token, String resource, String sha256, Map<String, String> metadata) {
            this.version = version;
            this.token = token;
            this.resource = resource;
            this.sha256 = sha256;
            this.metadata = metadata;
        }
    }

    public final Path directory;
    public final JsonObject metadataJson;
    public final String dataVersion;
    public final int formatVersion;
    public final String targetVersion;
    public final String targetBuild;
    public final String targetResource;
    public final String targetSha256;
    public final Map<String, TargetClass> targetClasses;
    public final Map<String, SourceData> sources;
    public final List<String> sourceVersions;
    public final List<JsonObject> conflicts;
    public final List<String> integrityErrors = new ArrayList<>();
    public long targetMethodCount;
    public long targetFieldCount;

    private MappingPack(Path directory, JsonObject metadataJson) {
        this.directory = directory;
        this.metadataJson = metadataJson;
        this.dataVersion = str(metadataJson, "dataVersion", "unknown");
        this.formatVersion = metadataJson.has("formatVersion") ? metadataJson.get("formatVersion").getAsInt() : 0;
        this.targetVersion = str(metadataJson, "targetServer", "unknown");
        this.targetBuild = str(metadataJson, "targetBuild", "");
        JsonObject target = metadataJson.has("target") && metadataJson.get("target").isJsonObject()
                ? metadataJson.getAsJsonObject("target") : null;
        this.targetResource = target != null && target.has("resource") ? target.get("resource").getAsString()
                : (formatVersion == 2 ? "target-index.bin.gz" : "target-index.bin.gz");
        this.targetSha256 = target != null && target.has("sha256") ? target.get("sha256").getAsString() : "";
        this.targetClasses = new TreeMap<>();
        this.sources = new LinkedHashMap<>();
        this.sourceVersions = new ArrayList<>();
        this.conflicts = new ArrayList<>();
    }

    public static MappingPack load(Path directory) throws IOException {
        Path abs = directory.toAbsolutePath().normalize();
        Path metaFile = abs.resolve("metadata.json");
        if (!Files.isRegularFile(metaFile)) {
            throw new IOException("metadata.json not found in mapping package: " + abs);
        }
        if (Files.isSymbolicLink(metaFile) || Files.size(metaFile) > 262144) throw new IOException("unsafe metadata");
        JsonObject meta = JsonParser.parseString(Files.readString(metaFile, StandardCharsets.UTF_8)).getAsJsonObject();
        MappingPack pack = new MappingPack(abs, meta);
        pack.loadTarget();
        pack.loadSources();
        pack.loadConflicts();
        return pack;
    }

    private static DataInputStream binary(Path file) throws IOException {
        int cap = 32 * 1024 * 1024;
        try (var data = new GZIPInputStream(Files.newInputStream(file))) {
            byte[] bytes = data.readNBytes(cap + 1);
            if (bytes.length > cap) throw new IOException("mapping expansion limit exceeded");
            return new DataInputStream(new java.io.ByteArrayInputStream(bytes));
        }
    }

    private static int count(DataInputStream in, int limit) throws IOException {
        int count = in.readInt();
        if (count < 0 || count > limit) throw new IOException("invalid mapping count " + count);
        return count;
    }

    private Path resourcePath(String file) throws IOException {
        if (!file.matches("[a-zA-Z0-9_-][a-zA-Z0-9._-]*")) throw new IOException("unsafe mapping filename");
        Path path = directory.resolve(file);
        if (Files.isSymbolicLink(path) || (Files.exists(path) && Files.size(path) > 16L * 1024 * 1024))
            throw new IOException("unsafe mapping resource " + file);
        return path;
    }

    private void loadTarget() throws IOException {
        Path file = resourcePath(targetResource);
        if (!Files.isRegularFile(file)) {
            integrityErrors.add("target resource missing: " + targetResource);
            return;
        }
        if (formatVersion == 3 && targetSha256.isEmpty()) throw new IOException("target digest required");
        if (!targetSha256.isEmpty()) {
            String sha = sha256(file);
            if (!sha.equalsIgnoreCase(targetSha256)) {
                integrityErrors.add("target sha256 mismatch: metadata=" + targetSha256 + " actual=" + sha);
                return;
            }
        }
        try (DataInputStream in = binary(file)) {
            int magic = in.readInt();
            int format = in.readInt();
            if (magic != MAGIC_TARGET) {
                integrityErrors.add("bad target magic: 0x" + Integer.toHexString(magic));
                return;
            }
            if (format != formatVersion || (format != 2 && format != 3)) {
                integrityErrors.add("unsupported target binary format: " + format);
                return;
            }
            int classCount = count(in, 100000);
            for (int i = 0; i < classCount; i++) {
                String name = in.readUTF();
                String superName = in.readUTF();
                if (superName.isEmpty()) superName = null;
                int ifaceCount = count(in, 4096);
                List<String> ifaces = new ArrayList<>(ifaceCount);
                for (int j = 0; j < ifaceCount; j++) ifaces.add(in.readUTF());
                TargetClass tc = new TargetClass(name, superName, ifaces);
                int methods = count(in, 100000);
                for (int j = 0; j < methods; j++) {
                    String mn = in.readUTF();
                    String md = in.readUTF();
                    int access = in.readInt();
                    tc.methods.put(mn + "\0" + md, new TargetMember(mn, md, access));
                }
                int fields = count(in, 100000);
                for (int j = 0; j < fields; j++) {
                    String fn = in.readUTF();
                    String fd = in.readUTF();
                    int access = in.readInt();
                    tc.fields.put(fn + "\0" + fd, new TargetMember(fn, fd, access));
                }
                targetClasses.put(name, tc);
                targetMethodCount += methods;
                targetFieldCount += fields;
            }
        }
    }

    private void loadSources() throws IOException {
        Map<String, String> resources = new LinkedHashMap<>();
        Map<String, String> tokens = new LinkedHashMap<>();
        Map<String, String> shas = new LinkedHashMap<>();
        if (metadataJson.has("sources") && metadataJson.get("sources").isJsonArray()) {
            for (JsonElement element : metadataJson.getAsJsonArray("sources")) {
                JsonObject s = element.getAsJsonObject();
                String version = s.get("version").getAsString();
                resources.put(version, s.get("resource").getAsString());
                if (s.has("craftBukkitToken") && !s.get("craftBukkitToken").isJsonNull()) {
                    tokens.put(version, s.get("craftBukkitToken").getAsString());
                }
                if (s.has("sha256") && !s.get("sha256").isJsonNull()) {
                    shas.put(version, s.get("sha256").getAsString());
                }
            }
        } else {
            try (Stream<Path> stream = Files.list(directory)) {
                stream.filter(Files::isRegularFile)
                        .map(p -> p.getFileName().toString())
                        .filter(n -> n.matches("source-.+\\.bin\\.gz"))
                        .sorted()
                        .forEach(n -> {
                            String version = n.substring("source-".length(), n.length() - ".bin.gz".length());
                            resources.put(version, n);
                        });
            }
            tokens.putIfAbsent("1.21.8", "v1_21_R5");
            tokens.putIfAbsent("1.21.11", "v1_21_R7");
        }
        List<String> versions = new ArrayList<>(resources.keySet());
        versions.sort(MappingGenerator::compareVersions);
        for (String version : versions) {
            String resource = resources.get(version);
            Path file = resourcePath(resource);
            Map<String, String> meta = new LinkedHashMap<>();
            if (metadataJson.has("sources") && metadataJson.get("sources").isJsonArray()) {
                for (JsonElement element : metadataJson.getAsJsonArray("sources")) {
                    JsonObject s = element.getAsJsonObject();
                    if (s.get("version").getAsString().equals(version)) {
                        for (Map.Entry<String, JsonElement> e : s.entrySet()) {
                            if (e.getValue().isJsonPrimitive()) meta.put(e.getKey(), e.getValue().getAsString());
                        }
                    }
                }
            }
            SourceData sd = new SourceData(version, tokens.get(version), resource, shas.getOrDefault(version, ""), meta);
            if (!Files.isRegularFile(file)) {
                integrityErrors.add("source resource missing: " + resource);
                sources.put(version, sd);
                sourceVersions.add(version);
                continue;
            }
            if (formatVersion == 3 && sd.sha256.isEmpty()) throw new IOException("source digest required");
            String actual = sha256(file);
            if (!sd.sha256.isEmpty() && !actual.equalsIgnoreCase(sd.sha256)) {
                integrityErrors.add("source sha256 mismatch for " + version + ": metadata=" + sd.sha256 + " actual=" + actual);
                // Do not parse bytes whose hash does not match the manifest; the integrity layer
                // reports the failure instead of throwing a low-level stream exception.
                sources.put(version, sd);
                sourceVersions.add(version);
                continue;
            }
            try (DataInputStream in = binary(file)) {
                int magic = in.readInt();
                int format = in.readInt();
                if (magic != MAGIC_SOURCE) {
                    integrityErrors.add("bad source magic for " + version + ": 0x" + Integer.toHexString(magic));
                    sources.put(version, sd);
                    sourceVersions.add(version);
                    continue;
                }
                if (format != formatVersion || (format != 2 && format != 3)) {
                    integrityErrors.add("unsupported source binary format for " + version + ": " + format);
                    sources.put(version, sd);
                    sourceVersions.add(version);
                    continue;
                }
                int classCount = count(in, 100000);
                for (int i = 0; i < classCount; i++) {
                    String spigot = in.readUTF();
                    String mojang = in.readUTF();
                    SourceClass sc = new SourceClass(spigot, mojang);
                    if (!spigot.equals(mojang)) sd.renamedClassCount++;
                    int methods = count(in, 100000);
                    for (int j = 0; j < methods; j++) {
                        String sn = in.readUTF();
                        String sdsc = in.readUTF();
                        String tn = in.readUTF();
                        String tdsc = in.readUTF();
                        int access = in.readInt();
                        sc.methods.add(new SourceMember(sn, sdsc, tn, tdsc, access));
                        sd.methodCount++;
                    }
                    int fields = count(in, 100000);
                    for (int j = 0; j < fields; j++) {
                        String fn = in.readUTF();
                        String fd = in.readUTF();
                        String tn = in.readUTF();
                        String td = in.readUTF();
                        int access = in.readInt();
                        sc.fields.add(new SourceMember(fn, fd, tn, td, access));
                        sd.fieldCount++;
                    }
                    sd.classes.put(spigot, sc);
                }
                int hierarchy = count(in, 100000);
                for (int i = 0; i < hierarchy; i++) {
                    String name = in.readUTF();
                    String sup = in.readUTF();
                    int ifaceCount = count(in, 4096);
                    String[] node = new String[ifaceCount + 1];
                    node[0] = sup;
                    for (int j = 0; j < ifaceCount; j++) node[j + 1] = in.readUTF();
                    sd.hierarchy.put(name, node);
                }
            } catch (IOException | RuntimeException e) {
                integrityErrors.add("cannot read source resource " + version + ": " + e.getClass().getSimpleName()
                        + ": " + e.getMessage());
            }
            sources.put(version, sd);
            sourceVersions.add(version);
        }
    }

    private void loadConflicts() throws IOException {
        Path file = resourcePath("conflicts.json");
        if (metadataJson.get("formatVersion").getAsInt() == 3 && (!Files.isRegularFile(file)
                || !metadataJson.has("conflicts")
                || !sha256(file).equals(metadataJson.getAsJsonObject("conflicts").get("sha256").getAsString()))) {
            integrityErrors.add("missing or corrupt conflicts.json");
            return;
        }
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            JsonElement parsed = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
            if (parsed.isJsonObject() && parsed.getAsJsonObject().has("conflicts")) {
                for (JsonElement e : parsed.getAsJsonObject().getAsJsonArray("conflicts")) {
                    if (e.isJsonObject()) conflicts.add(e.getAsJsonObject());
                }
            }
        } catch (RuntimeException | IOException e) {
            integrityErrors.add("cannot parse conflicts.json: " + e.getMessage());
        }
    }

    public SourceData source(String version) {
        return sources.get(version);
    }

    /** Target member lookup walking the target class hierarchy (declared member first). */
    public TargetClass findTargetMemberOwner(String owner, String name, String desc, boolean method) {
        ArrayDeque<String> work = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        work.push(owner);
        String key = name + "\0" + desc;
        while (!work.isEmpty()) {
            String cur = work.pop();
            if (!seen.add(cur)) continue;
            TargetClass tc = targetClasses.get(cur);
            if (tc == null) continue;
            if ((method ? tc.methods : tc.fields).containsKey(key)) return tc;
            if (tc.superName != null) work.push(tc.superName);
            for (String i : tc.interfaces) work.push(i);
        }
        return null;
    }

    public boolean hasTargetMember(String owner, String name, String desc, boolean method) {
        return findTargetMemberOwner(owner, name, desc, method) != null;
    }

    public boolean hasTargetClass(String owner) {
        return targetClasses.containsKey(owner);
    }

    public String toJson() {
        return GSON.toJson(metadataJson);
    }

    private static String str(JsonObject o, String key, String def) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : def;
    }

    public static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
