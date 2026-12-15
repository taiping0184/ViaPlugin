package viaplugin.mapping;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

import static org.objectweb.asm.Opcodes.*;

/**
 * Parses only a contiguous, single-entry sequence of operand producers. The name LDC
 * must feed exactly this invocation, never a local, DUP, a merge or another consumer.
 * Class constants are immutable and can also be read from a local on a unique incoming path.
 */
record ReflectionCall(String owner, LdcInsnNode literal, String descriptor, Kind kind) {
    enum Kind {
        METHOD, DECLARED_METHOD, FIELD, DECLARED_FIELD,
        VIRTUAL, STATIC, GETTER, STATIC_GETTER, SETTER, STATIC_SETTER, VAR, STATIC_VAR;

        boolean method() {
            return this == METHOD || this == DECLARED_METHOD || this == VIRTUAL || this == STATIC;
        }

        boolean handle() {
            return switch (this) {
                case METHOD, DECLARED_METHOD, FIELD, DECLARED_FIELD -> false;
                default -> true;
            };
        }
    }

    private static final String CLASS = "Ljava/lang/Class;";
    private static final String METHOD_TYPE = "Ljava/lang/invoke/MethodType;";
    private static final String LOOKUP = "java/lang/invoke/MethodHandles$Lookup";
    private static final String HANDLE_ARGS = "(" + CLASS + "Ljava/lang/String;";
    private static final String HANDLE_RESULT = ")Ljava/lang/invoke/MethodHandle;";

    private static Kind lookup(MethodInsnNode call) {
        if (call.getOpcode() != INVOKEVIRTUAL || call.itf) return null;
        if (call.owner.equals("java/lang/Class")) {
            return switch (call.name + call.desc) {
                case "getMethod(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;" -> Kind.METHOD;
                case "getDeclaredMethod(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;" -> Kind.DECLARED_METHOD;
                case "getField(Ljava/lang/String;)Ljava/lang/reflect/Field;" -> Kind.FIELD;
                case "getDeclaredField(Ljava/lang/String;)Ljava/lang/reflect/Field;" -> Kind.DECLARED_FIELD;
                default -> null;
            };
        }
        if (!call.owner.equals(LOOKUP)) return null;
        return switch (call.name + call.desc) {
            case "findVirtual" + HANDLE_ARGS + METHOD_TYPE + HANDLE_RESULT -> Kind.VIRTUAL;
            case "findStatic" + HANDLE_ARGS + METHOD_TYPE + HANDLE_RESULT -> Kind.STATIC;
            case "findVarHandle" + HANDLE_ARGS + CLASS + ")Ljava/lang/invoke/VarHandle;" -> Kind.VAR;
            case "findStaticVarHandle" + HANDLE_ARGS + CLASS + ")Ljava/lang/invoke/VarHandle;" -> Kind.STATIC_VAR;
            case "findGetter" + HANDLE_ARGS + CLASS + HANDLE_RESULT -> Kind.GETTER;
            case "findSetter" + HANDLE_ARGS + CLASS + HANDLE_RESULT -> Kind.SETTER;
            case "findStaticGetter" + HANDLE_ARGS + CLASS + HANDLE_RESULT -> Kind.STATIC_GETTER;
            case "findStaticSetter" + HANDLE_ARGS + CLASS + HANDLE_RESULT -> Kind.STATIC_SETTER;
            default -> null;
        };
    }

    static ReflectionCall parse(MethodInsnNode call, Set<LabelNode> entries) {
        Kind kind = lookup(call);
        if (kind == null) return null;
        Cursor c = new Cursor(call, entries);
        // Class.getMethod omits return type. Class.getField omits field type.
        String descriptor = switch (kind) {
            case METHOD, DECLARED_METHOD -> c.parameters();
            case FIELD, DECLARED_FIELD -> "";
            case STATIC, VIRTUAL -> c.methodType();
            default -> c.classDescriptor();
        };
        if (descriptor == null || !(c.pop() instanceof LdcInsnNode name)
                || !(name.cst instanceof String)) return null;
        String type = c.classDescriptor();
        if (type == null || !type.startsWith("L")) return null;
        return new ReflectionCall(type.substring(1, type.length() - 1), name, descriptor, kind);
    }

    private static final class Cursor {
        private AbstractInsnNode current;
        private final Set<LabelNode> entries;

        Cursor(AbstractInsnNode current, Set<LabelNode> entries) {
            this.current = current;
            this.entries = entries;
        }

        AbstractInsnNode pop() {
            while (current != null) {
                current = current.getPrevious();
                if (current instanceof LabelNode label && entries.contains(label)) current = null;
                if (current != null && current.getOpcode() >= 0) return current;
            }
            return null;
        }

