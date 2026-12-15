package viaplugin.mapping;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.util.CheckClassAdapter;

import static org.junit.jupiter.api.Assertions.*;

class ReflectionMappingTest {
    private static final MappingEngine ENGINE = MappingEngine.loadBundled();
    private static final String STACK = "net.minecraft.world.item.ItemStack";

    // Read real javac instruction shapes without loading a server class.
    static final class Calls {
        static void overloads() throws Exception {
            Class<?> tag = Class.forName("net.minecraft.nbt.NBTTagCompound");
            tag.getMethod("a", String.class, int.class);
            tag.getDeclaredMethod("a", String.class, String.class);
            MethodType signature = MethodType.methodType(void.class, String.class, int.class);
            MethodHandles.lookup().findVirtual(tag, "a", signature);
            System.out.println("a");
        }

        static void conflict() throws Exception {
            Class.forName(STACK).getMethod("M");
        }

        static void missing() throws Exception {
            Class<?> stack = Class.forName(STACK);
            stack.getField("l");
            stack.getDeclaredMethod("unknownMember");
        }

        static void variable(boolean choose, String name, Class<?> type) throws Exception {
            Class<?> stack = Class.forName(STACK);
            stack.getMethod(name);
            stack.getMethod("a", type);
            (choose ? stack : type).getField("l");
            type.getField("l");
            String localName = "f";
            stack.getMethod(localName);
            System.out.println(localName);
        }

        static void privateField() throws Exception {
            Class.forName(STACK).getDeclaredField("r");
        }

        static void publicOnly() throws Exception {
            Class.forName(STACK).getField("r");
        }

        static void instanceFields() throws Exception {
            Class<?> entity = Class.forName("net.minecraft.world.entity.Entity");
            MethodHandles.publicLookup().findSetter(entity, "at", int.class);
            MethodHandles.publicLookup().findGetter(entity, "at", int.class);
        }

        static void inherited() throws Exception {
            Class<?> player = Class.forName("net.minecraft.server.level.EntityPlayer");
            player.getField("at");
            MethodHandles.publicLookup().findVarHandle(player, "at", int.class);
            MethodHandles.publicLookup().findVirtual(player, "ad", MethodType.methodType(void.class));
        }

        static void declaredOnly() throws Exception {
            Class.forName("net.minecraft.server.level.EntityPlayer").getDeclaredField("at");
        }

        static String unrelatedLiteral() {
            return "net.minecraft.nbt.NBTTagCompound";
        }

        static void wrongType() throws Exception {
            MethodHandles.lookup().findVirtual(Class.forName(STACK), "f", MethodType.methodType(int.class));
        }

        static void wrongStatic() throws Exception {
            MethodHandles.lookup().findStatic(Class.forName(STACK), "f", MethodType.methodType(boolean.class));
        }

        static void finalSetter() throws Exception {
            Class<?> stack = Class.forName(STACK);
            MethodHandles.lookup().findStaticSetter(stack, "l", stack);
        }

        static void wrongField() throws Exception {
            MethodHandles.lookup().findStaticGetter(Class.forName(STACK), "l", String.class);
        }

        static void mixed() throws Exception {
            System.out.println("org/bukkit/craftbukkit/v1_21_R5/CraftServer");
            System.out.println("org/bukkit/craftbukkit/v1_21_R7/CraftServer");
            Class.forName(STACK).getMethod("M");
        }
    }

