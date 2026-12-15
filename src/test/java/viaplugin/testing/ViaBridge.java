package viaplugin.testing;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Reflective bridge to the mapping engine ({@code viaplugin.mapping.MappingEngine}) and the
 * scanner ({@code viaplugin.scan.ViaScanner}).
 *
 * <p>Those packages are owned by other ViaPlugin modules and are being written in parallel with
 * this harness. Reflection keeps the harness compilable even if the exact record/accessor shape
 * changes slightly. The documented contract is:</p>
 *
 * <pre>
 *   MappingEngine engine = MappingEngine.loadBundled();
 *   RemapResult r = engine.remapClass(byte[] classBytes);
 *   // r.status() -> UNCHANGED | TRANSFORMED | UNSUPPORTED (or public field status)
 *   // r.bytes(), r.issues(), r.changes()
 *
 *   ScanResult s = new ViaScanner().scan(Path jar);
 *   // s.legacyRefs / s.classes / s.issues  (best-effort extraction)
 * </pre>
 *
 * <p>If either class is missing, the bridge reports {@code available=false} with a reason instead
 * of throwing, so harnesses degrade to SKIPPED rather than crashing.</p>
 */
final class ViaBridge {
    private static final Object NOT_FOUND = new Object();

    private ViaBridge() {
    }

    // ------------------------------------------------------------------
    // Mapping engine
    // ------------------------------------------------------------------

    static final class RemapOutcome {
        String status = "UNKNOWN";
        byte[] bytes;
        List<String> issues = new ArrayList<>();
        int changes;
        String error;
        String rawStatus;

        boolean isUnchanged() {
            return "UNCHANGED".equals(status);
        }

        boolean isTransformed() {
            return "TRANSFORMED".equals(status);
        }

        boolean isUnsupported() {
            return "UNSUPPORTED".equals(status);
        }

        boolean failed() {
            return error != null;
        }
    }

    static final class Engine {
        static final String CLASS_NAME = "viaplugin.mapping.MappingEngine";
        final boolean available;
        final String error;
        final String api;
        final Object instance;
        final Method remapClass;

        private Engine(boolean available, String error, String api, Object instance, Method remapClass) {
            this.available = available;
            this.error = error;
            this.api = api;
            this.instance = instance;
            this.remapClass = remapClass;
        }

        static Engine load() {
            Class<?> cls;
            try {
                cls = Class.forName(CLASS_NAME);
            } catch (ClassNotFoundException | LinkageError e) {
                return new Engine(false, "class " + CLASS_NAME + " not present on the test runtime classpath ("
                        + e.getClass().getSimpleName() + ")", "unavailable", null, null);
            }
            Object instance;
            try {
                Method loadBundled = findStaticNoArg(cls, "loadBundled");
                if (loadBundled != null) {
                    instance = loadBundled.invoke(null);
                } else {
                    instance = cls.getDeclaredConstructor().newInstance();
                }
            } catch (Throwable t) {
                return new Engine(false, "failed to initialise mapping engine: " + describeThrowable(t),
                        "unavailable", null, null);
            }
            if (instance == null) {
                return new Engine(false, "MappingEngine.loadBundled() returned null", "unavailable", null, null);
            }
            Method remap = null;
            try {
                remap = cls.getMethod("remapClass", byte[].class);
            } catch (NoSuchMethodException ignored) {
                try {
                    remap = instance.getClass().getMethod("remapClass", byte[].class);
                } catch (NoSuchMethodException ignored2) {
                    // handled below
                }
            }
            if (remap == null) {
                return new Engine(false, "public method remapClass(byte[]) not found on " + cls.getName(),
                        "unavailable", instance, null);
            }
            return new Engine(true, null,
                    "viaplugin.mapping.MappingEngine.loadBundled().remapClass(byte[]) -> RemapResult", instance, remap);
        }

