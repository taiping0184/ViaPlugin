package viaplugin.scan;

import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.signature.SignatureReader;
import org.objectweb.asm.signature.SignatureVisitor;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LocalVariableAnnotationNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.MultiANewArrayInsnNode;
import org.objectweb.asm.tree.RecordComponentNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Inspects one class file with ASM tree API and extracts type references, string
 * constants, reflection/version hints, and statically known class-loading targets.
 * Never loads or executes the inspected class. Malformed input causes a runtime
 * exception which the caller records as a finding.
 */
final class ClassInspector {
    private static final int MAX_TYPE_REFS = 30_000;
    private static final int MAX_STRINGS = 3_000;
    private static final int MAX_HINTS = 1_000;
    private static final int MAX_VERSION_HINTS = 200;
    private static final int MAX_ANALYZE_INSTRUCTIONS = 50_000;

    private static final Set<String> CLASS_MEMBER_REFLECTION = Set.of(
            "getMethod", "getDeclaredMethod", "getField", "getDeclaredField",
            "getConstructor", "getDeclaredConstructor", "getMethods", "getDeclaredMethods",
            "getFields", "getDeclaredFields", "getConstructors", "getDeclaredConstructors",
            "getDeclaredClasses");

    private ClassInspector() {
    }

    /** Result of inspecting one class. */
    static final class Facts {
        String internalName = "";
        final Set<String> typeRefs = new LinkedHashSet<>();
        final List<String> strings = new ArrayList<>();
        final List<HintUsage> reflectionHints = new ArrayList<>();
        final List<HintUsage> versionHints = new ArrayList<>();
        final List<ClassLoadSite> classLoadSites = new ArrayList<>();
    }

    /** A located reflection/internal-access hint. */
    record HintUsage(String kind, String target, String member, String evidence) {
    }

    /** A located Class.forName / ClassLoader.loadClass call; {@code constantTarget} is null if dynamic. */
    record ClassLoadSite(String call, String constantTarget, String member, String evidence) {
    }

    static Facts inspect(byte[] bytes) {
        ClassReaderFacade reader = new ClassReaderFacade(bytes);
        return reader.inspect();
    }

    /** Small wrapper so ASM exceptions from malformed classes surface uniformly. */
    private static final class ClassReaderFacade {
        private final byte[] bytes;

        ClassReaderFacade(byte[] bytes) {
            this.bytes = bytes;
        }

        Facts inspect() {
            ClassNode cn = new ClassNode(Opcodes.ASM9);
            new org.objectweb.asm.ClassReader(bytes).accept(cn, org.objectweb.asm.ClassReader.SKIP_FRAMES);
            if (cn.name == null || cn.name.isEmpty()) {
                throw new IllegalArgumentException("class file has no name");
            }
            Facts f = new Facts();
            f.internalName = cn.name;
            String classLoc = cn.name.replace('/', '.');

            addInternalName(f, cn.superName, classLoc);
            if (cn.interfaces != null) {
                for (String itf : cn.interfaces) {
                    addInternalName(f, itf, classLoc);
                }
            }
            addSignature(f, cn.signature, classLoc, SignatureKind.CLASS);
            addInternalName(f, cn.outerClass, classLoc);
            addInternalName(f, cn.nestHostClass, classLoc);
            if (cn.nestMembers != null) {
                for (String n : cn.nestMembers) {
                    addInternalName(f, n, classLoc);
                }
            }
            if (cn.permittedSubclasses != null) {
                for (String n : cn.permittedSubclasses) {
                    addInternalName(f, n, classLoc);
                }
            }
            if (cn.innerClasses != null) {
                for (var inner : cn.innerClasses) {
                    addInternalName(f, inner.name, classLoc);
                }
            }
            addAnnotations(f, cn.visibleAnnotations, classLoc);
            addAnnotations(f, cn.invisibleAnnotations, classLoc);
            addAnnotations(f, cn.visibleTypeAnnotations, classLoc);
            addAnnotations(f, cn.invisibleTypeAnnotations, classLoc);

            if (cn.recordComponents != null) {
                for (RecordComponentNode rc : cn.recordComponents) {
                    String loc = classLoc + "#" + rc.name;
                    addDescriptor(f, rc.descriptor, loc);
                    addSignature(f, rc.signature, loc, SignatureKind.FIELD);
                    addAnnotations(f, rc.visibleAnnotations, loc);
                    addAnnotations(f, rc.invisibleAnnotations, loc);
                    addAnnotations(f, rc.visibleTypeAnnotations, loc);
                    addAnnotations(f, rc.invisibleTypeAnnotations, loc);
                }
            }
            if (cn.fields != null) {
                for (FieldNode fn : cn.fields) {
                    String loc = classLoc + "#" + fn.name;
                    addDescriptor(f, fn.desc, loc);
                    addSignature(f, fn.signature, loc, SignatureKind.FIELD);
                    if (fn.value instanceof String s) {
                        addString(f, s, loc);
                    }
                    addAnnotations(f, fn.visibleAnnotations, loc);
                    addAnnotations(f, fn.invisibleAnnotations, loc);
                    addAnnotations(f, fn.visibleTypeAnnotations, loc);
                    addAnnotations(f, fn.invisibleTypeAnnotations, loc);
                }
            }
            if (cn.methods != null) {
                for (MethodNode mn : cn.methods) {
                    inspectMethod(f, cn, mn, classLoc);
                }
            }
            return f;
        }