    private static byte[] sample(String name) throws IOException {
        ClassNode node = new ClassNode();
        try (var in = Calls.class.getResourceAsStream("ReflectionMappingTest$Calls.class")) {
            assertNotNull(in);
            new ClassReader(in).accept(node, 0);
        }
        node.methods.removeIf(m -> !m.name.equals(name));
        assertEquals(1, node.methods.size());
        ClassWriter writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static List<String> strings(RemapResult result) {
        assertEquals(RemapResult.Status.TRANSFORMED, result.status(), result.issues().toString());
        ClassNode node = new ClassNode();
        new ClassReader(result.bytes()).accept(new CheckClassAdapter(node, true), 0);
        return java.util.Arrays.stream(node.methods.getFirst().instructions.toArray())
                .filter(n -> n instanceof LdcInsnNode ldc && ldc.cst instanceof String)
                .map(n -> (String) ((LdcInsnNode) n).cst).toList();
    }

    private static void rejected(byte[] input, String hint) {
        var result = ENGINE.remapClass(input, hint);
        assertEquals(RemapResult.Status.UNSUPPORTED, result.status(), result.toString());
        assertSame(input, result.bytes());
        assertTrue(result.changes().isEmpty());
        assertTrue(result.issues().stream().anyMatch(i -> i.kind().equals("UNSUPPORTED_REFLECTION")));
    }

    @Test
    void overloadsUseOriginalOwnerAndOnlyChangeTheLookupLiteral() throws Exception {
        var result = ENGINE.remapClass(sample("overloads"), "1.21.11");
        assertEquals(List.of("net.minecraft.nbt.CompoundTag", "putInt", "putString", "putInt", "a"), strings(result));
        assertEquals(RemapResult.Status.UNCHANGED, ENGINE.remapClass(result.bytes()).status());
    }

    @Test
    void generationConflictRequiresEvidence() throws Exception {
        byte[] input = sample("conflict");
        rejected(input, null);
        assertTrue(strings(ENGINE.remapClass(input, "1.21.8")).contains("getCount"));
        assertTrue(strings(ENGINE.remapClass(input, "1.21.11")).contains("getPopTime"));
        rejected(sample("mixed"), "1.21.8");
    }

    @Test
    void unsupportedMemberRollsBackOtherEdits() throws Exception {
        rejected(sample("missing"), "1.21.11");
    }

    @Test
    void dynamicInputsMergesAndSharedNamesStayUntouched() throws Exception {
        byte[] input = sample("variable");
        assertEquals(RemapResult.Status.UNCHANGED, ENGINE.remapClass(input).status());
    }

    @Test
    void declaredLookupDoesNotGrantAccess() throws Exception {
        assertTrue(strings(ENGINE.remapClass(sample("privateField"), "1.21.11")).contains("count"));
        rejected(sample("publicOnly"), "1.21.11");
    }

    @Test
    void instanceHandlesVerifyAccessTypeAndMutability() throws Exception {
        assertEquals(List.of("net.minecraft.server.level.ServerPlayer", "tickCount", "tickCount", "removeVehicle"),
                strings(ENGINE.remapClass(sample("inherited"), "1.21.11")));
        rejected(sample("declaredOnly"), "1.21.11");
        assertEquals(RemapResult.Status.UNCHANGED, ENGINE.remapClass(sample("unrelatedLiteral")).status());
        var fields = ENGINE.remapClass(sample("instanceFields"), "1.21.11");
        assertEquals(List.of("net.minecraft.world.entity.Entity", "tickCount", "tickCount"), strings(fields));
        assertEquals(2, fields.reflectionChanges());
        for (String test : List.of("wrongStatic", "wrongType", "finalSetter", "wrongField")) {
            rejected(sample(test), "1.21.11");
        }
    }

    @Test
    void standaloneApiExposesRejectionsWithoutPartialOutput() throws Exception {
        var rewriter = new viaplugin.agent.ReflectionStringRewriter(ENGINE);
        var input = sample("missing");
        var result = rewriter.rewrite(input);
        assertSame(input, result.bytes);
        assertEquals(0, result.rewrites);
        assertFalse(result.issues.isEmpty());
        assertEquals(1, rewriter.rewrite(sample("conflict"), "1.21.8").rewrites);
    }

    @Test
    void optOutCoversClassAndMemberStrings() throws Exception {
        byte[] input = sample("overloads");
        assertEquals(RemapResult.Status.UNCHANGED, ENGINE.remapClass(input, "1.21.11", false).status());
    }
}
