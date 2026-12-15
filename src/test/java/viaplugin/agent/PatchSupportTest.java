package viaplugin.agent;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.util.CheckClassAdapter;
import viaplugin.patch.PatchRule;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Fast unit test for the Agent-side local patch applier (no server). */
class PatchSupportTest {
    private static byte[] callerClass() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "test/Caller", null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "()Ljava/lang/String;", null, null);
        mv.visitCode();
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "old/Thing", "x", "()Ljava/lang/String;", false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static List<String> calls(byte[] bytes) {
        List<String> result = new ArrayList<>();
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
                        result.add(owner + "#" + name + descriptor);
                    }
                };
            }
        }, 0);
        return result;
    }

    @Test
    void classAndMethodRulesAreAppliedTogetherAndOutputIsStructurallyValid() {
        byte[] original = callerClass();
        List<PatchRule> rules = List.of(
                new PatchRule("class", "old/Thing", "", "", "new/Thing", "", "", ""),
                new PatchRule("method", "old/Thing", "x", "()Ljava/lang/String;", "", "", "y", "")
        );
        PatchSupport.Patched patched = PatchSupport.apply(original, rules);
        assertTrue(patched.applied(), "patch should have applied: " + patched.skippedReason);
        assertEquals(2, patched.changes);
        assertTrue(patched.skippedReason == null);
        List<String> calls = calls(patched.bytes);
        assertEquals(List.of("new/Thing#y()Ljava/lang/String;"), calls);
        // Structural verification must accept the patched class.
        new ClassReader(patched.bytes).accept(new CheckClassAdapter(new ClassWriter(0), false), 0);
        // The original byte array is never mutated.
        assertEquals(List.of("old/Thing#x()Ljava/lang/String;"), calls(original));
    }

    @Test
    void noRulesLeavesBytesUnchanged() {
        byte[] original = callerClass();
        PatchSupport.Patched patched = PatchSupport.apply(original, List.of());
        assertFalse(patched.applied());
        assertEquals(original, patched.bytes);
    }

    @Test
    void unsupportedRuleShapesAreSkippedInsteadOfForced() {
        byte[] original = callerClass();
        PatchRule descriptorChange = new PatchRule("method", "old/Thing", "x", "()Ljava/lang/String;", "", "", "y", "()Ljava/lang/Object;");
        PatchSupport.Patched p1 = PatchSupport.apply(original, List.of(descriptorChange));
        assertFalse(p1.applied());
        assertNotNull(p1.skippedReason);
        assertEquals(original, p1.bytes);

        PatchRule ownerChange = new PatchRule("method", "old/Thing", "x", "()Ljava/lang/String;", "", "other/Thing", "y", "");
        PatchSupport.Patched p2 = PatchSupport.apply(original, List.of(ownerChange));
        assertFalse(p2.applied());
        assertNotNull(p2.skippedReason);
        assertEquals(original, p2.bytes);
    }
}
