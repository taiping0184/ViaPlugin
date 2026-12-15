package viaplugin.mapping;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.objectweb.asm.Type;

/**
 * Reflective member index for JDK classes reached while walking the target hierarchy.
 *
 * <p>The target index is generated from Paper 26.1.2 jars and deliberately does not embed JDK
 * classes. When the target hierarchy walk reaches a class in {@code java/}, {@code javax/},
 * {@code jdk/}, {@code sun/} or {@code com/sun/}, member existence is answered against the running
 * JDK (Java 25) instead. Results are cached per class.</p>
 */
final class JdkIndex {
    enum Kind {
        METHOD, CONSTRUCTOR, FIELD
    }

    private static final class Info {
        final Set<String> methods = new HashSet<>();
        final Set<String> constructors = new HashSet<>();
        final Set<String> fields = new HashSet<>();
    }

    private static final ConcurrentHashMap<String, Optional<Info>> CACHE = new ConcurrentHashMap<>();

    private JdkIndex() {
    }

    static boolean isJdkClassName(String internalName) {
        return internalName.startsWith("java/") || internalName.startsWith("javax/")
                || internalName.startsWith("jdk/") || internalName.startsWith("sun/")
                || internalName.startsWith("com/sun/");
    }

    static boolean hasMember(String internalName, String name, String desc, Kind kind) {
        Optional<Info> info = CACHE.computeIfAbsent(internalName, JdkIndex::load);
        if (info.isEmpty()) {
            return false;
        }
        String key = MappingData.memberKey(name, desc);
        Info i = info.get();
        return switch (kind) {
            case METHOD -> i.methods.contains(key);
            case CONSTRUCTOR -> i.constructors.contains(key);
            case FIELD -> i.fields.contains(key);
        };
    }

    private static Optional<Info> load(String internalName) {
        Class<?> cls;
        try {
            cls = Class.forName(internalName.replace('/', '.'), false, ClassLoader.getPlatformClassLoader());
        } catch (Throwable first) {
            try {
                cls = Class.forName(internalName.replace('/', '.'), false, JdkIndex.class.getClassLoader());
            } catch (Throwable second) {
                return Optional.empty();
            }
        }
        Info info = new Info();
        collect(cls, info, new HashSet<>());
        return Optional.of(info);
    }

    private static void collect(Class<?> cls, Info info, Set<Class<?>> seen) {
        if (cls == null || !seen.add(cls)) {
            return;
        }
        try {
            for (Method m : cls.getDeclaredMethods()) {
                try {
                    info.methods.add(MappingData.memberKey(m.getName(), Type.getMethodDescriptor(m)));
                } catch (Throwable ignored) {
                    // ignore individual unrepresentable methods
                }
            }
            for (Constructor<?> c : cls.getDeclaredConstructors()) {
                try {
                    info.constructors.add(MappingData.memberKey("<init>", Type.getConstructorDescriptor(c)));
                } catch (Throwable ignored) {
                    // ignore
                }
            }
            for (Field f : cls.getDeclaredFields()) {
                try {
                    info.fields.add(MappingData.memberKey(f.getName(), Type.getDescriptor(f.getType())));
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        } catch (Throwable ignored) {
            // partial info is still useful; keep walking supertypes
        }
        try {
            collect(cls.getSuperclass(), info, seen);
        } catch (Throwable ignored) {
            // ignore
        }
        try {
            for (Class<?> iface : cls.getInterfaces()) {
                collect(iface, info, seen);
            }
        } catch (Throwable ignored) {
            // ignore
        }
    }
}
