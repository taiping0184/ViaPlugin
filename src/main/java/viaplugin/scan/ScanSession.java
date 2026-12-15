package viaplugin.scan;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import viaplugin.core.ViaConstants;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * One scan of one plugin JAR. Package-private; created per {@link ViaScanner#scan(Path)}
 * call so instances are not shared between scans.
 */
final class ScanSession {
    /** Java 25 class-file major version. */
    static final int JAVA_25_MAJOR = 69;
    private static final int MAX_FINDINGS = 5_000;
    private static final int MAX_TYPE_REFS = 30_000;
    private static final int MAX_REFERENCE_HINTS = 5_000;
    private static final int MAX_EVIDENCE_NAMES = 10;

    private final ScanLimits limits;
    private final MappingProbe probe;
    private final TargetClassIndex targetIndex;
    private final Path pluginJar;

    private final List<Finding> findings = new ArrayList<>();
    private final Set<String> findingKeys = new HashSet<>();
    private final Reply refs = new Reply();
    private final List<NestedJarInfo> nestedJars = new ArrayList<>();
    private final Map<Integer, Integer> majorVersions = new TreeMap<>();
    private boolean findingsTruncated;

    private String sha256;
    private long sizeBytes;
    private int classCount;
    private int nestedClassCount;
    private boolean complete = true;
    private boolean scanned;
    private boolean newerThanJava25;
    private PluginMetadata metadata = PluginMetadata.empty();
    private long nestedBudgetRemaining;

    ScanSession(ScanLimits limits, MappingProbe probe, TargetClassIndex targetIndex, Path pluginJar) {
        this.limits = limits;
        this.probe = probe;
        this.targetIndex = targetIndex;
        this.pluginJar = pluginJar;
    }

    ScanReport run() {
        String pathStr = pluginJar == null ? "" : pluginJar.toAbsolutePath().toString();
        String mappingDesc = probe instanceof ReflectionMappingProbe rmp ? rmp.describe() : "custom mapping probe";
        String targetDesc = targetIndex != null && targetIndex.available()
                ? targetIndex.description()
                : "unavailable (NMS/API target checks degraded to heuristics)";

        if (pluginJar == null) {
            complete = false;
            addFinding("jar.invalid", FindingCategory.UNKNOWN, Severity.HIGH,
                    "Plugin JAR path is null", "", null, null, "");
            return build(pathStr, false, mappingDesc, targetDesc);
        }
        Path abs;
        long fileSize;
        try {
            abs = pluginJar.toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            complete = false;
            addFinding("jar.invalid", FindingCategory.UNKNOWN, Severity.HIGH,
                    "Plugin JAR path is invalid: " + e.getMessage(), pluginJar.toString(), null, null, "");
            return build(pathStr, false, mappingDesc, targetDesc);
        }
        pathStr = abs.toString();
        if (!Files.exists(abs)) {
            complete = false;
            addFinding("jar.not-found", FindingCategory.UNKNOWN, Severity.HIGH,
                    "Plugin JAR does not exist: " + abs, abs.toString(), null, null, "");
            return build(pathStr, false, mappingDesc, targetDesc);
        }
        if (!Files.isRegularFile(abs)) {
            complete = false;
            addFinding("jar.not-regular-file", FindingCategory.UNKNOWN, Severity.HIGH,
                    "Plugin JAR path is not a regular file: " + abs, abs.toString(), null, null, "");
            return build(pathStr, false, mappingDesc, targetDesc);
        }
        try {
            fileSize = Files.size(abs);
        } catch (IOException e) {
            complete = false;
            addFinding("jar.unreadable", FindingCategory.UNKNOWN, Severity.HIGH,
                    "Could not determine plugin JAR size: " + e.getMessage(), abs.toString(), null, null, "");
            return build(pathStr, false, mappingDesc, targetDesc);
        }
        sizeBytes = fileSize;
        if (fileSize > limits.maxJarBytes()) {
            complete = false;
            addFinding("jar.limit.size", FindingCategory.UNSAFE_UNFIXABLE, Severity.CRITICAL,
                    "Plugin JAR size " + fileSize + " bytes exceeds limit " + limits.maxJarBytes() + " bytes; not scanned",
                    abs.toString(), null, null, "size=" + fileSize);
            return build(pathStr, false, mappingDesc, targetDesc);
        }
        try (InputStream in = Files.newInputStream(abs)) {
            sha256 = sha256(in);
        } catch (IOException e) {
            complete = false;
            addFinding("jar.unreadable", FindingCategory.UNKNOWN, Severity.HIGH,
                    "Could not read plugin JAR to compute SHA-256: " + e.getMessage(), abs.toString(), null, null, "");
            return build(pathStr, false, mappingDesc, targetDesc);
        }

        nestedBudgetRemaining = limits.maxNestedTotalBytes();
        Map<String, byte[]> metadataFiles = new LinkedHashMap<>();
        boolean opened = false;
        try (ZipFile zip = new ZipFile(abs.toFile())) {
            opened = true;
            scanned = true;
            processTopLevel(zip, metadataFiles);
        } catch (IOException | RuntimeException e) {
            complete = false;
            if (!opened) {
                scanned = false;
                addFinding("jar.malformed", FindingCategory.UNKNOWN, Severity.HIGH,
                        "Could not open plugin JAR as ZIP: " + e.getClass().getSimpleName()
                                + (e.getMessage() == null ? "" : ": " + e.getMessage()), abs.toString(), null, null, "");
            } else {
                addFinding("jar.malformed", FindingCategory.UNKNOWN, Severity.HIGH,
                        "Error while reading plugin JAR: " + e.getClass().getSimpleName()
                                + (e.getMessage() == null ? "" : ": " + e.getMessage()), abs.toString(), null, null, "");
            }
        }
        if (scanned) {
            parseMetadata(metadataFiles);
        }
        return build(pathStr, scanned, mappingDesc, targetDesc);
    }

    // ------------------------------------------------------------------ top-level ZIP

    private void processTopLevel(ZipFile zip, Map<String, byte[]> metadataFiles) {
        int entries = 0;
        long declaredTotal = 0;
        long actualTotal = 0;
        boolean aborted = false;
        Enumeration<? extends ZipEntry> enumeration = zip.entries();
        while (enumeration.hasMoreElements()) {
            ZipEntry entry = enumeration.nextElement();
            entries++;
            if (entries > limits.maxZipEntries()) {
                addFinding("zip.limit.entries", FindingCategory.UNSAFE_UNFIXABLE, Severity.CRITICAL,
                        "ZIP entry count exceeds limit " + limits.maxZipEntries() + "; remaining entries not inspected",
                        pluginJar.toString(), null, null, "entries>" + limits.maxZipEntries());
                complete = false;
                aborted = true;
                break;
            }
            String name = entry.getName();
            if (!isSafeEntryName(name)) {
                addFinding("zip.unsafe-entry", FindingCategory.UNSAFE_UNFIXABLE, Severity.CRITICAL,
                        "ZIP contains an unsafe entry path (absolute, traversal, drive letter, or backslash); entry skipped and never extracted",
                        LegacyNames.truncate(name, 160), null, null, "entry=" + LegacyNames.truncate(name, 160));
                complete = false;
                continue;
            }
            if (entry.isDirectory()) {
                continue;
            }
            long usize = entry.getSize();
            long csize = entry.getCompressedSize();
            if (usize >= 0) {
                if (usize > limits.maxUncompressedBytes() - declaredTotal) {
                    addFinding("zip.limit.total-uncompressed", FindingCategory.UNSAFE_UNFIXABLE, Severity.CRITICAL,
                            "Declared total uncompressed size exceeds limit " + limits.maxUncompressedBytes() + " bytes; remaining entries not inspected",
                            LegacyNames.truncate(name, 160), null, null, "declaredTotal>=" + limits.maxUncompressedBytes());
                    complete = false;
                    aborted = true;
                    break;
                }
                declaredTotal += usize;
            }
            if (usize >= 1024) {
                boolean bomb;
                if (csize <= 0) {
                    bomb = true;
                } else if (csize > Long.MAX_VALUE / limits.maxCompressionRatio()) {
                    bomb = false;
                } else {
                    bomb = usize > csize * (long) limits.maxCompressionRatio();
                }
                if (bomb) {
                    addFinding("zip.limit.compression-ratio", FindingCategory.UNSAFE_UNFIXABLE, Severity.CRITICAL,
                            "ZIP entry compression ratio exceeds " + limits.maxCompressionRatio() + ":1; entry skipped",
                            LegacyNames.truncate(name, 160), null, null, "uncompressed=" + usize + ", compressed=" + csize);
                    complete = false;
                    continue;
                }
            }

            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".class")) {
                byte[] bytes = readEntry(zip, entry, limits.maxClassBytes());
                if (bytes == null) {
                    addFinding("zip.limit.class-size", FindingCategory.UNSAFE_UNFIXABLE, Severity.HIGH,
                            "Class file exceeds maxClassBytes limit " + limits.maxClassBytes() + "; class skipped",
                            name, null, null, "limit=" + limits.maxClassBytes());
                    complete = false;
                    continue;
                }
                if (bytes.length > limits.maxUncompressedBytes() - actualTotal) {
                    addFinding("zip.limit.total-uncompressed", FindingCategory.UNSAFE_UNFIXABLE, Severity.CRITICAL,
                            "Actual uncompressed bytes exceed limit " + limits.maxUncompressedBytes() + "; remaining entries not inspected",
                            LegacyNames.truncate(name, 160), null, null, "");
                    complete = false;
                    aborted = true;
                    break;
                }
                actualTotal += bytes.length;
                classCount++;
                processClass(bytes, null, name);
            } else if (lower.endsWith(".jar")) {
                int maxNested = (int) Math.min(limits.maxNestedJarBytes(), Integer.MAX_VALUE);
                long entrySize = usize >= 0 ? usize : 0L;
                if (limits.maxNestedDepth() <= 0) {
                    addFinding("nested.limit.depth", FindingCategory.POTENTIAL_RISK, Severity.MEDIUM,
                            "Nested JAR scanning is disabled by maxNestedDepth=0; embedded JAR not inspected: " + name,
                            name, null, null, "depthLimit=0");
                    nestedJars.add(new NestedJarInfo(name, null, entrySize, 1, 0, 0, false, "skipped: nested depth limit"));
                    complete = false;
                    continue;
                }
                if (maxNested <= 0 || nestedBudgetRemaining <= 0) {
                    addFinding("nested.limit.total-bytes", FindingCategory.POTENTIAL_RISK, Severity.HIGH,
                            "Nested JAR byte budget exhausted; embedded JAR not inspected: " + name,
                            name, null, null, "budget=" + limits.maxNestedTotalBytes());
                    nestedJars.add(new NestedJarInfo(name, null, entrySize, 1, 0, 0, false, "skipped: nested total byte budget exhausted"));
                    complete = false;
                    continue;
                }
                long remaining = Math.min(maxNested, nestedBudgetRemaining);
                int limit = (int) Math.min(remaining, Integer.MAX_VALUE);
                byte[] bytes = readEntry(zip, entry, limit);
                if (bytes == null) {
                    addFinding("nested.limit.size", FindingCategory.POTENTIAL_RISK, Severity.HIGH,
                            "Nested JAR exceeds allowed size; embedded JAR not inspected: " + name,
                            name, null, null, "limit=" + limit + ", declaredSize=" + entrySize);
                    nestedJars.add(new NestedJarInfo(name, null, entrySize, 1, 0, 0, false, "skipped: exceeds max nested jar size or total budget"));
                    complete = false;
                    continue;
                }
                if (bytes.length > limits.maxUncompressedBytes() - actualTotal) {
                    addFinding("zip.limit.total-uncompressed", FindingCategory.UNSAFE_UNFIXABLE, Severity.CRITICAL,
                            "Actual uncompressed bytes exceed limit " + limits.maxUncompressedBytes() + "; remaining entries not inspected",
                            LegacyNames.truncate(name, 160), null, null, "");
                    complete = false;
                    aborted = true;
                    break;
                }
                actualTotal += bytes.length;
                nestedBudgetRemaining -= bytes.length;
                scanNestedJar(bytes, name, 1);
            } else if (name.equals("plugin.yml") || name.equals("paper-plugin.yml")) {
                byte[] bytes = readEntry(zip, entry, limits.maxMetadataBytes());
                if (bytes == null) {
                    addFinding("metadata.too-large", FindingCategory.POTENTIAL_RISK, Severity.HIGH,
                            "Descriptor " + name + " exceeds maxMetadataBytes limit " + limits.maxMetadataBytes() + "; not parsed",
                            name, null, null, "");
                    complete = false;
                    continue;
                }
                if (bytes.length > limits.maxUncompressedBytes() - actualTotal) {
                    addFinding("zip.limit.total-uncompressed", FindingCategory.UNSAFE_UNFIXABLE, Severity.CRITICAL,
                            "Actual uncompressed bytes exceed limit " + limits.maxUncompressedBytes() + "; remaining entries not inspected",
                            LegacyNames.truncate(name, 160), null, null, "");
                    complete = false;
                    aborted = true;
                    break;
                }
                actualTotal += bytes.length;
                metadataFiles.put(name, bytes);
            }
            // Other resource entries are intentionally not read into memory.
        }
        if (aborted) {
            complete = false;
        }
    }

    /** Read at most {@code maxBytes} from a ZIP entry; returns {@code null} if the entry is larger. Never extracts to disk. */
    private static byte[] readEntry(ZipFile zip, ZipEntry entry, int maxBytes) {
        try (InputStream in = zip.getInputStream(entry)) {
            return readBounded(in, maxBytes);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        if (maxBytes < 0) {
            return null;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(Math.max(maxBytes, 64), 1 << 16));
        byte[] buf = new byte[8192];
        long total = 0;
        int r;
        while ((r = in.read(buf)) != -1) {
            total += r;
            if (total > maxBytes) {
                return null;
            }
            out.write(buf, 0, r);
        }
        return out.toByteArray();
    }

    private static boolean isSafeEntryName(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        if (name.indexOf('\0') >= 0) {
            return false;
        }
        if (name.startsWith("/") || name.startsWith("\\")) {
            return false;
        }
        if (name.indexOf('\\') >= 0) {
            return false;
        }
        if (name.length() >= 2 && name.charAt(1) == ':') {
            return false;
        }
        String trimmed = name.endsWith("/") ? name.substring(0, name.length() - 1) : name;
        if (trimmed.isEmpty()) {
            return false;
        }
        for (String segment : trimmed.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ nested JARs

    private void scanNestedJar(byte[] jarBytes, String path, int depth) {
        String sha = sha256Bytes(jarBytes);
        int entries = 0;
        int classes = 0;
        boolean aborted = false;
        boolean malformed = false;
        String note = "";
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(jarBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entries++;
                if (entries > limits.maxZipEntries()) {
                    addFinding("nested.limit.entries", FindingCategory.POTENTIAL_RISK, Severity.HIGH,
                            "Nested JAR entry count exceeds limit " + limits.maxZipEntries() + "; remaining entries not inspected",
                            path, null, null, "entries>" + limits.maxZipEntries());
                    complete = false;
                    aborted = true;
                    note = "truncated: entry count limit";
                    break;
                }
                String name = entry.getName();
                String loc = path + "!/" + name;
                if (!isSafeEntryName(name)) {
                    addFinding("zip.unsafe-entry", FindingCategory.UNSAFE_UNFIXABLE, Severity.CRITICAL,
                            "Nested JAR contains an unsafe entry path; entry skipped and never extracted",
                            LegacyNames.truncate(loc, 160), null, null, "entry=" + LegacyNames.truncate(name, 160));
                    complete = false;
                    continue;
                }
                if (entry.isDirectory()) {
                    continue;
                }
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.endsWith(".class")) {
                    long budget = nestedBudgetRemaining;
                    if (budget <= 0) {
                        addFinding("nested.limit.total-bytes", FindingCategory.POTENTIAL_RISK, Severity.HIGH,
                                "Nested JAR byte budget exhausted; remaining nested entries not inspected",
                                LegacyNames.truncate(path, 160), null, null, "budget=" + limits.maxNestedTotalBytes());
                        complete = false;
                        aborted = true;
                        note = "truncated: nested total byte budget";
                        break;
                    }
                    long allowedLong = Math.min(limits.maxClassBytes(), budget);
                    int limit = (int) Math.min(allowedLong, Integer.MAX_VALUE);
                    byte[] bytes = readBounded(zis, limit);
                    if (bytes == null) {
                        complete = false;
                        aborted = true;
                        if (allowedLong < limits.maxClassBytes()) {
                            addFinding("nested.limit.total-bytes", FindingCategory.POTENTIAL_RISK, Severity.HIGH,
                                    "Nested JAR byte budget exceeded while reading a class; remaining nested entries not inspected",
                                    LegacyNames.truncate(path, 160), null, null, "entry=" + LegacyNames.truncate(name, 120));
                            note = "truncated: nested total byte budget";
                        } else {
                            addFinding("zip.limit.class-size", FindingCategory.UNSAFE_UNFIXABLE, Severity.HIGH,
                                    "Nested class file exceeds maxClassBytes limit " + limits.maxClassBytes() + "; remaining nested entries not inspected",
                                    LegacyNames.truncate(loc, 160), null, null, "");
                            note = "truncated: nested class size limit";
                        }
                        break;
                    }
                    nestedBudgetRemaining -= bytes.length;
                    classes++;
                    nestedClassCount++;
                    processClass(bytes, path, name);
                } else if (lower.endsWith(".jar")) {
                    if (depth >= limits.maxNestedDepth()) {
                        addFinding("nested.limit.depth", FindingCategory.POTENTIAL_RISK, Severity.MEDIUM,
                                "Nested JAR depth limit " + limits.maxNestedDepth() + " reached; deeper JAR not inspected: " + loc,
                                LegacyNames.truncate(loc, 160), null, null, "depth=" + (depth + 1));
                        nestedJars.add(new NestedJarInfo(loc, null, entry.getSize() >= 0 ? entry.getSize() : 0L,
                                depth + 1, 0, 0, false, "skipped: nested depth limit"));
                        complete = false;
                        continue;
                    }
                    long budget = nestedBudgetRemaining;
                    if (budget <= 0) {
                        addFinding("nested.limit.total-bytes", FindingCategory.POTENTIAL_RISK, Severity.HIGH,
                                "Nested JAR byte budget exhausted; deeper JAR not inspected: " + loc,
                                LegacyNames.truncate(loc, 160), null, null, "");
                        nestedJars.add(new NestedJarInfo(loc, null, entry.getSize() >= 0 ? entry.getSize() : 0L,
                                depth + 1, 0, 0, false, "skipped: nested total byte budget exhausted"));
                        complete = false;
                        aborted = true;
                        note = "truncated: nested total byte budget";
                        break;
                    }
                    long allowedLong = Math.min(limits.maxNestedJarBytes(), budget);
                    int limit = (int) Math.min(allowedLong, Integer.MAX_VALUE);
                    byte[] bytes = readBounded(zis, limit);
                    if (bytes == null) {
                        addFinding("nested.limit.size", FindingCategory.POTENTIAL_RISK, Severity.HIGH,
                                "Nested JAR exceeds allowed size; deeper JAR not inspected: " + loc,
                                LegacyNames.truncate(loc, 160), null, null, "limit=" + limit);
                        nestedJars.add(new NestedJarInfo(loc, null, entry.getSize() >= 0 ? entry.getSize() : 0L,
                                depth + 1, 0, 0, false, "skipped: exceeds max nested jar size or total budget"));
                        complete = false;
                        continue;
                    }
                    nestedBudgetRemaining -= bytes.length;
                    scanNestedJar(bytes, loc, depth + 1);
                }
            }
        } catch (IOException | RuntimeException e) {
            malformed = true;
            complete = false;
            addFinding("nested.malformed", FindingCategory.POTENTIAL_RISK, Severity.HIGH,
                    "Could not read nested JAR as ZIP: " + e.getClass().getSimpleName()
                            + (e.getMessage() == null ? "" : ": " + e.getMessage()),
                    LegacyNames.truncate(path, 160), null, null, "");
        }
        String finalNote = note;
        if (malformed) {
            finalNote = finalNote.isEmpty() ? "malformed nested JAR" : finalNote + "; malformed nested JAR";
        } else if (aborted && finalNote.isEmpty()) {
            finalNote = "truncated";
        }
        nestedJars.add(new NestedJarInfo(path, sha, jarBytes.length, depth, entries, classes, !malformed, finalNote));
    }

    // ------------------------------------------------------------------ class scanning

    private void processClass(byte[] bytes, String jarPrefix, String entryName) {
        String fallback = deriveClassName(entryName);
        String locPrefix = jarPrefix == null ? "" : jarPrefix + "!/";
        if (bytes.length < 8 || (bytes[0] & 0xff) != 0xCA || (bytes[1] & 0xff) != 0xFE
                || (bytes[2] & 0xff) != 0xBA || (bytes[3] & 0xff) != 0xBE) {
            addFinding("class.malformed", FindingCategory.UNKNOWN, Severity.HIGH,
                    "Class file does not start with the 0xCAFEBABE magic number; class skipped",
                    locPrefix + fallback, fallback, null, entryName);
            complete = false;
            return;
        }
        int major = ((bytes[6] & 0xff) << 8) | (bytes[7] & 0xff);
        majorVersions.merge(major, 1, Integer::sum);
        if (major > JAVA_25_MAJOR) {
            newerThanJava25 = true;
            addFinding("class.version.too-new", FindingCategory.CONFIRMED_INCOMPATIBLE, Severity.HIGH,
                    "Class file major version " + major + " is newer than Java 25 (major " + JAVA_25_MAJOR
                            + "); the target JVM cannot load this class",
                    locPrefix + fallback, fallback, null, "major=" + major + ", minor=" + (((bytes[4] & 0xff) << 8) | (bytes[5] & 0xff)));
        }
        ClassInspector.Facts facts;
        try {
            facts = ClassInspector.inspect(bytes);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError && !(t instanceof StackOverflowError)) {
                throw (VirtualMachineError) t;
            }
            addFinding("class.malformed", FindingCategory.UNKNOWN, Severity.HIGH,
                    "Could not parse class file with ASM: " + t.getClass().getSimpleName()
                            + (t.getMessage() == null ? "" : ": " + LegacyNames.truncate(t.getMessage(), 120)),
                    locPrefix + fallback, fallback, null, entryName);
            complete = false;
            return;
        }
        String className = facts.internalName.replace('/', '.');
        String baseLoc = locPrefix + className;

        LinkedHashSet<String> legacyNames = new LinkedHashSet<>();
        List<String> missingApi = new ArrayList<>();
        List<String> nmsUnverified = new ArrayList<>();

        for (String internalRef : facts.typeRefs) {
            if (legacyNames.size() + missingApi.size() + nmsUnverified.size() > 2_000) {
                break;
            }
            String dotted = internalRef.replace('/', '.');
            if (LegacyNames.isVersionedCraftBukkit(dotted)) {
                refs.craftBukkitVersioned.add(dotted);
                legacyNames.add(dotted);
            } else if (LegacyNames.isVersionedNms(dotted)) {
                refs.nmsLegacyOrMissing.add(dotted);
                legacyNames.add(dotted);
            } else if (LegacyNames.isNms(dotted)) {
                if (targetIndex != null && targetIndex.available()) {
                    if (targetIndex.contains(dotted)) {
                        refs.nmsTarget.add(dotted);
                    } else {
                        refs.nmsLegacyOrMissing.add(dotted);
                        legacyNames.add(dotted);
                    }
                } else if (LegacyNames.looksLegacyNmsDotted(dotted, null)) {
                    refs.nmsLegacyOrMissing.add(dotted);
                    legacyNames.add(dotted);
                } else {
                    refs.nmsUnverified.add(dotted);
                    nmsUnverified.add(dotted);
                }
            } else if (LegacyNames.isBukkitApi(dotted)) {
                refs.bukkitApi.add(dotted);
                if (targetIndex != null && targetIndex.available() && !targetIndex.contains(dotted)) {
                    missingApi.add(dotted);
                }
                if (dotted.contains("CraftMagicNumbers")) {
                    addHint(refs.reflectionHints, refs.hintSeen, new Hint("craftmagicnumbers", dotted, baseLoc,
                            "type reference " + dotted));
                }
            }
        }

        boolean hasLegacyString = false;
        for (String s : facts.strings) {
            if (LegacyNames.looksLikeLegacyString(s, targetIndex)) {
                hasLegacyString = true;
                break;
            }
        }
        boolean anyLegacyClassLoad = false;

        // Class.forName / ClassLoader.loadClass sites (ViaReflection auto-remaps exact legacy class-name strings).
        for (ClassInspector.ClassLoadSite site : facts.classLoadSites) {
            String siteLoc = locPrefix + className + "#" + site.member();
            String targetString = site.constantTarget();
            if (targetString == null) {
                addFinding("reflection.dynamic-class-load", FindingCategory.POTENTIAL_RISK, Severity.MEDIUM,
                        site.call() + " with a non-constant class name cannot be statically remapped; verify runtime target class names on "
                                + ViaConstants.TARGET_SERVER,
                        siteLoc, className, site.member(), site.evidence());
                addHint(refs.reflectionHints, refs.hintSeen, new Hint("class-load-dynamic", site.call(), siteLoc, site.evidence()));
                continue;
            }
            String dotted = targetString.indexOf('/') >= 0 && targetString.indexOf('.') < 0
                    ? targetString.replace('/', '.')
                    : targetString;
            String internal = dotted.replace('.', '/');
            if (dotted.isEmpty() || dotted.length() > 512 || dotted.indexOf(';') >= 0 || dotted.indexOf('[') >= 0) {
                addFinding("reflection.dynamic-class-load", FindingCategory.POTENTIAL_RISK, Severity.MEDIUM,
                        site.call() + " uses a constant string that is not a plain class name; cannot be statically remapped",
                        siteLoc, className, site.member(), site.evidence());
                addHint(refs.reflectionHints, refs.hintSeen, new Hint("class-load-constant", LegacyNames.truncate(targetString, 120),
                        siteLoc, site.evidence()));
                continue;
            }
            boolean confirmedLegacy = false;
            boolean authoritative = false;
            String mappedTo = null;
            if (probe.supportsClassNameMapping()) {
                authoritative = true;
                try {
                    Optional<String> mapped = probe.mapClassName(internal);
                    if (mapped != null && mapped.isPresent()) {
                        confirmedLegacy = true;
                        mappedTo = mapped.get().replace('/', '.');
                    }
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError && !(t instanceof StackOverflowError)) {
                        throw (VirtualMachineError) t;
                    }
                    authoritative = false;
                }
            }
            if (!confirmedLegacy && (LegacyNames.isVersionedCraftBukkit(dotted) || LegacyNames.isVersionedNms(dotted))) {
                confirmedLegacy = true;
            }
            if (!confirmedLegacy && !authoritative) {
                confirmedLegacy = LegacyNames.looksLikeLegacyClassName(dotted, targetIndex);
            }
            if (confirmedLegacy) {
                anyLegacyClassLoad = true;
                String detail = site.call() + " of legacy class name '" + LegacyNames.truncate(dotted, 120)
                        + "' has an exact constant class-name string and can be statically remapped by ViaReflection"
                        + (mappedTo == null ? "" : " to '" + LegacyNames.truncate(mappedTo, 120) + "'");
                addFinding("reflection.class-name-remap", FindingCategory.AUTO_TRANSFORMABLE, Severity.LOW,
                        detail, siteLoc, className, site.member(), site.evidence());
                addHint(refs.reflectionHints, refs.hintSeen, new Hint("class-load-remappable", dotted, siteLoc, site.evidence()));
            } else if (LegacyNames.isNms(dotted)
                    && (targetIndex == null || !targetIndex.available() || !targetIndex.contains(dotted))) {
                anyLegacyClassLoad = true;
                addFinding("reflection.unverified-class-name", FindingCategory.NEEDS_DEDICATED_PATCH, Severity.MEDIUM,
                        site.call() + " loads NMS class '" + LegacyNames.truncate(dotted, 120)
                                + "' which could not be confirmed as a current 26.1.2 class name or a mapped legacy name",
                        siteLoc, className, site.member(), site.evidence());
                addHint(refs.reflectionHints, refs.hintSeen, new Hint("class-load-unverified", dotted, siteLoc, site.evidence()));
            } else {
                addHint(refs.reflectionHints, refs.hintSeen, new Hint("class-load-constant", dotted, siteLoc, site.evidence()));
            }
        }

        if (!legacyNames.isEmpty()) {
            String legacyList = joinLimited(legacyNames, MAX_EVIDENCE_NAMES);
            MappingProbeResult result = probeClassSafe(bytes);
            switch (result.status()) {
                case TRANSFORMED -> addFinding("mapping.transformable", FindingCategory.AUTO_TRANSFORMABLE, Severity.LOW,
                        "Mapping engine can transform this class; legacy reference(s): " + legacyList,
                        baseLoc, className, null, LegacyNames.truncate(result.detail(), 240));
                case UNSUPPORTED -> {
                    String d = result.detail().toLowerCase(Locale.ROOT);
                    boolean unsafe = d.contains("unfixable") || d.contains("unsafe") || d.contains("native");
                    addFinding("mapping.unsupported", unsafe ? FindingCategory.UNSAFE_UNFIXABLE : FindingCategory.NEEDS_DEDICATED_PATCH,
                            Severity.HIGH,
                            "Mapping engine declined to transform this class with legacy reference(s): " + legacyList
                                    + "; " + LegacyNames.truncate(result.detail(), 200),
                            baseLoc, className, null, LegacyNames.truncate(result.detail(), 240));
                }
                case UNCHANGED -> addFinding("mapping.unchanged", FindingCategory.NEEDS_DEDICATED_PATCH, Severity.HIGH,
                        "Mapping engine returned UNCHANGED although legacy reference(s) were detected: " + legacyList,
                        baseLoc, className, null, LegacyNames.truncate(result.detail(), 240));
                default -> addFinding("legacy.reference", FindingCategory.NEEDS_DEDICATED_PATCH, Severity.HIGH,
                        "Legacy reference(s) require the mapping engine or a dedicated patch: " + legacyList,
                        baseLoc, className, null, "mapping probe: " + LegacyNames.truncate(result.detail(), 200));
            }
        }

        if (!missingApi.isEmpty()) {
            String list = joinLimited(missingApi, MAX_EVIDENCE_NAMES);
            addFinding("api.missing", FindingCategory.CONFIRMED_INCOMPATIBLE, Severity.HIGH,
                    "Referenced Bukkit/Paper API class(es) not present in target server " + ViaConstants.TARGET_SERVER + ": " + list,
                    baseLoc, className, null, list);
        }
        if (!nmsUnverified.isEmpty()) {
            String list = joinLimited(nmsUnverified, MAX_EVIDENCE_NAMES);
            addFinding("nms.unverified", FindingCategory.POTENTIAL_RISK, Severity.MEDIUM,
                    "NMS reference(s) could not be verified because the target server class index is unavailable: " + list,
                    baseLoc, className, null, list);
        }

        boolean legacyContext = !legacyNames.isEmpty() || hasLegacyString || anyLegacyClassLoad;
        for (ClassInspector.HintUsage h : facts.reflectionHints) {
            String hintLoc = locPrefix + className + "#" + h.member();
            addHint(refs.reflectionHints, refs.hintSeen, new Hint(h.kind(), h.target(), hintLoc, h.evidence()));
            switch (h.kind()) {
                case "craftmagicnumbers" -> addFinding("reflection.craft-magic-numbers", FindingCategory.NEEDS_DEDICATED_PATCH,
                        Severity.HIGH, "Uses internal CraftMagicNumbers API (" + h.target()
                                + "); internal version-specific access needs a dedicated patch or verification",
                        hintLoc, className, h.member(), h.evidence());
                case "bukkit-unsafe" -> addFinding("reflection.bukkit-unsafe", FindingCategory.POTENTIAL_RISK,
                        Severity.HIGH, "Calls Bukkit.getUnsafe(); internal server access must be verified on target "
                                + ViaConstants.TARGET_SERVER, hintLoc, className, h.member(), h.evidence());
                case "unsafe" -> addFinding("reflection.unsafe", FindingCategory.NEEDS_DEDICATED_PATCH,
                        Severity.HIGH, "Uses Unsafe memory/field access (" + h.target()
                                + "); this is not auto-remappable and needs verification or a dedicated patch",
                        hintLoc, className, h.member(), h.evidence());
                case "methodhandles" -> addFinding("reflection.method-handles",
                        legacyContext ? FindingCategory.NEEDS_DEDICATED_PATCH : FindingCategory.POTENTIAL_RISK,
                        legacyContext ? Severity.HIGH : Severity.MEDIUM,
                        "Uses MethodHandles (" + h.target()
                                + "); reflected member names/descriptors cannot be proven unchanged on "
                                + ViaConstants.TARGET_SERVER + "; verify dynamic lookups separately",
                        hintLoc, className, h.member(), h.evidence());
                case "reflection-member" -> addFinding("reflection.member-lookup",
                        legacyContext ? FindingCategory.NEEDS_DEDICATED_PATCH : FindingCategory.POTENTIAL_RISK,
                        legacyContext ? Severity.HIGH : Severity.MEDIUM,
                        "Method/field reflection via " + h.target()
                                + (legacyContext ? " in a class with legacy references/version strings" : "")
                                + "; only verified constant member lookups can be remapped on "
                                + ViaConstants.TARGET_SERVER + "; review or add a dedicated patch",
                        hintLoc, className, h.member(), h.evidence());
                default -> addFinding("reflection.other", FindingCategory.POTENTIAL_RISK, Severity.MEDIUM,
                        "Reflection hint " + h.target(), hintLoc, className, h.member(), h.evidence());
            }
        }

        for (ClassInspector.HintUsage h : facts.versionHints) {
            String hintLoc = locPrefix + className + "#" + h.member();
            addHint(refs.versionCheckHints, refs.hintSeen, new Hint(h.kind(), h.target(), hintLoc, h.evidence()));
            if ("version-string".equals(h.kind())) {
                addFinding("version.check.string", FindingCategory.POTENTIAL_RISK, Severity.MEDIUM,
                        "String constant '" + LegacyNames.truncate(h.target(), 60)
                                + "' looks like an old Minecraft/Bukkit version; version-gated code paths may misbehave on "
                                + ViaConstants.TARGET_SERVER,
                        hintLoc, className, h.member(), h.evidence());
            } else {
                addFinding("version.check.api", FindingCategory.POTENTIAL_RISK, Severity.MEDIUM,
                        "Calls version API " + h.target() + "(); runtime version parsing may gate old behavior on "
                                + ViaConstants.TARGET_SERVER,
                        hintLoc, className, h.member(), h.evidence());
            }
        }
    }

    private MappingProbeResult probeClassSafe(byte[] bytes) {
        try {
            MappingProbeResult r = probe.probeClass(bytes);
            return r == null ? MappingProbeResult.notAvailable("mapping probe returned null") : r;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError && !(t instanceof StackOverflowError)) {
                throw (VirtualMachineError) t;
            }
            return MappingProbeResult.unsupported("mapping probe error: " + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage()));
        }
    }

    private static String deriveClassName(String entryName) {
        String n = entryName;
        if (n.startsWith("/")) {
            n = n.substring(1);
        }
        if (n.endsWith(".class")) {
            n = n.substring(0, n.length() - ".class".length());
        }
        return n.replace('/', '.');
    }

    // ------------------------------------------------------------------ metadata

    private void parseMetadata(Map<String, byte[]> files) {
        boolean hasPluginYml = files.containsKey("plugin.yml");
        boolean hasPaperYml = files.containsKey("paper-plugin.yml");
        if (!hasPluginYml && !hasPaperYml) {
            addFinding("metadata.missing", FindingCategory.CONFIRMED_INCOMPATIBLE, Severity.HIGH,
                    "Neither plugin.yml nor paper-plugin.yml is present; the JAR cannot be loaded as a Paper plugin",
                    pluginJar == null ? "" : pluginJar.toString(), null, null, "");
            return;
        }
        Descriptor pluginYml = hasPluginYml ? parseDescriptor("plugin.yml", files.get("plugin.yml")) : null;
        Descriptor paperYml = hasPaperYml ? parseDescriptor("paper-plugin.yml", files.get("paper-plugin.yml")) : null;
        if (pluginYml == null && paperYml == null) {
            metadata = PluginMetadata.empty();
            return;
        }
        Descriptor primary = pluginYml != null ? pluginYml : paperYml;
        Descriptor secondary = pluginYml != null ? paperYml : pluginYml;
        List<String> sources = new ArrayList<>();
        if (pluginYml != null) {
            sources.add("plugin.yml");
        }
        if (paperYml != null) {
            sources.add("paper-plugin.yml");
        }
        LinkedHashSet<String> depend = new LinkedHashSet<>(primary.depend);
        LinkedHashSet<String> softdepend = new LinkedHashSet<>(primary.softdepend);
        LinkedHashSet<String> loadbefore = new LinkedHashSet<>(primary.loadbefore);
        if (secondary != null) {
            if (depend.isEmpty()) {
                depend.addAll(secondary.depend);
            }
            if (softdepend.isEmpty()) {
                softdepend.addAll(secondary.softdepend);
            }
            if (loadbefore.isEmpty()) {
                loadbefore.addAll(secondary.loadbefore);
            }
        }
        Descriptor paper = paperYml;
        if (paper != null) {
            // paper-plugin.yml dependencies.plugins entries are plugin dependencies; fold them into depend/softdepend.
            depend.addAll(paper.requiredPluginDeps);
            softdepend.addAll(paper.optionalPluginDeps);
        }
        metadata = new PluginMetadata(
                firstNonBlank(primary.name, secondary == null ? "" : secondary.name),
                firstNonBlank(primary.version, secondary == null ? "" : secondary.version),
                firstNonBlank(primary.main, secondary == null ? "" : secondary.main),
                firstNonBlank(primary.apiVersion, secondary == null ? "" : secondary.apiVersion),
                new ArrayList<>(depend),
                new ArrayList<>(softdepend),
                new ArrayList<>(loadbefore),
                primary.authors.isEmpty() && secondary != null ? secondary.authors : primary.authors,
                firstNonBlank(primary.description, secondary == null ? "" : secondary.description),
                firstNonBlank(primary.website, secondary == null ? "" : secondary.website),
                paperYml != null,
                sources,
                paper == null ? List.of() : paper.paperServerDependencies,
                paper == null ? List.of() : paper.paperBootstrapDependencies,
                paper == null ? List.of() : paper.paperPluginDependencies);

        List<String> missing = new ArrayList<>();
        if (metadata.name().isBlank()) {
            missing.add("name");
        }
        if (metadata.main().isBlank()) {
            missing.add("main");
        }
        if (!missing.isEmpty()) {
            addFinding("metadata.missing-fields", FindingCategory.CONFIRMED_INCOMPATIBLE, Severity.HIGH,
                    "Descriptor is missing required field(s) " + missing + "; a Paper plugin cannot load without them",
                    sources.isEmpty() ? "" : sources.get(0), null, null, "fields=" + missing);
        } else if (metadata.version().isBlank()) {
            addFinding("metadata.missing-fields", FindingCategory.POTENTIAL_RISK, Severity.LOW,
                    "Descriptor does not declare a version", sources.isEmpty() ? "" : sources.get(0), null, null, "fields=[version]");
        }
        checkApiVersion(metadata, sources.isEmpty() ? "" : sources.get(0));
    }

    private void checkApiVersion(PluginMetadata meta, String location) {
        String raw = meta.apiVersion().trim();
        if (raw.isEmpty()) {
            addFinding("metadata.api-version.missing", FindingCategory.POTENTIAL_RISK, Severity.LOW,
                    "No api-version declared; legacy compatibility behavior may be used by the server", location, null, null, "");
            return;
        }
        int[] declared = parseVersion(raw);
        int[] target = parseVersion(ViaConstants.TARGET_SERVER);
        if (declared == null || target == null) {
            addFinding("metadata.api-version.unparseable", FindingCategory.POTENTIAL_RISK, Severity.MEDIUM,
                    "api-version '" + LegacyNames.truncate(raw, 40) + "' is not a numeric version and could not be compared with target "
                            + ViaConstants.TARGET_SERVER, location, null, null, "api-version=" + raw);
            return;
        }
        int cmp = 0;
        for (int i = 0; i < 2; i++) {
            int a = i < declared.length ? declared[i] : 0;
            int b = i < target.length ? target[i] : 0;
            if (a != b) {
                cmp = Integer.compare(a, b);
                break;
            }
        }
        if (cmp > 0) {
            addFinding("metadata.api-version.newer", FindingCategory.CONFIRMED_INCOMPATIBLE, Severity.HIGH,
                    "Declared api-version '" + LegacyNames.truncate(raw, 40) + "' is newer than target " + ViaConstants.TARGET_SERVER
                            + "; the server rejects plugins requiring an unsupported API version",
                    location, null, null, "api-version=" + raw + ", target=" + ViaConstants.TARGET_SERVER);
        } else if (cmp < 0) {
            addFinding("metadata.api-version.older", FindingCategory.POTENTIAL_RISK, Severity.MEDIUM,
                    "Declared api-version '" + LegacyNames.truncate(raw, 40) + "' is older than target " + ViaConstants.TARGET_SERVER
                            + "; legacy API compatibility mode may change behavior, review version-gated paths",
                    location, null, null, "api-version=" + raw + ", target=" + ViaConstants.TARGET_SERVER);
        }
    }

    private static int[] parseVersion(String raw) {
        String[] parts = raw.trim().split("\\.");
        if (parts.length < 1 || parts.length > 3) {
            return null;
        }
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i].trim();
            if (p.isEmpty() || p.length() > 6) {
                return null;
            }
            for (int j = 0; j < p.length(); j++) {
                if (!Character.isDigit(p.charAt(j))) {
                    return null;
                }
            }
            out[i] = Integer.parseInt(p);
        }
        return out;
    }

    private Descriptor parseDescriptor(String fileName, byte[] bytes) {
        Object loaded;
        try {
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            options.setMaxAliasesForCollections(50);
            options.setNestingDepthLimit(50);
            options.setCodePointLimit(1_000_000);
            Yaml yaml = new Yaml(new SafeConstructor(options));
            loaded = yaml.load(new String(bytes, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            addFinding("metadata.malformed", FindingCategory.POTENTIAL_RISK, Severity.HIGH,
                    "Could not parse " + fileName + " safely with SnakeYAML SafeConstructor: " + e.getClass().getSimpleName()
                            + (e.getMessage() == null ? "" : ": " + LegacyNames.truncate(e.getMessage(), 160)),
                    fileName, null, null, fileName);
            return null;
        }
        if (loaded == null) {
            addFinding("metadata.empty", FindingCategory.POTENTIAL_RISK, Severity.HIGH,
                    fileName + " is empty and declares no plugin metadata", fileName, null, null, fileName);
            return null;
        }
        if (!(loaded instanceof Map<?, ?> root)) {
            addFinding("metadata.malformed", FindingCategory.POTENTIAL_RISK, Severity.HIGH,
                    fileName + " root is not a YAML mapping; metadata ignored", fileName, null, null, fileName);
            return null;
        }
        Descriptor d = new Descriptor();
        d.name = scalar(root.get("name"));
        d.version = scalar(root.get("version"));
        d.main = scalar(root.get("main"));
        d.apiVersion = scalar(root.get("api-version"));
        d.depend = stringList(root.get("depend"));
        d.softdepend = stringList(root.get("softdepend"));
        d.loadbefore = stringList(root.get("loadbefore"));
        d.authors = stringList(root.get("authors"));
        d.description = scalar(root.get("description"));
        d.website = scalar(root.get("website"));

        Object depsObj = root.get("dependencies");
        if (depsObj instanceof Map<?, ?> deps) {
            d.paperServerDependencies = dependencyNames(deps.get("server"));
            d.paperBootstrapDependencies = dependencyNames(deps.get("bootstrap"));
            List<String> allPluginDeps = dependencyNames(deps.get("plugins"));
            d.paperPluginDependencies = allPluginDeps;
            Object plugins = deps.get("plugins");
            if (plugins instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> m) {
                        String n = scalar(m.get("name"));
                        if (!n.isBlank()) {
                            Object required = m.get("required");
                            boolean isRequired = !(required instanceof Boolean b) || b;
                            if (isRequired) {
                                d.requiredPluginDeps.add(n);
                            } else {
                                d.optionalPluginDeps.add(n);
                            }
                        }
                    } else {
                        String n = scalar(item);
                        if (!n.isBlank()) {
                            d.optionalPluginDeps.add(n);
                        }
                    }
                }
            } else {
                for (String n : allPluginDeps) {
                    d.requiredPluginDeps.add(n);
                }
            }
        }
        return d;
    }

    private static List<String> dependencyNames(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    String n = scalar(m.get("name"));
                    if (!n.isBlank()) {
                        out.add(n);
                    }
                } else {
                    String n = scalar(item);
                    if (!n.isBlank()) {
                        out.add(n);
                    }
                }
            }
        } else if (value instanceof Map<?, ?> m) {
            String n = scalar(m.get("name"));
            if (!n.isBlank()) {
                out.add(n);
            }
        } else {
            String n = scalar(value);
            if (!n.isBlank()) {
                out.add(n);
            }
        }
        return out;
    }

    private static String scalar(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof String s) {
            return s;
        }
        if (value instanceof Map<?, ?> || value instanceof List<?>) {
            return "";
        }
        return String.valueOf(value);
    }

    private static List<String> stringList(Object value) {
        List<String> out = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                String s = scalar(item);
                if (!s.isBlank()) {
                    out.add(s);
                }
            }
        } else {
            String s = scalar(value);
            if (!s.isBlank()) {
                out.add(s);
            }
        }
        return out;
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : (b == null ? "" : b);
    }

    private static final class Descriptor {
        String name = "";
        String version = "";
        String main = "";
        String apiVersion = "";
        String description = "";
        String website = "";
        List<String> depend = List.of();
        List<String> softdepend = List.of();
        List<String> loadbefore = List.of();
        List<String> authors = List.of();
        List<String> paperServerDependencies = List.of();
        List<String> paperBootstrapDependencies = List.of();
        List<String> paperPluginDependencies = List.of();
        final List<String> requiredPluginDeps = new ArrayList<>();
        final List<String> optionalPluginDeps = new ArrayList<>();
    }

    // ------------------------------------------------------------------ findings/report

    private void addFinding(String kind, FindingCategory category, Severity severity, String detail,
                            String location, String className, String member, String evidence) {
        String key = kind + "|" + category + "|" + location + "|" + evidence;
        if (!findingKeys.add(key)) {
            return;
        }
        if (findings.size() >= MAX_FINDINGS) {
            if (!findingsTruncated) {
                findingsTruncated = true;
                findings.add(new Finding("report.truncated", FindingCategory.UNKNOWN, Severity.LOW,
                        "More than " + MAX_FINDINGS + " findings were produced; additional findings were omitted",
                        "", null, null, ""));
            }
            return;
        }
        findings.add(new Finding(kind, category, severity, detail, location, className, member, evidence));
    }

    private static String joinLimited(Iterable<String> items, int max) {
        StringBuilder sb = new StringBuilder();
        int count = 0;
        int total = 0;
        for (String item : items) {
            total++;
            if (count < max) {
                if (count > 0) {
                    sb.append(", ");
                }
                sb.append(item);
                count++;
            }
        }
        if (total > count) {
            sb.append(" (+").append(total - count).append(" more)");
        }
        return sb.toString();
    }

    private static void addHint(List<Hint> list, Set<String> seen, Hint hint) {
        String key = hint.kind() + "|" + hint.target() + "|" + hint.location() + "|" + hint.evidence();
        if (seen.add(key) && list.size() < MAX_REFERENCE_HINTS) {
            list.add(hint);
        }
    }

    private ScanReport build(String pathStr, boolean scannedFlag, String mappingDesc, String targetDesc) {
        References references = new References(
                new ArrayList<>(refs.bukkitApi),
                new ArrayList<>(refs.nmsTarget),
                new ArrayList<>(refs.nmsLegacyOrMissing),
                new ArrayList<>(refs.nmsUnverified),
                new ArrayList<>(refs.craftBukkitVersioned),
                new ArrayList<>(refs.reflectionHints),
                new ArrayList<>(refs.versionCheckHints));
        Map<String, Integer> majors = new TreeMap<>();
        for (Map.Entry<Integer, Integer> e : majorVersions.entrySet()) {
            majors.put(String.valueOf(e.getKey()), e.getValue());
        }

        boolean hasConfirmed = false;
        boolean hasUnsafe = false;
        boolean hasAuto = false;
        boolean hasNeedsPatch = false;
        boolean hasRiskOrUnknown = false;
        for (Finding f : findings) {
            switch (f.category()) {
                case CONFIRMED_INCOMPATIBLE -> hasConfirmed = true;
                case UNSAFE_UNFIXABLE -> hasUnsafe = true;
                case AUTO_TRANSFORMABLE -> hasAuto = true;
                case NEEDS_DEDICATED_PATCH -> hasNeedsPatch = true;
                case POTENTIAL_RISK, UNKNOWN -> hasRiskOrUnknown = true;
            }
        }
        String status;
        if (!scannedFlag) {
            status = ScanReport.STATUS_NOT_SCANNED;
        } else if (hasConfirmed || hasUnsafe) {
            status = ScanReport.STATUS_INCOMPATIBILITY_DETECTED;
        } else if (hasAuto || hasNeedsPatch) {
            status = ScanReport.STATUS_TRANSFORMATION_OR_PATCH_REQUIRED;
        } else if (hasRiskOrUnknown || !complete) {
            status = ScanReport.STATUS_REVIEW_REQUIRED;
        } else {
            status = ScanReport.STATUS_NO_KNOWN_ISSUE;
        }
        return new ScanReport(
                pathStr,
                sha256,
                sizeBytes,
                Instant.now().toString(),
                metadata,
                classCount,
                nestedClassCount,
                majors,
                newerThanJava25,
                new ArrayList<>(nestedJars),
                references,
                new ArrayList<>(findings),
                status,
                complete,
                scannedFlag,
                mappingDesc,
                targetDesc);
    }

    private static String sha256(InputStream in) throws IOException {
        MessageDigest md = newDigest();
        byte[] buf = new byte[16 * 1024];
        int r;
        while ((r = in.read(buf)) != -1) {
            md.update(buf, 0, r);
        }
        return hex(md.digest());
    }

    private static String sha256Bytes(byte[] bytes) {
        MessageDigest md = newDigest();
        md.update(bytes);
        return hex(md.digest());
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    static String hex(byte[] digest) {
        char[] hexChars = "0123456789abcdef".toCharArray();
        char[] out = new char[digest.length * 2];
        for (int i = 0; i < digest.length; i++) {
            int v = digest[i] & 0xff;
            out[i * 2] = hexChars[v >>> 4];
            out[i * 2 + 1] = hexChars[v & 0x0f];
        }
        return new String(out);
    }

    /** Mutable per-scan reference sets, frozen into {@link References} at report build time. */
    private static final class Reply {
        final TreeSet<String> bukkitApi = new TreeSet<>();
        final TreeSet<String> nmsTarget = new TreeSet<>();
        final TreeSet<String> nmsLegacyOrMissing = new TreeSet<>();
        final TreeSet<String> nmsUnverified = new TreeSet<>();
        final TreeSet<String> craftBukkitVersioned = new TreeSet<>();
        final List<Hint> reflectionHints = new ArrayList<>();
        final List<Hint> versionCheckHints = new ArrayList<>();
        final Set<String> hintSeen = new HashSet<>();
    }
}
