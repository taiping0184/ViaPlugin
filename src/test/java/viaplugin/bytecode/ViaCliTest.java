package viaplugin.bytecode;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.util.CheckClassAdapter;
import viaplugin.cli.ViaCli;
import viaplugin.core.Hashing;
import viaplugin.mapping.MappingEngine;
import viaplugin.mapping.RemapResult;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Offline CLI / offline pretransform verification on real fixture JARs (no server). */
@Tag("bytecode")
class ViaCliTest {
    private static final Path BUILT = Path.of("test-fixtures", "plugins-built");

    @TempDir
    Path temp;

    @Test
    void remapWritesVerifiedTransformedCopyAndNeverTouchesOriginal() throws Exception {
        Path input = BUILT.resolve("legacy-1.21.11-nms.jar");
        assertTrue(Files.isRegularFile(input), "Missing fixture " + input);
        String before = Hashing.sha256(input);
        Path output = temp.resolve("legacy-pretransformed.jar");
        assertEquals(0, ViaCli.run(new String[]{"remap", input.toString(), output.toString()}));
        assertEquals(before, Hashing.sha256(input), "Original plugin JAR was modified by offline remap");
        assertTrue(Files.size(output) > 0);
        MappingEngine engine = MappingEngine.loadBundled();
        int classes = 0;
        try (ZipFile zip = new ZipFile(output.toFile())) {
            for (ZipEntry entry : zip.stream().filter(e -> e.getName().endsWith(".class")).toList()) {
                byte[] bytes;
                try (InputStream in = zip.getInputStream(entry)) {
                    bytes = in.readAllBytes();
                }
                classes++;
                // The transformed output must already be target-named: remapping it again is a no-op.
                RemapResult second = engine.remapClass(bytes);
                assertEquals(RemapResult.Status.UNCHANGED, second.status(),
                        "Pretransformed class is not idempotent: " + entry.getName() + " " + second.issues());
                ClassReader reader = new ClassReader(bytes);
                reader.accept(new CheckClassAdapter(new ClassWriter(0), true), 0);
            }
            assertTrue(zip.getEntry("plugin.yml") != null, "plugin.yml must be preserved in pretreated copy");
        }
        assertTrue(classes >= 1);
        String text = new String(Files.readAllBytes(output), StandardCharsets.ISO_8859_1);
        assertFalse(text.contains("org/bukkit/craftbukkit/v1_21_R7"), "Legacy CraftBukkit package remains in offline output");
    }

    @Test
    void remapRewritesStaticReflectionClassNames() throws Exception {
        Path input = BUILT.resolve("legacy-reflection.jar");
        Path output = temp.resolve("reflection-pretransformed.jar");
        assertEquals(0, ViaCli.run(new String[]{"remap", input.toString(), output.toString()}));
        byte[] bytes;
        try (ZipFile zip = new ZipFile(output.toFile())) {
            ZipEntry entry = zip.stream().filter(e -> e.getName().endsWith(".class")).findFirst().orElseThrow();
            try (InputStream in = zip.getInputStream(entry)) {
                bytes = in.readAllBytes();
            }
        }
        String text = new String(bytes, StandardCharsets.ISO_8859_1);
        assertTrue(text.contains("net.minecraft.nbt.CompoundTag"), "Reflection class-name string was not rewritten");
        assertFalse(text.contains("net.minecraft.nbt.NBTTagCompound"), "Legacy reflection class name remains in output");
    }

    @Test
    void memberLookupsAndHandlesAreVerifiedAndIdempotent() throws Exception {
        Path input = Path.of("build/fixtures/legacy-members.jar");
        String sha = Hashing.sha256(input);
        Path output = temp.resolve("members.jar");
        assertEquals(2, ViaCli.run(new String[]{"remap-check", input.toString()}));
        assertEquals(2, ViaCli.run(new String[]{"remap", input.toString(), output.toString()}));
        assertFalse(Files.exists(output));
        String key = "viaplugin.source." + sha + ".viaprobe.members.LegacyMembersPlugin$Adapter";
        System.setProperty(key + "9", "1.21.9");
        System.setProperty(key + "10", "1.21.10");
        System.setProperty(key + "11", "1.21.11");
        try {
            assertEquals(0, ViaCli.run(new String[]{"remap-check", input.toString()}));
            assertEquals(0, ViaCli.run(new String[]{"remap", input.toString(), output.toString()}));
        } finally {
            System.clearProperty(key + "9");
            System.clearProperty(key + "10");
            System.clearProperty(key + "11");
        }
        assertEquals(sha, Hashing.sha256(input));
        try (ZipFile zip = new ZipFile(output.toFile())) {
            for (int version : List.of(9, 10)) {
                byte[] adapter = zip.getInputStream(zip.getEntry("viaprobe/members/LegacyMembersPlugin$Adapter"
                        + version + ".class")).readAllBytes();
                assertTrue(new String(adapter, StandardCharsets.ISO_8859_1)
                        .contains(version == 9 ? "getAnalogOutput" : "getRotation"));
            }
            byte[] bytes = zip.getInputStream(zip.getEntry("viaprobe/members/LegacyMembersPlugin.class")).readAllBytes();
            new ClassReader(bytes).accept(new CheckClassAdapter(new ClassWriter(0), true), 0);
            assertEquals(RemapResult.Status.UNCHANGED, MappingEngine.loadBundled().remapClass(bytes).status());
            String constants = new String(bytes, StandardCharsets.ISO_8859_1);
            for (String name : List.of("EMPTY", "isEmpty", "matches")) assertTrue(constants.contains(name), name);
        }
    }

    @Test
    void remapFailsClosedForUnsupportedPlugin() throws Exception {
        Path input = BUILT.resolve("incompatible-missing.jar");
        Path output = temp.resolve("should-not-exist.jar");
        assertEquals(2, ViaCli.run(new String[]{"remap", input.toString(), output.toString()}));
        assertFalse(Files.exists(output), "Fail-closed remap must not leave an output JAR");
        assertEquals(2, ViaCli.run(new String[]{"remap-check", input.toString()}));
        assertEquals(0, ViaCli.run(new String[]{"remap-check", BUILT.resolve("legacy-1.21.11-nms.jar").toString()}));
        assertNotEquals(0, ViaCli.run(new String[]{"remap", input.toString(), input.toString()}));
    }
}