        RemapOutcome remap(byte[] classBytes) {
            RemapOutcome outcome = new RemapOutcome();
            if (!available) {
                outcome.error = "mapping engine unavailable: " + error;
                return outcome;
            }
            if (classBytes == null) {
                outcome.error = "null class bytes";
                return outcome;
            }
            Object result;
            try {
                result = remapClass.invoke(instance, (Object) classBytes);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                outcome.error = "remapClass threw " + TestSupport.stackTrace(cause);
                return outcome;
            } catch (Throwable t) {
                outcome.error = "remapClass invocation failed: " + TestSupport.stackTrace(t);
                return outcome;
            }
            if (result == null) {
                outcome.error = "remapClass returned null";
                return outcome;
            }
            if (result instanceof byte[] direct) {
                // Defensive: if an older API returns raw bytes, treat non-identical bytes as transformed.
                outcome.bytes = direct;
                outcome.status = java.util.Arrays.equals(direct, classBytes) ? "UNCHANGED" : "TRANSFORMED";
                outcome.rawStatus = outcome.status;
                return outcome;
            }
            Object statusObj = readMember(result, "status", "getStatus", "state", "getState");
            if (statusObj != NOT_FOUND && statusObj != null) {
                String raw = statusObj instanceof Enum<?> e ? e.name() : String.valueOf(statusObj);
                outcome.rawStatus = raw;
                outcome.status = normalizeStatus(raw);
            } else {
                outcome.rawStatus = "UNKNOWN";
                outcome.status = "UNKNOWN";
            }
            Object bytesObj = readMember(result, "bytes", "getBytes", "classBytes", "getClassBytes",
                    "transformedBytes", "getTransformedBytes", "output", "getOutput");
            if (bytesObj instanceof byte[] b) {
                outcome.bytes = b;
            } else if (outcome.isUnchanged()) {
                outcome.bytes = classBytes;
            }
            Object issuesObj = readMember(result, "issues", "getIssues", "problems", "getProblems");
            if (issuesObj != NOT_FOUND && issuesObj != null) {
                outcome.issues = stringifyAll(issuesObj, 100);
            }
            Object changesObj = readMember(result, "changes", "getChanges", "changeCount", "getChangeCount");
            if (changesObj instanceof Number n) {
                outcome.changes = n.intValue();
            } else if (changesObj instanceof Collection<?> c) {
                outcome.changes = c.size();
            } else if (changesObj != NOT_FOUND && changesObj != null && changesObj.getClass().isArray()) {
                outcome.changes = Array.getLength(changesObj);
            }
            if (outcome.bytes == null && !outcome.isUnsupported()) {
                if (outcome.isTransformed()) {
                    outcome.error = "RemapResult status=TRANSFORMED but no byte[] result bytes were found via reflection";
                } else if (!outcome.isUnchanged()) {
                    outcome.error = "unrecognised RemapResult status '" + outcome.rawStatus + "'";
                }
            }
            return outcome;
        }

        String describe() {
            return available ? api : "unavailable (" + error + ")";
        }

        /** Best-effort snapshot of {@code MappingEngine.stats()} (MappingStats record or bean). */
        Map<String, Object> stats() {
            Map<String, Object> out = new LinkedHashMap<>();
            if (!available || instance == null) {
                return out;
            }
            Object stats = readMember(instance, "stats", "getStats");
            if (stats == null || stats == NOT_FOUND) {
                return out;
            }
            for (String name : new String[] {"dataVersion", "remapCalls", "transformedClasses", "unchangedClasses",
                    "unsupportedClasses", "referenceChanges", "targetClassCount"}) {
                String getter = "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
                Object v = readMember(stats, name, getter);
                if (v != NOT_FOUND && v != null) {
                    out.put(name, v);
                }
            }
            return out;
        }
    }

    private static String normalizeStatus(String raw) {
        String s = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (s.contains("UNCHANGED") || s.equals("NO_CHANGE") || s.equals("NOOP") || s.equals("IDENTITY")) {
            return "UNCHANGED";
        }
        if (s.contains("TRANSFORMED") || s.contains("REMAP") && !s.contains("UNSUPPORTED")) {
            return "TRANSFORMED";
        }
        if (s.contains("UNSUPPORTED") || s.contains("INCOMPATIBLE") || s.contains("FAILED")) {
            return "UNSUPPORTED";
        }
        return s.isEmpty() ? "UNKNOWN" : s;
    }

    // ------------------------------------------------------------------
    // Scanner
    // ------------------------------------------------------------------

    static final class ScanOutcome {
        boolean classAvailable;
        boolean ok;
        String error;
        Integer legacyRefs;
        String legacyRefsSource;
        Integer classes;
        Integer issues;
        Integer nmsLegacyOrMissing;
        Integer nmsUnverified;
        Integer craftBukkitVersioned;
        Integer nmsTarget;
        Integer reflectionHints;
        Integer versionCheckHints;
        Integer findings;
        String compatibilityStatus;
        Boolean complete;
        Boolean scanned;
        String rawSummary;
        String api = "unavailable";
    }