        private void inspectMethod(Facts f, ClassNode cn, MethodNode mn, String classLoc) {
            String loc = classLoc + "#" + mn.name + mn.desc;
            addDescriptor(f, mn.desc, loc);
            addSignature(f, mn.signature, loc, SignatureKind.METHOD);
            if (mn.exceptions != null) {
                for (String ex : mn.exceptions) {
                    addInternalName(f, ex, loc);
                }
            }
            addAnnotations(f, mn.visibleAnnotations, loc);
            addAnnotations(f, mn.invisibleAnnotations, loc);
            addAnnotations(f, mn.visibleTypeAnnotations, loc);
            addAnnotations(f, mn.invisibleTypeAnnotations, loc);
            addParameterAnnotations(f, mn.visibleParameterAnnotations, loc);
            addParameterAnnotations(f, mn.invisibleParameterAnnotations, loc);
            if (mn.annotationDefault != null) {
                addAnnotationValue(f, mn.annotationDefault, loc);
            }
            if (mn.visibleLocalVariableAnnotations != null) {
                for (LocalVariableAnnotationNode a : mn.visibleLocalVariableAnnotations) {
                    addAnnotation(f, a, loc);
                }
            }
            if (mn.invisibleLocalVariableAnnotations != null) {
                for (LocalVariableAnnotationNode a : mn.invisibleLocalVariableAnnotations) {
                    addAnnotation(f, a, loc);
                }
            }
            if (mn.tryCatchBlocks != null) {
                for (TryCatchBlockNode t : mn.tryCatchBlocks) {
                    addInternalName(f, t.type, loc);
                    addAnnotations(f, t.visibleTypeAnnotations, loc);
                    addAnnotations(f, t.invisibleTypeAnnotations, loc);
                }
            }
            if (mn.instructions == null || mn.instructions.size() == 0) {
                return;
            }
            Frame<SourceValue>[] frames = null;
            if (mn.instructions.size() <= MAX_ANALYZE_INSTRUCTIONS) {
                try {
                    frames = new Analyzer<>(new SourceInterpreter()).analyze(cn.name, mn);
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError && !(t instanceof StackOverflowError)) {
                        throw (VirtualMachineError) t;
                    }
                    frames = null;
                }
            }
            for (int i = 0; i < mn.instructions.size(); i++) {
                AbstractInsnNode insn = mn.instructions.get(i);
                Frame<SourceValue> frame = frames != null && i < frames.length ? frames[i] : null;
                inspectInstruction(f, mn, insn, loc, frame);
            }
        }

