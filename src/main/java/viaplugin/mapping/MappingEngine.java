package viaplugin.mapping;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.commons.ClassRemapper;
import viaplugin.core.ViaConstants;

/**
 * Entry point of the ViaPlugin mapping engine.
 *
 * <p>The engine remaps plugin classes compiled against older Paper versions (1.21.8–1.21.11 with
 * Spigot-mapped NMS/CraftBukkit names) onto Paper 26.1.2's Mojang-mapped, unversioned CraftBukkit
 * runtime names. Mapping data is bundled on the classpath (see {@code mappings/README.md}) and is
 * loaded without any network access.</p>
 *
 * <p>{@link #remapClass(byte[])} is thread-safe, never mutates the input array and is all-or-nothing
 * per class: if any legacy reference cannot be verified against the 26.1.2 target index, the result
 * is {@link RemapResult.Status#UNSUPPORTED} with the original bytes unchanged. Remapping already
 * transformed bytes is a no-op ({@link RemapResult.Status#UNCHANGED}).</p>
 */
public final class MappingEngine {
    /** Version of the bundled mapping data format/semantics; must match {@code metadata.json}. */
    public static final String DATA_VERSION = "vpm-3";
    /** Source generation hint values accepted by {@link #remapClass(byte[], String)}. */
    public static final String SOURCE_HINT_12111 = "1.21.11";
    public static final String SOURCE_HINT_1218 = "1.21.8";
    private static final java.util.regex.Pattern CRAFTBUKKIT_TOKEN = java.util.regex.Pattern.compile(
            "org[./]bukkit[./]craftbukkit[./](v[0-9A-Za-z_]+)[./]");

    private static final class Holder {
        static final MappingEngine INSTANCE = new MappingEngine(MappingData.load());
    }

    /** Load the specified pack without mutating process properties or reusing the singleton. */
    public static MappingEngine loadDirectory(java.nio.file.Path directory) {
        return new MappingEngine(MappingData.load(Objects.requireNonNull(directory).toAbsolutePath().normalize()));
    }

    /** Only an operator-supplied pin bound to the original JAR (and optionally adapter) is authoritative. */
    public String sourcePin(String sha, String className) {
        String key = "viaplugin.source." + sha;
        String pin = System.getProperty(key + "." + className.replace('/', '.'), System.getProperty(key, "")).trim();
        if (!pin.isEmpty() && !hasSourceVersion(pin)) throw new IllegalArgumentException("Unsupported source pin " + pin);
        return pin;
    }

    public String packDigest() {
        return data.metadata.formatVersion() == 3 ? MappingData.V3 : MappingData.V2;
    }

    private final MappingData data;
    private final MappingResolver resolver;
    private final AtomicLong remapCalls = new AtomicLong();
    private final AtomicLong transformedClasses = new AtomicLong();
    private final AtomicLong unchangedClasses = new AtomicLong();
    private final AtomicLong unsupportedClasses = new AtomicLong();
    private final AtomicLong referenceChanges = new AtomicLong();

    private MappingEngine(MappingData data) {
        this.data = data;
        this.resolver = new MappingResolver(data);
    }

    /**
     * Loads the bundled mapping resources from the classpath. The loaded engine is a process-wide
     * immutable singleton; no network access is performed and the first call may take a moment to
     * decompress the bundled data.
     */
    public static MappingEngine loadBundled() {
        return Holder.INSTANCE;
    }

    /**
     * Remaps one class file. Thread-safe; the input array is never mutated.
     *
     * @param classBytes raw class file bytes (must not be null)
     * @return result with status, bytes, issues and changes; see class documentation
     */
    public RemapResult remapClass(byte[] classBytes) {
        return remapClass(classBytes, null);
    }

    /**
     * Remaps one class with an optional plugin-wide source generation hint ({@code "1.21.11"} or
     * {@code "1.21.8"}). A generation explicitly referenced by versioned CraftBukkit tokens inside
     * this class always wins over the hint; the hint is used for classes (e.g. shared NMS utility
     * classes) that carry no versioned CraftBukkit token of their own.
     */
    public RemapResult remapClass(byte[] classBytes, String sourceVersionHint) {
        return remapClass(classBytes, sourceVersionHint, true);
    }

    /** Apply reflection and normal symbol mapping in one all-or-nothing pass. */
    public RemapResult remapClass(byte[] classBytes, String sourceVersionHint, boolean reflection) {
        return transform(classBytes, sourceVersionHint, reflection, true);
    }