    static final class Scanner {
        static final String CLASS_NAME = "viaplugin.scan.ViaScanner";
        final boolean available;
        final String error;
        final String api;
        final Object instance;
        final Method scanMethod;
        final Class<?> paramType;

        private Scanner(boolean available, String error, String api, Object instance, Method scanMethod, Class<?> paramType) {
            this.available = available;
            this.error = error;
            this.api = api;
            this.instance = instance;
            this.scanMethod = scanMethod;
            this.paramType = paramType;
        }

        String describe() {
            return available ? api : "unavailable (" + error + ")";
        }

        static Scanner load() {
            Class<?> cls;
            try {
                cls = Class.forName(CLASS_NAME);
            } catch (ClassNotFoundException | LinkageError e) {
                return new Scanner(false, "class " + CLASS_NAME + " not present on the test runtime classpath ("
                        + e.getClass().getSimpleName() + ")", "unavailable", null, null, null);
            }
            Object instance;
            try {
                instance = cls.getDeclaredConstructor().newInstance();
            } catch (Throwable t) {
                return new Scanner(false, "failed to instantiate ViaScanner: " + describeThrowable(t),
                        "unavailable", null, null, null);
            }
            Method scan = null;
            Class<?> param = null;
            for (Class<?> candidate : new Class<?>[] {Path.class, java.io.File.class, String.class}) {
                try {
                    scan = cls.getMethod("scan", candidate);
                    param = candidate;
                    break;
                } catch (NoSuchMethodException ignored) {
                    // try next
                }
            }
            if (scan == null) {
                return new Scanner(false, "public method scan(Path|File|String) not found on " + cls.getName(),
                        "unavailable", instance, null, null);
            }
            String api = "new " + cls.getSimpleName() + "().scan(" + param.getSimpleName() + ")";
            return new Scanner(true, null, api, instance, scan, param);
        }

        ScanOutcome scan(Path jar) {
            ScanOutcome out = new ScanOutcome();
            out.classAvailable = true;
            out.api = api;
            if (!available) {
                out.error = error;
                return out;
            }
            Object arg = jar;
            if (paramType == java.io.File.class) {
                arg = jar.toFile();
            } else if (paramType == String.class) {
                arg = jar.toString();
            }
            Object result;
            try {
                result = scanMethod.invoke(instance, arg);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                out.error = "scan threw " + TestSupport.stackTrace(cause);
                return out;
            } catch (Throwable t) {
                out.error = "scan invocation failed: " + TestSupport.stackTrace(t);
                return out;
            }
            out.ok = true;
            out.rawSummary = TestSupport.truncate(String.valueOf(result), 500);
            if (result == null) {
                return out;
            }
            Object refs = readMember(result, "legacyRefs", "getLegacyRefs", "legacyRefCount", "getLegacyRefCount",
                    "legacyReferences", "getLegacyReferences", "legacyReferenceCount", "getLegacyReferenceCount",
                    "refs", "getRefs", "references", "getReferences");
            Integer refCount = asCount(refs);
            if (refCount != null) {
                out.legacyRefs = refCount;
            }
            Object classCount = readMember(result, "classes", "getClasses", "classCount", "getClassCount",
                    "classesScanned", "getClassesScanned", "totalClasses", "getTotalClasses");
            Integer clsCount = asCount(classCount);
            if (clsCount != null) {
                out.classes = clsCount;
            }
            Object issueObj = readMember(result, "issues", "getIssues", "problems", "getProblems", "findings", "getFindings");
            Integer issueCount = asCount(issueObj);
            if (issueCount != null) {
                out.issues = issueCount;
                out.findings = issueCount;
            }
            // ScanReport shape: public final References references with nmsLegacyOrMissing, nmsUnverified,
            // craftBukkitVersioned, nmsTarget, reflectionHints, versionCheckHints (all lists).
            Object refsObj = readMember(result, "references", "getReferences");
            if (refsObj != null && refsObj != NOT_FOUND) {
                out.nmsLegacyOrMissing = asCount(readMember(refsObj, "nmsLegacyOrMissing", "getNmsLegacyOrMissing"));
                out.nmsUnverified = asCount(readMember(refsObj, "nmsUnverified", "getNmsUnverified"));
                out.craftBukkitVersioned = asCount(readMember(refsObj, "craftBukkitVersioned", "getCraftBukkitVersioned"));
                out.nmsTarget = asCount(readMember(refsObj, "nmsTarget", "getNmsTarget"));
                out.reflectionHints = asCount(readMember(refsObj, "reflectionHints", "getReflectionHints"));
                out.versionCheckHints = asCount(readMember(refsObj, "versionCheckHints", "getVersionCheckHints"));
                if (out.nmsLegacyOrMissing != null || out.nmsUnverified != null || out.craftBukkitVersioned != null) {
                    int legacy = nz(out.nmsLegacyOrMissing) + nz(out.nmsUnverified) + nz(out.craftBukkitVersioned);
                    int withReflection = legacy + nz(out.reflectionHints);
                    out.legacyRefs = withReflection;
                    out.legacyRefsSource = "ViaScanner: nmsLegacyOrMissing(" + nz(out.nmsLegacyOrMissing)
                            + ") + nmsUnverified(" + nz(out.nmsUnverified) + ") + craftBukkitVersioned("
                            + nz(out.craftBukkitVersioned) + ") + reflectionHints(" + nz(out.reflectionHints) + ")";
                }
            }
            Object legacyGeneric = readMember(result, "legacyRefs", "getLegacyRefs", "legacyRefCount", "getLegacyRefCount");
            Integer genericCount = asCount(legacyGeneric);
            if (genericCount != null) {
                out.legacyRefs = genericCount;
                out.legacyRefsSource = "ViaScanner";
            }
            Object compat = readMember(result, "compatibilityStatus", "getCompatibilityStatus");
            if (compat != null && compat != NOT_FOUND) {
                out.compatibilityStatus = String.valueOf(compat);
            }
            Object complete = readMember(result, "complete", "getComplete");
            if (complete instanceof Boolean b) {
                out.complete = b;
            }
            Object scanned = readMember(result, "scanned", "getScanned");
            if (scanned instanceof Boolean b) {
                out.scanned = b;
            }
            return out;
        }
    }

