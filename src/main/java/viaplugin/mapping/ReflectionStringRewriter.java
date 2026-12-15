package viaplugin.mapping;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.tree.*;

import static org.objectweb.asm.Opcodes.*;
import static viaplugin.mapping.ReflectionCall.Kind;

/** Examines the original instructions before ClassRemapper erases Spigot owners and descriptors. */
final class ReflectionStringRewriter extends ClassVisitor {
    private final MappingResolver resolver;
    private final RemapContext context;

    ReflectionStringRewriter(ClassVisitor downstream, MappingResolver resolver, RemapContext context) {
        super(ASM9, downstream);
        this.resolver = resolver;
        this.context = context;
    }

    @Override
    public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] exceptions) {
        MethodVisitor downstream = super.visitMethod(access, name, desc, signature, exceptions);
        return new MethodNode(ASM9, access, name, desc, signature, exceptions) {
            @Override
            public void visitEnd() {
                rewrite(this);
                accept(downstream);
            }
        };
    }

    private void rewrite(MethodNode method) {
        Set<LabelNode> entries = new HashSet<>();
        for (TryCatchBlockNode block : method.tryCatchBlocks) entries.add(block.handler);
        for (AbstractInsnNode n : method.instructions) {
            if (n instanceof JumpInsnNode jump) entries.add(jump.label);
            if (n instanceof LookupSwitchInsnNode sw) {
                entries.add(sw.dflt);
                entries.addAll(sw.labels);
            }
            if (n instanceof TableSwitchInsnNode sw) {
                entries.add(sw.dflt);
                entries.addAll(sw.labels);
            }
        }
        for (AbstractInsnNode n : method.instructions) {
            if (!(n instanceof MethodInsnNode invoke)) continue;
            ReflectionCall call = ReflectionCall.parse(invoke, entries);
            if (call != null && (call.owner().startsWith("net/minecraft/")
                    || call.owner().startsWith("org/bukkit/craftbukkit/"))) {
                rewriteMember(call);
            }
        }
        for (AbstractInsnNode n : method.instructions) {
            if (n instanceof LdcInsnNode ldc && ldc.cst instanceof String name && dotted(name)
                    && classLookup(ldc, entries)) {
                String owner = name.replace('.', '/');
                MappingResolver.ClassResolution cr = resolver.resolveClass(owner);
                if (cr.issue != null && RemapIssue.AMBIGUOUS_MAPPING.equals(cr.issue.kind())) {
                    context.reflectionIssue(cr.issue);
                    continue;
                }
                String mapped = cr.legacyMapped ? cr.mapped : cr.issue != null
                        && RemapIssue.UNKNOWN_LEGACY_CLASS.equals(cr.issue.kind()) ? resolver.mapInnerFallback(owner) : null;
                if (mapped != null) {
                    ldc.cst = mapped.replace('/', '.');
                    context.reflectionChange(new RemapChange("REFLECTION_CLASS", owner, "", "", mapped, "", ""));
                }
            }
        }
    }

    private static boolean classLookup(LdcInsnNode name, Set<LabelNode> entries) {
        AbstractInsnNode use = name.getNext();
        while (use != null && use.getOpcode() < 0) {
            if (entries.contains(use)) return false;
            use = use.getNext();
        }
        if (!(use instanceof MethodInsnNode m) || !m.desc.equals("(Ljava/lang/String;)Ljava/lang/Class;")) return false;
        return (m.getOpcode() == INVOKESTATIC && m.owner.equals("java/lang/Class") && m.name.equals("forName"))
                || (m.getOpcode() == INVOKEVIRTUAL && m.owner.equals("java/lang/ClassLoader") && m.name.equals("loadClass"));
    }

    static boolean dotted(String name) {
        if (name.length() > 512 || !name.contains(".")) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c != '.' && !Character.isJavaIdentifierPart(c)) return false;
        }
        return true;
    }

    private void rewriteMember(ReflectionCall call) {
        String owner = call.owner();
        String name = (String) call.literal().cst;
        MappingResolver.ClassResolution cr = resolver.resolveClass(owner);
        if (cr.issue != null) {
            context.reflectionIssue(cr.issue);
            return;
        }

        boolean method = call.kind().method();
        Map<String, Integer> declarations = declarations(call, cr.mapped);
        List<MappingData.SourceMapping> sources = resolver.candidateSources(owner);
        MappingData.MemberTarget agreed = null;
        int matches = 0;
        String lookupPrefix = name + '\0' + call.descriptor();
        for (MappingData.SourceMapping source : sources) {
            MappingData.SourceClass sc = source.classes.get(owner);
            if (sc == null) continue;
            MappingData.MemberTarget found = null;
            for (var entry : sourceMembers(source, call, lookupPrefix)) {
                if (!entry.getKey().startsWith(lookupPrefix)) continue;
                String desc = entry.getKey().substring(name.length() + 1);
                if (call.kind().handle() && !desc.equals(call.descriptor())) continue;
                var candidate = entry.getValue();
                var mapped = resolver.remapDescriptor(desc);
                Integer flags = declarations.get(MappingData.memberKey(candidate.name(), candidate.desc()));
                if (found != null || !sc.mojang.equals(cr.mapped) || !mapped.ok()
                        || !candidate.desc().equals(mapped.mapped) || flags == null
                        || !allowed(call.kind(), candidate.access(), flags)) {
                    reject(call, "ambiguous, absent or incompatible declaration in " + source.version);
                    return;
                }
                found = candidate;
            }
            if (found == null) continue;
            if (agreed != null && (!found.name().equals(agreed.name()) || !found.desc().equals(agreed.desc()))) {
                reject(call, "different source generations resolve to different members");
                return;
            }
            agreed = found;
            matches++;
        }
        if (agreed == null) {
            // Unchanged names (including Object methods) need no string edit. Unknown
            // constant NMS lookups must not be silently counted as a successful remap.
            if (!hasIdentity(call, cr.mapped, name)) reject(call, "no verified declaration");
            return;
        }
        if (matches != sources.size() || hasIdentity(call, cr.mapped, name)) {
            reject(call, "source generation or existing target name is ambiguous");
            return;
        }
        // getMethod and getField lack a complete descriptor. Reject bridge/return-only
        // overloads and same-name fields even if one candidate happens to match.
        if (!call.kind().handle()) {
            String prefix = agreed.name() + '\0' + (method ? parameters(agreed.desc()) : "");
            if (declarations.keySet().stream().filter(k -> k.startsWith(prefix)).count() != 1) {
                reject(call, "non-unique reflective target");
                return;
            }
        }
        call.literal().cst = agreed.name();
        context.reflectionChange(new RemapChange(method ? "REFLECTION_METHOD" : "REFLECTION_FIELD",
                owner, name, call.descriptor(), cr.mapped, agreed.name(), agreed.desc()));
    }

    private static boolean declared(ReflectionCall call) {
        return call.kind() == Kind.DECLARED_METHOD || call.kind() == Kind.DECLARED_FIELD;
    }

    // Keep the receiver type and original JDK lookup. Refuse competing declarations, including
    // hidden fields and multiple inherited candidates. Declared lookups never visit ancestors.
    private static List<Map.Entry<String, MappingData.MemberTarget>> sourceMembers(
            MappingData.SourceMapping source, ReflectionCall call, String prefix) {
        var result = new java.util.ArrayList<Map.Entry<String, MappingData.MemberTarget>>();
        var work = new java.util.ArrayDeque<String>();
        var seen = new HashSet<String>();
        work.add(call.owner());
        while (!work.isEmpty()) {
            String owner = work.remove();
            if (!seen.add(owner)) continue;
            var sc = source.classes.get(owner);
            if (sc != null) {
                var entries = call.kind().method() ? sc.methods : sc.fields;
                for (var entry : entries.entrySet()) {
                    if (entry.getKey().startsWith(prefix)) result.add(entry);
                }
            }
            String[] parents = source.hierarchy.get(owner);
            if (!declared(call) && parents != null) for (String p : parents) {
                if (p != null && !p.isEmpty()) work.add(p);
            }
        }
        return result;
    }

    private Map<String, Integer> declarations(ReflectionCall call, String owner) {
        Map<String, Integer> members = new java.util.HashMap<>();
        var work = new java.util.ArrayDeque<String>();
        var seen = new HashSet<String>();
        work.add(owner);
        while (!work.isEmpty()) {
            String current = work.remove();
            if (!seen.add(current)) continue;
            var tc = resolver.target.classes.get(current);
            if (tc == null) continue;
            var entries = call.kind().method() ? tc.methods : tc.fields;
            entries.forEach((key, flags) -> members.merge(key, flags, (a, b) -> -1));
            if (!declared(call)) {
                if (tc.superName != null) work.add(tc.superName);
                java.util.Collections.addAll(work, tc.interfaces);
            }
        }
        return members;
    }

    private static String parameters(String descriptor) {
        return descriptor.substring(0, descriptor.indexOf(')') + 1);
    }

    private boolean hasIdentity(ReflectionCall call, String owner, String name) {
        String descriptor = call.descriptor();
        if (!descriptor.isEmpty()) {
            boolean partial = descriptor.endsWith(")");
            var mapped = resolver.remapDescriptor(partial ? descriptor + "V" : descriptor);
            if (!mapped.ok()) return false;
            descriptor = partial ? parameters(mapped.mapped) : mapped.mapped;
        }
        String prefix = name + '\0' + descriptor;
        var members = declarations(call, owner);
        for (var entry : members.entrySet()) {
            if (entry.getKey().startsWith(prefix) && allowed(call.kind(), entry.getValue(), entry.getValue())) return true;
        }
        if (call.kind() == Kind.METHOD) {
            for (var m : Object.class.getMethods()) {
                if (m.getName().equals(name) && org.objectweb.asm.Type.getMethodDescriptor(m).startsWith(descriptor)) return true;
            }
        }
        return false;
    }

    private static boolean allowed(Kind kind, int source, int target) {
        if (source < 0 || target < 0 || ((source ^ target) & ACC_STATIC) != 0) return false;
        if (kind == Kind.DECLARED_METHOD || kind == Kind.DECLARED_FIELD) return true;
        if ((source & target & ACC_PUBLIC) == 0) return false;
        if (!kind.handle()) return true;
        boolean isStatic = kind == Kind.STATIC || kind == Kind.STATIC_GETTER || kind == Kind.STATIC_SETTER || kind == Kind.STATIC_VAR;
        if (isStatic != ((target & ACC_STATIC) != 0)) return false;
        return (kind != Kind.SETTER && kind != Kind.STATIC_SETTER) || ((source | target) & ACC_FINAL) == 0;
    }

    private void reject(ReflectionCall call, String reason) {
        context.reflectionIssue(new RemapIssue(RemapIssue.UNSUPPORTED_REFLECTION, call.owner(),
                (String) call.literal().cst, call.descriptor(), call.kind() + ": " + reason));
    }
}