    /** String-only pass for callers of the original standalone reflection rewriter. */
    public RemapResult rewriteReflection(byte[] classBytes, String sourceVersionHint) {
        return transform(classBytes, sourceVersionHint, true, false);
    }

    private RemapResult transform(byte[] classBytes, String sourceVersionHint, boolean reflection, boolean symbols) {
        Objects.requireNonNull(classBytes, "classBytes");
        remapCalls.incrementAndGet();
        String latin = new String(classBytes, java.nio.charset.StandardCharsets.ISO_8859_1);
        RemapContext ctx;
        byte[] out;
        try {
            ClassReader reader = new ClassReader(classBytes);
            List<MappingData.SourceMapping> preferred = detectPreferredSources(reader, latin, sourceVersionHint);
            MappingResolver classResolver = preferred.isEmpty() ? resolver : new MappingResolver(data, preferred);
            ctx = new RemapContext(classResolver);
            ClassWriter writer = new ClassWriter(0);
            ClassVisitor remapper = symbols ? new ClassRemapper(writer, ctx) : writer;
            boolean inspect = reflection && (latin.contains("net/minecraft/") || latin.contains("net.minecraft.")
                    || latin.contains("org/bukkit/craftbukkit/") || latin.contains("org.bukkit.craftbukkit."));
            reader.accept(inspect ? new ReflectionStringRewriter(remapper, classResolver, ctx) : remapper,
                    ClassReader.EXPAND_FRAMES);
            out = writer.toByteArray();
        } catch (RuntimeException e) {
            RemapIssue issue = new RemapIssue(RemapIssue.INVALID_CLASS, "", "", "",
                    "Failed to parse/remap class file: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            unsupportedClasses.incrementAndGet();
            return RemapResult.unsupported(classBytes, List.of(issue));
        }
        List<RemapIssue> issues = ctx.issues();
        if (!issues.isEmpty()) {
            unsupportedClasses.incrementAndGet();
            return RemapResult.unsupported(classBytes, issues);
        }
        List<RemapChange> changes = ctx.changes();
        if (changes.isEmpty()) {
            unchangedClasses.incrementAndGet();
            return RemapResult.unchanged(classBytes);
        }
        transformedClasses.incrementAndGet();
        referenceChanges.addAndGet(changes.size());
        return RemapResult.transformed(out, changes, ctx.reflectionRewrites());
    }

    /**
     * Maps one internal class name (for example {@code "net/minecraft/nbt/NBTTagCompound"}) if it is
     * a legacy Spigot-mapped class with a verified target in 26.1.2. Classes that already exist in
     * the target index (and plugin/unrelated classes) return {@link Optional#empty()}.
     */
    public Optional<String> mapClassName(String internalName) {
        if (internalName == null || internalName.isEmpty()) {
            return Optional.empty();
        }
        MappingResolver.ClassResolution cr = resolver.resolveClass(internalName);
        if (cr.issue == null && cr.legacyMapped && !cr.mapped.equals(internalName)) {
            return Optional.of(cr.mapped);
        }
        if (cr.issue != null && RemapIssue.AMBIGUOUS_MAPPING.equals(cr.issue.kind())) return Optional.empty();
        String fallback = resolver.mapInnerFallback(internalName);
        return Optional.ofNullable(fallback);
    }

    /**
     * Dotted-name variant of {@link #mapClassName(String)} for reflection string rewriting, e.g.
     * {@code "net.minecraft.nbt.NBTTagCompound"} -> {@code "net.minecraft.nbt.CompoundTag"}. Inner
     * classes using {@code $} are supported.
     */
    public Optional<String> mapClassNameByDottedName(String dottedName) {
        if (dottedName == null || dottedName.isEmpty()) {
            return Optional.empty();
        }
        String internal = dottedName.replace('.', '/');
        return mapClassName(internal).map(mapped -> mapped.replace('/', '.'));
    }

    /**
     * Detects the plugin's mapping generation from versioned CraftBukkit class references in the
     * class constant pool (e.g. {@code org/bukkit/craftbukkit/v1_21_R5/CraftServer}). If the class
     * references exactly one known generation, all unversioned/NMS lookups for this class are
     * locked to that source mapping. This prevents Spigot member names that collide across
     * generations (e.g. {@code ItemStack.M()I} is {@code getCount} in 1.21.8 but
     * {@code getPopTime} in 1.21.11) from being resolved through the wrong mapping.
     */
    private List<MappingData.SourceMapping> detectPreferredSources(ClassReader reader, String latin, String hint) {
        java.util.Set<String> tokens = new java.util.LinkedHashSet<>();
        // A diagnostic string, package name or arbitrary constant is not evidence of the
        // namespace used to compile a call. Follow typed references only, including descriptors.
        if (latin.contains("org/bukkit/craftbukkit/v")) {
            reader.accept(new ClassRemapper(new ClassWriter(0),
                    new org.objectweb.asm.commons.Remapper(org.objectweb.asm.Opcodes.ASM9) {
                        @Override public String map(String name) {
                            String token = MappingResolver.craftBukkitVersionToken(name);
                            if (token != null) tokens.add(token);
                            return name;
                        }
                    }), ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
        java.util.Set<String> strings = new java.util.HashSet<>();
        var matcher = CRAFTBUKKIT_TOKEN.matcher(latin);
        while (matcher.find()) strings.add(matcher.group(1));
        if (tokens.isEmpty() && strings.size() > 1) return data.allSources();
        if (tokens.stream().anyMatch(t -> data.sourcesForToken(t).isEmpty())) return data.allSources();
        java.util.LinkedHashMap<String, MappingData.SourceMapping> selected = new java.util.LinkedHashMap<>();
        for (String token : tokens) {
            for (MappingData.SourceMapping s : data.sourcesForToken(token)) {
                selected.putIfAbsent(s.version, s);
            }
        }
        List<MappingData.SourceMapping> hinted = data.sourcesForHint(hint);
        if (!selected.isEmpty()) {
            // An exact source hint (1.21.9/1.21.10) narrows a single token that aliases several
            // versions (R6), but never narrows a class carrying multiple distinct tokens (a
            // multi-version adapter class must be rejected as ambiguous, not guessed by a hint).
            if (tokens.size() == 1 && !hinted.isEmpty()) {
                List<MappingData.SourceMapping> intersect = new ArrayList<>();
                for (MappingData.SourceMapping s : selected.values()) {
                    if (hinted.stream().anyMatch(h -> h.version.equals(s.version))) {
                        intersect.add(s);
                    }
                }
                if (!intersect.isEmpty()) {
                    return intersect;
                }
            }
            // Multiple tokens in one class (multi-adapter) keep all candidates; resolution requires
            // agreement and fails closed as ambiguous when they disagree.
            return new ArrayList<>(selected.values());
        }
        return hinted;
    }

    /** Mapping ruleset version, aligned with {@link ViaConstants#RULESET_VERSION}. */
    public String rulesetVersion() {
        return String.valueOf(ViaConstants.RULESET_VERSION);
    }

    /** Loaded mapping data version; see {@link #DATA_VERSION}. */
    public String dataVersion() {
        return data.metadata.dataVersion();
    }

    /** Returns true when an exact source version is present in the loaded mapping package. */
    public boolean hasSourceVersion(String version) {
        return data.source(version) != null;
    }

    /** Source versions present in the loaded mapping package, in ascending order. */
    public List<String> sourceVersions() {
        List<String> versions = new ArrayList<>();
        for (MappingData.SourceMapping s : data.allSources()) {
            versions.add(s.version);
        }
        return versions;
    }

    /** Provenance metadata of the bundled mapping data. */
    public MappingMetadata metadata() {
        return data.metadata;
    }

    /** Counts about the loaded data and this engine's remapping activity (toString-friendly). */
    public MappingStats stats() {
        MappingMetadata md = data.metadata;
        int c1111 = data.source1111 == null ? 0 : data.source1111.classes.size();
        long m1111 = data.source1111 == null ? 0 : data.source1111.methodCount;
        long f1111 = data.source1111 == null ? 0 : data.source1111.fieldCount;
        int c112 = data.source112 == null ? 0 : data.source112.classes.size();
        long m112 = data.source112 == null ? 0 : data.source112.methodCount;
        long f112 = data.source112 == null ? 0 : data.source112.fieldCount;
        java.util.Map<String, MappingStats.SourceCounts> all = new java.util.LinkedHashMap<>();
        for (MappingData.SourceMapping s : data.allSources()) {
            all.put(s.version, new MappingStats.SourceCounts(s.classes.size(), s.methodCount, s.fieldCount));
        }
        return new MappingStats(md.dataVersion(), data.target.classes.size(), data.target.methodCount,
                data.target.fieldCount, c1111, m1111, f1111, c112, m112, f112,
                remapCalls.get(), transformedClasses.get(), unchangedClasses.get(), unsupportedClasses.get(),
                referenceChanges.get(), java.util.Collections.unmodifiableMap(all));
    }
}
