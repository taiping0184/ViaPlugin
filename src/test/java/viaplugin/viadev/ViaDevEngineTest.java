package viaplugin.viadev;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ViaDevEngineTest {
    @TempDir
    Path temp;

    private static byte[] simpleClass(String internalName, List<String> methods, List<String> fields) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internalName, null, "java/lang/Object", null);
        for (String f : fields) {
            String[] parts = f.split(":", 2);
            cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, parts[0], parts[1], null, null).visitEnd();
        }
        for (String m : methods) {
            String[] parts = m.split(":", 2);
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, parts[0], parts[1], null, null);
            mv.visitCode();
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static void writeJar(Path jar, Map<String, byte[]> entries) throws IOException {
        try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(jar))) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(e.getKey()));
                out.write(e.getValue());
                out.closeEntry();
            }
        }
    }

    private static byte[] pluginClass() {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "plugin/P", null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "()V", null, null);
        mv.visitCode();
        Label l10 = new Label();
        mv.visitLabel(l10);
        mv.visitLineNumber(10, l10);
        mv.visitTypeInsn(Opcodes.NEW, "org/bukkit/Foo");
        mv.visitInsn(Opcodes.POP);
        Label l11 = new Label();
        mv.visitLabel(l11);
        mv.visitLineNumber(11, l11);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/example/A", "removed", "()V", false);
        Label l12 = new Label();
        mv.visitLabel(l12);
        mv.visitLineNumber(12, l12);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/example/A", "oldSig", "(I)V", false);
        Label l13 = new Label();
        mv.visitLabel(l13);
        mv.visitLineNumber(13, l13);
        mv.visitFieldInsn(Opcodes.GETSTATIC, "com/example/A", "oldField", "I");
        mv.visitInsn(Opcodes.POP);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    @Test
    void inheritedChangesAreSeparatedFromReflectiveLookupRisks() throws Exception {
        Path before = temp.resolve("before.jar"), after = temp.resolve("after.jar"), plugin = temp.resolve("client.jar");
        ClassWriter child = new ClassWriter(0);
        child.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "example/Child", null, "example/Base", null);
        child.visitEnd();
        for (Path jar : List.of(before, after)) {
            writeJar(jar, Map.of("example/Child.class", child.toByteArray(),
                    "example/Base.class", simpleClass("example/Base",
                            jar.equals(before) ? List.of("gone:()V") : List.of(), List.of())));
        }
        ClassWriter caller = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        caller.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "example/Plugin", null, "java/lang/Object", null);
        var mv = caller.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "test", "(Lexample/Child;Ljava/lang/String;)V", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "example/Child", "gone", "()V", false);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Class", "forName", "(Ljava/lang/String;)Ljava/lang/Class;", false);
        mv.visitInsn(Opcodes.POP);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        caller.visitEnd();
        writeJar(plugin, Map.of("example/Plugin.class", caller.toByteArray()));
        var report = ViaDevEngine.analyze(new ViaDevEngine.PaperInput("before", List.of(before)),
                new ViaDevEngine.PaperInput("after", List.of(after)), List.of(plugin), List.of());
        var analysis = report.inputs.getFirst();
        assertEquals(1, analysis.affected().size());
        assertEquals("example.Child", analysis.affected().getFirst().owner());
        assertEquals("example.Base", analysis.affected().getFirst().change().className());
        assertEquals("forName", analysis.lookupRisks().getFirst().name());
        assertFalse(report.patchPreview.applied());
    }

    @Test
    void realDiffEngineFindsAffectedSymbolsLocationsSuggestionsAndPatchPreview() throws Exception {
        Path fromJar = temp.resolve("paper-source.jar");
        Path toJar = temp.resolve("paper-target.jar");
        Path pluginJar = temp.resolve("plugin.jar");
        Map<String, byte[]> src = new LinkedHashMap<>();
        src.put("org/bukkit/Foo.class", simpleClass("org/bukkit/Foo", List.of("bar:()V", "gone:()V"), List.of()));
        src.put("com/example/A.class", simpleClass("com/example/A",
                List.of("keep:()V", "removed:()V", "oldSig:(I)V"), List.of("oldField:I")));
        writeJar(fromJar, src);
        Map<String, byte[]> tgt = new LinkedHashMap<>();
        tgt.put("io/papermc/paper/Foo.class", simpleClass("io/papermc/paper/Foo", List.of("bar:()V"), List.of()));
        tgt.put("com/example/A.class", simpleClass("com/example/A",
                List.of("keep:()V", "oldSig:(J)V"), List.of("oldField:Ljava/lang/String;")));
        writeJar(toJar, tgt);
        writeJar(pluginJar, Map.of("plugin/P.class", pluginClass()));

        Path sourceRoot = temp.resolve("src");
        Files.createDirectories(sourceRoot.resolve("sample"));
        Files.writeString(sourceRoot.resolve("sample/Sample.java"), """
                package sample;
                import org.bukkit.Foo;
                import com.example.A;
                public class Sample {
                    void test() {
                        new Foo();
                        A.removed();
                        A.oldSig(1);
                        int x = A.oldField;
                    }
                }
                """, StandardCharsets.UTF_8);

        ViaDevEngine.PaperInput from = new ViaDevEngine.PaperInput("test-from", List.of(fromJar));
        ViaDevEngine.PaperInput to = new ViaDevEngine.PaperInput("test-to", List.of(toJar));
        ViaDevEngine.Report report = ViaDevEngine.analyze(from, to, List.of(pluginJar), List.of(sourceRoot));

        assertTrue(report.diff.removedClasses.contains("org.bukkit.Foo"));
        assertTrue(report.diff.addedClasses.contains("io.papermc.paper.Foo"));
        assertTrue(report.diff.changes.stream().anyMatch(c -> c.changeType().equals("METHOD_REMOVED")
                && c.className().equals("com.example.A") && c.memberName().equals("removed")));
        assertTrue(report.diff.changes.stream().anyMatch(c -> c.changeType().equals("METHOD_SIGNATURE_CHANGED")
                && c.className().equals("com.example.A") && c.memberName().equals("oldSig")));
        assertTrue(report.diff.changes.stream().anyMatch(c -> c.changeType().equals("FIELD_TYPE_CHANGED")
                && c.className().equals("com.example.A") && c.memberName().equals("oldField")));

        ViaDevEngine.InputAnalysis analysis = report.inputs.get(0);
        assertNotNull(analysis.error() == null ? "" : analysis.error());
        List<ViaDevEngine.AffectedReference> affected = analysis.affected();
        assertEquals(4, affected.size(), "expected class + removed method + changed method + changed field references");
        assertEquals(List.of(10, 11, 12, 13), affected.stream().map(ViaDevEngine.AffectedReference::line).toList());
        ViaDevEngine.AffectedReference classRef = affected.stream().filter(a -> a.refType().equals("CLASS")).findFirst().orElseThrow();
        assertEquals("io.papermc.paper.Foo", classRef.suggestion().owner());
        assertEquals("MEDIUM", classRef.confidence());
        assertTrue(classRef.evidence().contains("same simple name"));
        ViaDevEngine.AffectedReference methodRef = affected.stream().filter(a -> a.name().equals("oldSig")).findFirst().orElseThrow();
        assertEquals("METHOD_SIGNATURE_CHANGED", methodRef.change().changeType());
        assertEquals("(J)V", methodRef.change().newDescriptor());
        assertNotNull(methodRef.suggestion());
        assertEquals("(J)V", methodRef.suggestion().descriptor());

        assertFalse(report.sourceFindings.isEmpty());
        assertTrue(report.sourceFindings.stream().anyMatch(f -> f.line() == 2 && f.change().changeType().equals("REMOVED_CLASS")));
        assertFalse(report.patchPreview.applied());
        assertTrue(report.patchPreview.changedFiles() >= 1);
        assertTrue(report.patchPreview.diff().contains("-import org.bukkit.Foo;"), report.patchPreview.diff());
        assertTrue(report.patchPreview.diff().contains("+import io.papermc.paper.Foo;"), report.patchPreview.diff());

        Map<String, Object> json = ViaDevEngine.toJsonMap(report);
        assertEquals("ViaDev", json.get("tool"));
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) json.get("summary");
        assertTrue(((Number) summary.get("affectedReferences")).intValue() >= 4);
        String markdown = ViaDevEngine.renderMarkdown(report);
        assertTrue(markdown.contains("Affected symbols and suggestions"));
        assertTrue(markdown.contains("test-from -> test-to"));
        Map<String, Object> sarif = ViaDevEngine.toSarif(report);
        assertEquals("2.1.0", sarif.get("version"));
        assertTrue(sarif.containsKey("runs"));

        Path outDir = temp.resolve("out");
        List<Path> written = ViaDevEngine.writeOutputs(report, outDir, "test-to", List.of("all"));
        assertEquals(4, written.size());
        for (Path p : written) {
            assertTrue(Files.isRegularFile(p), "missing output " + p);
        }
        assertTrue(Files.readString(outDir.resolve("test-to.sarif"), StandardCharsets.UTF_8).contains("\"version\": \"2.1.0\""));
    }

    @Test
    void replacementSuggestionsAreEvidenceBasedAndNeverClaimSemanticEquivalence() {
        VersionDiff.Suggestion suggestion = new VersionDiff.Suggestion("io.papermc.paper.Foo", "bar", "()V", "MEDIUM",
                "unique target class with the same simple name: io.papermc.paper.Foo");
        assertEquals("MEDIUM", suggestion.confidence());
        assertTrue(suggestion.evidence().contains("same simple name"));
    }
}