        private void inspectInstruction(Facts f, MethodNode mn, AbstractInsnNode insn, String loc,
                                        Frame<SourceValue> frame) {
            if (insn instanceof TypeInsnNode tin) {
                addInternalName(f, tin.desc, loc);
            } else if (insn instanceof FieldInsnNode fin) {
                addInternalName(f, fin.owner, loc);
                addDescriptor(f, fin.desc, loc);
                String ownerDotted = dotted(fin.owner);
                if (ownerDotted.contains("CraftMagicNumbers")) {
                    addHint(f.reflectionHints, new HintUsage("craftmagicnumbers", ownerDotted + "#" + fin.name,
                            mn.name + mn.desc, "field access " + ownerDotted + "." + fin.name));
                }
                if (ownerDotted.startsWith("sun.misc.Unsafe") || ownerDotted.startsWith("jdk.internal.misc.Unsafe")) {
                    addHint(f.reflectionHints, new HintUsage("unsafe", ownerDotted + "#" + fin.name,
                            mn.name + mn.desc, "field access " + ownerDotted + "." + fin.name));
                }
            } else if (insn instanceof MethodInsnNode min) {
                addInternalName(f, min.owner, loc);
                addDescriptor(f, min.desc, loc);
                inspectMethodCall(f, mn, min, loc, frame);
            } else if (insn instanceof InvokeDynamicInsnNode indy) {
                addDescriptor(f, indy.desc, loc);
                addConstant(f, indy.bsm, loc);
                if (indy.bsmArgs != null) {
                    for (Object arg : indy.bsmArgs) {
                        addConstant(f, arg, loc);
                    }
                }
            } else if (insn instanceof LdcInsnNode ldc) {
                addConstant(f, ldc.cst, loc);
            } else if (insn instanceof MultiANewArrayInsnNode man) {
                addDescriptor(f, man.desc, loc);
            }
        }

        private void inspectMethodCall(Facts f, MethodNode mn, MethodInsnNode min, String loc,
                                       Frame<SourceValue> frame) {
            String owner = min.owner;
            String name = min.name;
            String desc = min.desc;
            String ownerDotted = dotted(owner);
            String member = mn.name + mn.desc;

            if ("java/lang/Class".equals(owner) && "forName".equals(name)
                    && desc.startsWith("(Ljava/lang/String;")) {
                String arg = constantArg(frame, min, 0);
                String call = "Class.forName";
                // Class-name loads are classified by the scanner (ViaReflection remap / dynamic risk),
                // not as member-reflection hints.
                addClassLoad(f, call, arg, member);
                return;
            }
            if ("loadClass".equals(name) && desc.startsWith("(Ljava/lang/String;")
                    && (owner.contains("ClassLoader") || owner.endsWith("ClassLoader"))) {
                String arg = constantArg(frame, min, 0);
                String call = "ClassLoader.loadClass";
                addClassLoad(f, call, arg, member);
                return;
            }
            if ("org/bukkit/Bukkit".equals(owner) && "getUnsafe".equals(name)) {
                addHint(f.reflectionHints, new HintUsage("bukkit-unsafe", "org.bukkit.Bukkit.getUnsafe", member,
                        "call to Bukkit.getUnsafe()"));
                return;
            }
            if (ownerDotted.contains("CraftMagicNumbers")) {
                addHint(f.reflectionHints, new HintUsage("craftmagicnumbers", ownerDotted + "#" + name, member,
                        "call to " + ownerDotted + "." + name));
                return;
            }
            if (owner.startsWith("sun/misc/Unsafe") || owner.startsWith("jdk/internal/misc/Unsafe")) {
                addHint(f.reflectionHints, new HintUsage("unsafe", ownerDotted + "#" + name, member,
                        "call to " + ownerDotted + "." + name));
                return;
            }
            if ("java/lang/invoke/MethodHandles".equals(owner) || owner.startsWith("java/lang/invoke/MethodHandles$")) {
                addHint(f.reflectionHints, new HintUsage("methodhandles", ownerDotted + "#" + name, member,
                        renderCall(ownerDotted + "." + name, null, frame, min)));
                return;
            }
            if ("java/lang/Class".equals(owner) && CLASS_MEMBER_REFLECTION.contains(name)) {
                addHint(f.reflectionHints, new HintUsage("reflection-member", "java.lang.Class#" + name, member,
                        renderCall("java.lang.Class." + name, null, frame, min)));
                return;
            }
            if (("java/lang/reflect/Method".equals(owner) || "java/lang/reflect/Field".equals(owner)
                    || "java/lang/reflect/Constructor".equals(owner))
                    && ("invoke".equals(name) || "get".equals(name) || "set".equals(name) || "newInstance".equals(name))) {
                addHint(f.reflectionHints, new HintUsage("reflection-member", ownerDotted + "#" + name, member,
                        renderCall(ownerDotted + "." + name, null, frame, min)));
                return;
            }
            if (isVersionMethod(owner, name)) {
                addHint(f.versionHints, new HintUsage("version-method", ownerDotted + "#" + name, member,
                        "call to " + ownerDotted + "." + name + "()"));
            }
        }