    private static int nz(Integer value) {
        return value == null ? 0 : value;
    }

    // ------------------------------------------------------------------
    // Reflection utilities
    // ------------------------------------------------------------------

    private static Method findStaticNoArg(Class<?> cls, String name) {
        try {
            Method m = cls.getMethod(name);
            if (Modifier.isStatic(m.getModifiers())) {
                return m;
            }
        } catch (NoSuchMethodException ignored) {
            // fall through
        }
        return null;
    }

    /**
     * Looks up a public no-arg method first (in order), then a public field (in order). Returns
     * {@link #NOT_FOUND} when none exists or when an accessor throws.
     */
    static Object readMember(Object target, String... methodOrFieldNames) {
        Class<?> cls = target.getClass();
        for (String name : methodOrFieldNames) {
            try {
                Method m = cls.getMethod(name);
                if (m.getParameterCount() == 0) {
                    return m.invoke(target);
                }
            } catch (NoSuchMethodException ignored) {
                // try next
            } catch (Throwable t) {
                // Accessor exists but failed; let caller fall back to trying further names.
            }
        }
        for (String name : methodOrFieldNames) {
            try {
                Field f = cls.getField(name);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                // try next
            } catch (Throwable t) {
                // ignore
            }
        }
        return NOT_FOUND;
    }

    private static Integer asCount(Object value) {
        if (value == null || value == NOT_FOUND) {
            return null;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value instanceof Collection<?> c) {
            return c.size();
        }
        if (value.getClass().isArray()) {
            return Array.getLength(value);
        }
        return null;
    }

    private static List<String> stringifyAll(Object value, int max) {
        List<String> out = new ArrayList<>();
        if (value == null || value == NOT_FOUND) {
            return out;
        }
        Iterable<?> items;
        if (value instanceof Iterable<?> it) {
            items = it;
        } else if (value.getClass().isArray()) {
            List<Object> tmp = new ArrayList<>();
            int len = Array.getLength(value);
            for (int i = 0; i < len; i++) {
                tmp.add(Array.get(value, i));
            }
            items = tmp;
        } else {
            out.add(String.valueOf(value));
            return out;
        }
        for (Object item : items) {
            if (out.size() >= max) {
                break;
            }
            if (item == null) {
                out.add("null");
                continue;
            }
            Object message = readMember(item, "message", "getMessage", "description", "getDescription",
                    "detail", "getDetail");
            if (message != NOT_FOUND && message != null) {
                out.add(String.valueOf(message));
            } else {
                out.add(String.valueOf(item));
            }
        }
        return out;
    }

    private static String describeThrowable(Throwable t) {
        Throwable cause = t instanceof InvocationTargetException && t.getCause() != null ? t.getCause() : t;
        return TestSupport.stackTrace(cause);
    }
}
