package viaplugin.bytecode;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.util.CheckClassAdapter;
import viaplugin.mapping.MappingEngine;
import viaplugin.mapping.RemapChange;
import viaplugin.mapping.RemapIssue;
import viaplugin.mapping.RemapResult;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Level 1 bytecode verification against the REAL fixture plugin JARs built by
 * scripts/build-test-plugins.ps1 from the real Paper 1.21.8/1.21.11 jars and reobf.tiny.
 *
 * <p>No Minecraft server is started. This proves that the mapping engine can remap every
 * legacy class in the legacy fixtures to structurally valid 26.1.2 classes and refuses the
 * genuinely removed symbol instead of inventing a target.</p>
 */
@Tag("bytecode")
class FixtureRemapTest {
    private static final Path BUILT = Path.of("test-fixtures", "plugins-built");
    private static final MappingEngine ENGINE = MappingEngine.loadBundled();

    private record ClassResult(String entry, String className, RemapResult result) {
    }

    private static List<ClassResult> remapJar(String jarName) throws IOException {
        Path jar = BUILT.resolve(jarName);
        assertTrue(Files.isRegularFile(jar), "Fixture JAR missing: " + jar + " (run scripts/build-test-plugins.ps1)");
        List<ClassResult> results = new ArrayList<>();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            List<? extends ZipEntry> entries = zip.stream().filter(e -> e.getName().endsWith(".class")).toList();
            for (ZipEntry entry : entries) {
                byte[] bytes;
                try (var in = zip.getInputStream(entry)) {
                    bytes = in.readAllBytes();
                }
                RemapResult result = ENGINE.remapClass(bytes);
                results.add(new ClassResult(entry.getName(), entry.getName().replace('/', '.').replace(".class", ""), result));
            }
        }
        return results;
    }

    private static void verifyClasses(List<ClassResult> results) {
        for (ClassResult cr : results) {
            try {
                ClassReader reader = new ClassReader(cr.result.bytes());
                ClassWriter writer = new ClassWriter(0);
                CheckClassAdapter adapter = new CheckClassAdapter(writer, true);
                reader.accept(adapter, 0);
                if (reader.getClassName().startsWith("viaprobe/")) {
                    // Structural check above is sufficient; full type resolution uses the target server jar
                    // and is exercised by the isolated JVM agent test.
                }
            } catch (RuntimeException e) {
                fail("Transformed class failed CheckClassAdapter: " + cr.className + ": " + e.getMessage(), e);
            }
        }
    }

    private static long countStatus(List<ClassResult> results, RemapResult.Status status) {
        return results.stream().filter(r -> r.result.status() == status).count();
    }

    private static String allChanges(List<ClassResult> results) {
        StringBuilder sb = new StringBuilder();
        for (ClassResult cr : results) {
            for (RemapChange c : cr.result.changes()) {
                sb.append(c).append('\n');
            }
        }
        return sb.toString();
    }

    private static String allIssues(List<ClassResult> results) {
        StringBuilder sb = new StringBuilder();
        for (ClassResult cr : results) {
            for (RemapIssue i : cr.result.issues()) {
                sb.append(cr.className).append(" -> ").append(i).append('\n');
            }
        }
        return sb.toString();
    }

    @Test
    void legacy12111NmsRemapsCompletelyToVerifiedTargets() throws IOException {
        List<ClassResult> results = remapJar("legacy-1.21.11-nms.jar");
        assertFalse(results.isEmpty(), "No classes in fixture");
        assertEquals(0, countStatus(results, RemapResult.Status.UNSUPPORTED), allIssues(results));
        assertTrue(countStatus(results, RemapResult.Status.TRANSFORMED) >= 1, "Expected at least one transformed class");
        verifyClasses(results);
        String changes = allChanges(results);
        assertTrue(changes.contains("net/minecraft/nbt/CompoundTag"), "Missing CompoundTag mapping:\n" + changes);
        assertTrue(changes.contains("putString"), "Missing putString mapping:\n" + changes);
        assertTrue(changes.contains("getString"), "Missing getString mapping:\n" + changes);
        assertTrue(changes.contains("org/bukkit/craftbukkit/CraftServer"), "Missing CraftServer unversioned target:\n" + changes);
        assertFalse(changes.contains("toOwner=org/bukkit/craftbukkit/v1_21_R7"), "Legacy CraftBukkit package remained in target changes:\n" + changes);
        assertFalse(changes.contains("toOwner=net/minecraft/nbt/NBTTagCompound"), "Legacy NBT class remained in target changes:\n" + changes);
    }

    @Test
    void legacy1218NmsRemapsCompletelyToVerifiedTargets() throws IOException {
        List<ClassResult> results = remapJar("legacy-1.21.8-nms.jar");
        assertFalse(results.isEmpty());
        assertEquals(0, countStatus(results, RemapResult.Status.UNSUPPORTED), allIssues(results));
        assertTrue(countStatus(results, RemapResult.Status.TRANSFORMED) >= 1, "Expected at least one transformed class");
        verifyClasses(results);
        String changes = allChanges(results);
        assertTrue(changes.contains("net/minecraft/nbt/CompoundTag"), "Missing CompoundTag mapping:\n" + changes);
        assertTrue(changes.contains("org/bukkit/craftbukkit/CraftServer"), "Missing CraftServer target:\n" + changes);
        assertFalse(changes.contains("toOwner=org/bukkit/craftbukkit/v1_21_R5"), "Legacy CraftBukkit package remained in target changes:\n" + changes);
    }

    @Test
    void modernAndApiOnlyFixturesAreLeftUnchanged() throws IOException {
        for (String jar : List.of("modern-baseline.jar", "legacy-api.jar")) {
            List<ClassResult> results = remapJar(jar);
            assertFalse(results.isEmpty(), "No classes in " + jar);
            assertEquals(0, countStatus(results, RemapResult.Status.UNSUPPORTED), jar + ":\n" + allIssues(results));
            assertEquals(0, countStatus(results, RemapResult.Status.TRANSFORMED),
                    jar + " must not be modified:\n" + allChanges(results));
        }
    }

    @Test
    void removedLegacySymbolIsReportedUnsupportedNotFabricated() throws IOException {
        List<ClassResult> results = remapJar("incompatible-missing.jar");
        assertFalse(results.isEmpty());
        assertEquals(1, countStatus(results, RemapResult.Status.UNSUPPORTED), "Expected exactly one unsupported class:\n" + allIssues(results));
        ClassResult unsupported = results.stream().filter(r -> r.result.status() == RemapResult.Status.UNSUPPORTED).findFirst().orElseThrow();
        assertEquals(0, countStatus(List.of(unsupported), RemapResult.Status.TRANSFORMED));
        assertTrue(unsupported.result.issues().stream().anyMatch(i ->
                        i.kind().equals(RemapIssue.MISSING_TARGET_CLASS)
                                && (i.message().contains("ClickType") || i.message().contains("InventoryClickType")
                                || i.owner().contains("ClickType") || i.owner().contains("InventoryClickType"))),
                "Expected missing target class issue for ClickType/InventoryClickType, got: " + unsupported.result.issues());
    }

    @Test
    void remappingIsIdempotentOnRealFixtures() throws IOException {
        for (String jar : List.of("legacy-1.21.11-nms.jar", "legacy-1.21.8-nms.jar")) {
            for (ClassResult cr : remapJar(jar)) {
                if (cr.result.status() != RemapResult.Status.TRANSFORMED) {
                    continue;
                }
                RemapResult second = ENGINE.remapClass(cr.result.bytes());
                assertEquals(RemapResult.Status.UNCHANGED, second.status(),
                        "Second remap of " + cr.className + " should be UNCHANGED, changes=" + second.changes()
                                + " issues=" + second.issues());
            }
        }
    }
}
