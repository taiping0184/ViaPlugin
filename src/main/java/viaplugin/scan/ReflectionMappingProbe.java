package viaplugin.scan;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Optional;

/**
 * Default {@link MappingProbe} that reaches {@code viaplugin.mapping.MappingEngine} via
 * reflection. The engine is loaded lazily and only once; any failure (class missing,
 * resources missing, invocation error) degrades to {@code NOT_AVAILABLE} with a reason
 * instead of breaking the scan.
 */
public final class ReflectionMappingProbe implements MappingProbe {
    private static final String ENGINE_CLASS = "viaplugin.mapping.MappingEngine";
    private static final int MAX_DETAIL_CHARS = 300;

    private volatile boolean initialized;
    private volatile Object engine;
    private volatile Method remapClassMethod;
    private volatile Method mapClassNameMethod;
    private volatile String unavailableReason;

    private synchronized void ensureInitialized() {
        if (initialized) {
            return;
        }
        try {
            Class<?> engineClass = Class.forName(ENGINE_CLASS);
            Method loadBundled = engineClass.getMethod("loadBundled");
            Object loaded = loadBundled.invoke(null);
            if (loaded == null) {
                unavailableReason = "MappingEngine.loadBundled() returned null";
            } else {
                Method remap = engineClass.getMethod("remapClass", byte[].class);
                engine = loaded;
                remapClassMethod = remap;
                try {
                    mapClassNameMethod = engineClass.getMethod("mapClassName", String.class);
                } catch (NoSuchMethodException ignored) {
                    mapClassNameMethod = null;
                }
            }
        } catch (ClassNotFoundException e) {
            unavailableReason = "mapping engine class not present";
        } catch (NoSuchMethodException e) {
            unavailableReason = "mapping engine API mismatch: " + e.getMessage();
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            unavailableReason = "mapping engine failed to load: " + cause.getClass().getSimpleName()
                    + (cause.getMessage() == null ? "" : ": " + cause.getMessage());
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError && !(t instanceof StackOverflowError)) {
                throw (VirtualMachineError) t;
            }
            unavailableReason = "mapping engine unavailable: " + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage());
        } finally {
            initialized = true;
        }
    }

    @Override
    public MappingProbeResult probeClass(byte[] classBytes) {
        ensureInitialized();
        Object eng = engine;
        Method remap = remapClassMethod;
        if (eng == null || remap == null) {
            return MappingProbeResult.notAvailable(unavailableReason == null ? "mapping engine unavailable" : unavailableReason);
        }
        try {
            Object result = remap.invoke(eng, (Object) classBytes);
            if (result == null) {
                return MappingProbeResult.unsupported("MappingEngine.remapClass returned null");
            }
            String statusName = String.valueOf(invokeNoArg(result, "status"));
            String detail = describeResult(result);
            return switch (statusName) {
                case "TRANSFORMED" -> MappingProbeResult.transformed(detail);
                case "UNCHANGED" -> MappingProbeResult.unchanged(detail);
                case "UNSUPPORTED" -> MappingProbeResult.unsupported(detail);
                default -> MappingProbeResult.unsupported("unknown RemapResult status: " + statusName);
            };
        } catch (Throwable t) {
            Throwable cause = t instanceof InvocationTargetException && t.getCause() != null ? t.getCause() : t;
            if (cause instanceof VirtualMachineError && !(cause instanceof StackOverflowError)) {
                throw (VirtualMachineError) cause;
            }
            return MappingProbeResult.unsupported("mapping probe error: " + cause.getClass().getSimpleName()
                    + (cause.getMessage() == null ? "" : ": " + cause.getMessage()));
        }
    }

    @Override
    public boolean supportsClassNameMapping() {
        ensureInitialized();
        return engine != null && mapClassNameMethod != null;
    }

    @Override
    public Optional<String> mapClassName(String internalName) {
        ensureInitialized();
        Object eng = engine;
        Method mapper = mapClassNameMethod;
        if (eng == null || mapper == null || internalName == null) {
            return Optional.empty();
        }
        try {
            Object result = mapper.invoke(eng, internalName);
            if (result instanceof Optional<?> opt) {
                return opt.map(String::valueOf);
            }
            return result == null ? Optional.empty() : Optional.of(String.valueOf(result));
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError && !(t instanceof StackOverflowError)) {
                throw (VirtualMachineError) t;
            }
            return Optional.empty();
        }
    }

    /** Human-readable availability status for the scan report. */
    public String describe() {
        ensureInitialized();
        if (engine != null) {
            return "available" + (mapClassNameMethod != null ? " (with class-name mapping)" : "");
        }
        return "unavailable (" + (unavailableReason == null ? "unknown reason" : unavailableReason) + ")";
    }

    private static Object invokeNoArg(Object target, String methodName) throws Exception {
        try {
            Method m = target.getClass().getMethod(methodName);
            return m.invoke(target);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    private static String describeResult(Object result) {
        StringBuilder sb = new StringBuilder("status=");
        try {
            sb.append(invokeNoArg(result, "status"));
            Object issues = invokeNoArg(result, "issues");
            if (issues instanceof Collection<?> c) {
                sb.append("; issues=").append(c.size());
                int shown = 0;
                for (Object item : c) {
                    if (shown++ >= 3) {
                        sb.append("; ...");
                        break;
                    }
                    sb.append("; ").append(String.valueOf(item));
                }
            }
            Object changes = invokeNoArg(result, "changes");
            if (changes instanceof Collection<?> c) {
                sb.append("; changes=").append(c.size());
                int shown = 0;
                for (Object item : c) {
                    if (shown++ >= 3) {
                        sb.append("; ...");
                        break;
                    }
                    sb.append("; ").append(String.valueOf(item));
                }
            }
        } catch (Exception ignored) {
            // Detail is best-effort only; the status above is what matters.
        }
        String s = sb.toString();
        return s.length() <= MAX_DETAIL_CHARS ? s : s.substring(0, MAX_DETAIL_CHARS) + "...";
    }
}