        private void addClassLoad(Facts f, String call, String arg, String member) {
            if (f.classLoadSites.size() < MAX_HINTS) {
                f.classLoadSites.add(new ClassLoadSite(call, arg, member, call + "(" + (arg == null ? "<dynamic>" : "\"" + arg + "\"") + ")"));
            }
        }

        private boolean isVersionMethod(String owner, String name) {
            if (!("getBukkitVersion".equals(name) || "getVersion".equals(name) || "getMinecraftVersion".equals(name))) {
                return false;
            }
            return "org/bukkit/Bukkit".equals(owner) || "org/bukkit/Server".equals(owner)
                    || owner.startsWith("org/bukkit/craftbukkit/");
        }

        private String renderCall(String call, String forcedFirstArg, Frame<SourceValue> frame, MethodInsnNode min) {
            StringBuilder sb = new StringBuilder(call).append('(');
            int argCount = Type.getArgumentTypes(min.desc).length;
            int shown = 0;
            for (int i = 0; i < argCount && shown < 4; i++) {
                String c = i == 0 && forcedFirstArg != null ? forcedFirstArg : constantArg(frame, min, i);
                if (i > 0) {
                    sb.append(", ");
                }
                if (c != null) {
                    sb.append('"').append(LegacyNames.truncate(c, 90)).append('"');
                } else if (forcedFirstArg == null && i == 0) {
                    sb.append("<dynamic>");
                }
                shown++;
            }
            if (argCount > 4) {
                sb.append(", ...");
            }
            sb.append(')');
            return sb.toString();
        }

        private String constantArg(Frame<SourceValue> frame, MethodInsnNode insn, int argIndex) {
            if (frame == null) {
                return null;
            }
            int argCount = Type.getArgumentTypes(insn.desc).length;
            if (argIndex < 0 || argIndex >= argCount) {
                return null;
            }
            int stackIndex = frame.getStackSize() - argCount + argIndex;
            if (stackIndex < 0 || stackIndex >= frame.getStackSize()) {
                return null;
            }
            SourceValue sv = frame.getStack(stackIndex);
            if (sv == null || sv.insns == null) {
                return null;
            }
            String value = null;
            for (AbstractInsnNode src : sv.insns) {
                if (!(src instanceof LdcInsnNode ldc) || !(ldc.cst instanceof String s)) {
                    return null;
                }
                if (value == null) {
                    value = s;
                } else if (!value.equals(s)) {
                    return null;
                }
            }
            return value;
        }

        // ---- reference/hint collection helpers ----

        private static String dotted(String internalName) {
            return internalName == null ? "" : internalName.replace('/', '.');
        }

        private static void addInternalName(Facts f, String name, String loc) {
            if (name == null || name.isEmpty()) {
                return;
            }
            String n = name;
            if (n.startsWith("[")) {
                addDescriptor(f, n, loc);
                return;
            }
            if (n.startsWith("L") && n.endsWith(";")) {
                n = n.substring(1, n.length() - 1);
            }
            if (n.isEmpty() || n.equals(f.internalName)) {
                return;
            }
            if (f.typeRefs.size() < MAX_TYPE_REFS) {
                f.typeRefs.add(n);
            }
        }

        private static void addType(Facts f, Type type, String loc) {
            if (type == null) {
                return;
            }
            switch (type.getSort()) {
                case Type.OBJECT -> addInternalName(f, type.getInternalName(), loc);
                case Type.ARRAY -> addType(f, type.getElementType(), loc);
                case Type.METHOD -> {
                    addType(f, type.getReturnType(), loc);
                    for (Type arg : type.getArgumentTypes()) {
                        addType(f, arg, loc);
                    }
                }
                default -> {
                    // primitives carry no class references
                }
            }
        }