        private Cursor definition(VarInsnNode load) {
            // A conditional jump out of the path (e.g. &&) preserves locals on
            // fallthrough. pop() still stops at every possible incoming edge.
            Cursor local = new Cursor(load, entries);
            for (int i = 0; i < 128; i++) {
                AbstractInsnNode prev = local.pop();
                if (prev == null || prev.getOpcode() == GOTO || prev.getOpcode() == JSR
                        || prev instanceof TableSwitchInsnNode || prev instanceof LookupSwitchInsnNode
                        || prev.getOpcode() == RET || prev.getOpcode() == ATHROW
                        || (prev.getOpcode() >= IRETURN && prev.getOpcode() <= RETURN)) break;
                if (prev instanceof VarInsnNode v && v.var == load.var && v.getOpcode() == ASTORE) return local;
            }
            return null;
        }

        String classDescriptor() {
            AbstractInsnNode node = pop();
            if (node instanceof VarInsnNode load && load.getOpcode() == ALOAD) {
                Cursor local = definition(load);
                return local == null ? null : local.constantClass(local.pop());
            }
            return constantClass(node);
        }

        String constantClass(AbstractInsnNode node) {
            if (node instanceof LdcInsnNode ldc && ldc.cst instanceof Type t
                    && (t.getSort() == Type.OBJECT || t.getSort() == Type.ARRAY)) return t.getDescriptor();
            if (node instanceof MethodInsnNode m && m.getOpcode() == INVOKESTATIC
                    && m.owner.equals("java/lang/Class") && m.name.equals("forName")
                    && m.desc.equals("(Ljava/lang/String;)Ljava/lang/Class;")
                    && pop() instanceof LdcInsnNode ldc && ldc.cst instanceof String name
                    && ReflectionStringRewriter.dotted(name)) {
                return "L" + name.replace('.', '/') + ";";
            }
            if (!(node instanceof FieldInsnNode f) || f.getOpcode() != GETSTATIC
                    || !f.name.equals("TYPE") || !f.desc.equals(CLASS)) return null;
            return switch (f.owner) {
                case "java/lang/Boolean" -> "Z";
                case "java/lang/Byte" -> "B";
                case "java/lang/Character" -> "C";
                case "java/lang/Short" -> "S";
                case "java/lang/Integer" -> "I";
                case "java/lang/Long" -> "J";
                case "java/lang/Float" -> "F";
                case "java/lang/Double" -> "D";
                case "java/lang/Void" -> "V";
                default -> null;
            };
        }

        private int number() {
            AbstractInsnNode n = pop();
            if (n instanceof IntInsnNode i && (i.getOpcode() == BIPUSH || i.getOpcode() == SIPUSH)) return i.operand;
            if (n != null && n.getOpcode() >= ICONST_0 && n.getOpcode() <= ICONST_5) return n.getOpcode() - ICONST_0;
            return -1;
        }

        // javac emits ANEWARRAY Class followed by DUP, index, class, AASTORE for each slot.
        String parameters() {
            List<String> types = new ArrayList<>();
            AbstractInsnNode n = pop();
            int last = -1;
            while (n != null && n.getOpcode() == AASTORE) {
                String type = classDescriptor();
                int index = number();
                AbstractInsnNode dup = pop();
                if (type == null || type.equals("V") || index < 0 || index >= 255
                        || (last >= 0 && index != last - 1) || dup == null || dup.getOpcode() != DUP) return null;
                last = index;
                types.add(type);
                n = pop();
            }
            if (!(n instanceof TypeInsnNode array) || array.getOpcode() != ANEWARRAY
                    || !array.desc.equals("java/lang/Class") || last > 0 || number() != types.size()) return null;
            Collections.reverse(types);
            return "(" + String.join("", types) + ")";
        }

        String methodType() {
            AbstractInsnNode n = pop();
            if (n instanceof VarInsnNode load && load.getOpcode() == ALOAD) {
                Cursor local = definition(load);
                return local == null ? null : local.constantMethodType(local.pop());
            }
            return constantMethodType(n);
        }

        private String constantMethodType(AbstractInsnNode n) {
            if (n instanceof LdcInsnNode ldc && ldc.cst instanceof Type t
                    && t.getSort() == Type.METHOD) return t.getDescriptor();
            if (!(n instanceof MethodInsnNode m) || m.getOpcode() != INVOKESTATIC
                    || !m.owner.equals("java/lang/invoke/MethodType") || !m.name.equals("methodType")) return null;
            String params = switch (m.desc) {
                case "(" + CLASS + ")" + METHOD_TYPE, "(" + CLASS + CLASS + ")" + METHOD_TYPE -> "()";
                case "(" + CLASS + "[" + CLASS + ")" + METHOD_TYPE,
                     "(" + CLASS + CLASS + "[" + CLASS + ")" + METHOD_TYPE -> parameters();
                default -> null;
            };
            if (params == null) return null;
            if (m.desc.startsWith("(" + CLASS + CLASS)) {
                String first = classDescriptor();
                if (first == null || first.equals("V")) return null;
                params = "(" + first + params.substring(1);
            }
            String result = classDescriptor();
            return result == null ? null : params + result;
        }
    }
}