        private static void addDescriptor(Facts f, String desc, String loc) {
            if (desc == null || desc.isEmpty()) {
                return;
            }
            try {
                if (desc.charAt(0) == '(') {
                    addType(f, Type.getMethodType(desc), loc);
                } else {
                    addType(f, Type.getType(desc), loc);
                }
            } catch (RuntimeException ignored) {
                // Invalid descriptors are left to ASM/verification concerns, never crash the scan here.
            }
        }

        private static void addConstant(Facts f, Object cst, String loc) {
            if (cst == null) {
                return;
            }
            if (cst instanceof Type t) {
                addType(f, t, loc);
            } else if (cst instanceof Handle h) {
                addInternalName(f, h.getOwner(), loc);
                addDescriptor(f, h.getDesc(), loc);
            } else if (cst instanceof ConstantDynamic cd) {
                addDescriptor(f, cd.getDescriptor(), loc);
                addConstant(f, cd.getBootstrapMethod(), loc);
                for (int i = 0; i < cd.getBootstrapMethodArgumentCount(); i++) {
                    addConstant(f, cd.getBootstrapMethodArgument(i), loc);
                }
            } else if (cst instanceof String s) {
                addString(f, s, loc);
            }
        }

        private static void addString(Facts f, String s, String loc) {
            if (s == null) {
                return;
            }
            if (s.length() <= 300 && f.strings.size() < MAX_STRINGS) {
                f.strings.add(s);
            }
            if (f.versionHints.size() < MAX_VERSION_HINTS && VersionHints.isVersionLike(s)) {
                addHint(f.versionHints, new HintUsage("version-string", s, loc, "string constant \"" + s + "\""));
            }
        }

        private static void addHint(List<HintUsage> list, HintUsage hint) {
            if (list.size() >= MAX_HINTS) {
                return;
            }
            for (HintUsage existing : list) {
                if (existing.kind().equals(hint.kind()) && existing.target().equals(hint.target())
                        && existing.member().equals(hint.member())) {
                    return;
                }
            }
            list.add(hint);
        }

        private enum SignatureKind {CLASS, METHOD, FIELD}

        private static void addSignature(Facts f, String signature, String loc, SignatureKind kind) {
            if (signature == null || signature.isEmpty()) {
                return;
            }
            try {
                SignatureReader reader = new SignatureReader(signature);
                SignatureVisitor visitor = new SignatureVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitClassType(String name) {
                        addInternalName(f, name, loc);
                    }
                };
                switch (kind) {
                    case FIELD -> reader.acceptType(visitor);
                    case CLASS, METHOD -> reader.accept(visitor);
                }
            } catch (RuntimeException ignored) {
                // Malformed generic signatures do not invalidate the class scan.
            }
        }

        private static void addAnnotations(Facts f, List<? extends AnnotationNode> annotations, String loc) {
            if (annotations == null) {
                return;
            }
            for (AnnotationNode an : annotations) {
                addAnnotation(f, an, loc);
            }
        }

        private static void addParameterAnnotations(Facts f, List<AnnotationNode>[] parameterAnnotations, String loc) {
            if (parameterAnnotations == null) {
                return;
            }
            for (List<AnnotationNode> list : parameterAnnotations) {
                addAnnotations(f, list, loc);
            }
        }

        private static void addAnnotation(Facts f, AnnotationNode an, String loc) {
            if (an == null) {
                return;
            }
            addDescriptor(f, an.desc, loc);
            if (an.values != null) {
                for (int i = 1; i < an.values.size(); i += 2) {
                    addAnnotationValue(f, an.values.get(i), loc);
                }
            }
        }

        private static void addAnnotationValue(Facts f, Object value, String loc) {
            if (value == null) {
                return;
            }
            if (value instanceof String s) {
                addString(f, s, loc);
            } else if (value instanceof Type t) {
                addType(f, t, loc);
            } else if (value instanceof AnnotationNode an) {
                addAnnotation(f, an, loc);
            } else if (value instanceof List<?> list) {
                for (Object item : list) {
                    addAnnotationValue(f, item, loc);
                }
            } else if (value instanceof String[] arr) {
                if (arr.length == 2) {
                    addDescriptor(f, arr[0], loc);
                } else {
                    for (String s : arr) {
                        addString(f, s, loc);
                    }
                }
            } else if (value instanceof Object[] arr) {
                for (Object item : arr) {
                    addAnnotationValue(f, item, loc);
                }
            }
        }
    }
}
