package viaplugin.agent;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Level 2 isolated JVM test for the javaagent. No Minecraft server is started.
 *
 * <p>The child JVM has only a tiny harness JAR on its application class path. The agent
 * classes therefore come from the shaded ViaPlugin.jar (via -javaagent). Plugin classes
 * are defined by an isolated loader whose parent is a simulated server loader, mirroring
 * Paper's class loader topology. Target classes are synthetic but use the real 26.1.2
 * names/signatures that the bundled mapping data verifies against.</p>
 */
@Tag("agent")
class AgentIsolationTest {
    private static final Pattern TRANSFORMED = Pattern.compile("\"classesTransformed\":\\s*(\\d+)");
    private static final Pattern CACHE_HITS = Pattern.compile("\"cacheHits\":\\s*(\\d+)");
    private static final Pattern CACHE_MISSES = Pattern.compile("\"cacheMisses\":\\s*(\\d+)");
    private static final Pattern FAILURES = Pattern.compile("\"transformFailures\":\\s*(\\d+)");

    @TempDir
    Path temp;

    @Test
    void legacyPluginFailsWithoutAgentButIsRemappedWithAgent() throws Exception {
        Fixture fixture = buildFixture();
        String before = sha256(fixture.pluginJar);

        // A group (no agent): old class names must fail linkage on the 26.1.2-named target.
        ProcessResult without = runChild(fixture, false);
        assertEquals(0, without.exitCode, "no-agent child exited abnormally:\n" + without.output);
        assertTrue(without.output.contains("NO_AGENT_FAILED_AS_EXPECTED="),
                "Expected legacy linkage failure without agent, output was:\n" + without.output);
        assertFalse(without.output.contains("NO_AGENT_UNEXPECTED_SUCCESS"), without.output);

        // C group (agent): old class names are remapped, cached, and concurrent loads work.
        ProcessResult with = runChild(fixture, true);
        assertEquals(0, with.exitCode, "agent child failed:\n" + with.output);
        assertTrue(with.output.contains("RESULT_LEGACY=legacy:ok"), with.output);
        assertTrue(with.output.contains("RESULT_LEGACY_SECOND=legacy:ok"), with.output);
        assertTrue(with.output.contains("RESULT_REFLECTION=reflection:net.minecraft.nbt.CompoundTag"), with.output);
        assertTrue(with.output.contains("RESULT_PLAIN=plain:ok"), with.output);
        assertTrue(with.output.contains("RESULT_THREADS=ok"), with.output);
        assertTrue(with.output.contains("CHILD_OK"), with.output);

        String snapshot = extractSnapshot(with.output);
        assertNotNull(snapshot, "No agent snapshot in output:\n" + with.output);
        assertTrue(snapshot.contains("\"agentLoaded\": true") || snapshot.contains("\"agentLoaded\":true"), snapshot);
        assertTrue(count(TRANSFORMED, snapshot) >= 10, "Expected at least 10 transformed class definitions, snapshot: " + snapshot);
        assertTrue(count(CACHE_HITS, snapshot) >= 1, "Expected cache hits on repeated loads: " + snapshot);
        assertTrue(count(CACHE_MISSES, snapshot) >= 1, "Expected cache misses on first load: " + snapshot);
        assertEquals(0, count(FAILURES, snapshot), "No transform failures expected: " + snapshot);
        assertTrue(snapshot.contains("\"cacheEnabled\": true") || snapshot.contains("\"cacheEnabled\":true"), snapshot);

        // The original plugin JAR must never be modified.
        assertEquals(before, sha256(fixture.pluginJar), "Original plugin JAR was modified by the agent");
        // Cache files must exist under plugins/ViaPlugin/cache.
        Path cacheDir = fixture.pluginsDir.resolve("ViaPlugin").resolve("cache");
        assertTrue(Files.isDirectory(cacheDir), "Cache directory missing: " + cacheDir);
        long cacheFiles;
        try (var stream = Files.walk(cacheDir)) {
            cacheFiles = stream.filter(p -> p.getFileName().toString().endsWith(".bin")).count();
        }
        assertTrue(cacheFiles >= 1, "Expected at least one cached class file");
        // Agent log exists and mentions activation.
        Path logFile = fixture.pluginsDir.resolve("ViaPlugin").resolve("logs").resolve("agent.log");
        assertTrue(Files.isRegularFile(logFile), "Agent log missing: " + logFile);
        String log = Files.readString(logFile, StandardCharsets.UTF_8);
        assertTrue(log.contains("active for Paper 26.1.2"), log);
        String pack = viaplugin.mapping.MappingEngine.loadBundled().packDigest();
        assertTrue(log.contains("sha256=" + pack), log);
        // No file may escape the plugins directory due to cache keys.
        try (var stream = Files.walk(fixture.pluginsDir)) {
            assertTrue(stream.allMatch(p -> p.toAbsolutePath().normalize().startsWith(fixture.pluginsDir.toAbsolutePath().normalize())));
        }
        Path evidence = Path.of("build/test-results/agentTest/verified-pack.txt");
        Files.createDirectories(evidence.getParent());
        Files.writeString(evidence, pack + "\n" + sha256(Path.of(System.getProperty("viaplugin.agent.jar"))) + "\n");
    }

    private static long count(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        if (m.find()) {
            return Long.parseLong(m.group(1));
        }
        fail("Pattern not found: " + pattern + " in " + text);
        return -1;
    }

    private static String extractSnapshot(String output) {
        int idx = output.indexOf("SNAPSHOT=");
        if (idx < 0) {
            return null;
        }
        int end = output.indexOf("CHILD_OK", idx);
        if (end < 0) {
            end = output.length();
        }
        return output.substring(idx + "SNAPSHOT=".length(), end).trim();
    }

    private ProcessResult runChild(Fixture fixture, boolean withAgent) throws Exception {
        String agentJar = System.getProperty("viaplugin.agent.jar");
        if (agentJar == null || agentJar.isBlank()) {
            agentJar = Path.of("build", "libs", "ViaPlugin.jar").toAbsolutePath().normalize().toString();
        }
        if (!Files.isRegularFile(Path.of(agentJar))) {
            fail("Agent JAR not found: " + agentJar + ". Run `gradlew agentTest` (it depends on shadowJar).");
        }
        String java = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
        if (!Files.isExecutable(Path.of(java))) {
            java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        }
        java.util.List<String> cmd = new java.util.ArrayList<>();
        cmd.add(java);
        cmd.add("-Xmx256m");
        cmd.add("-Dviaplugin.pluginsDir=" + fixture.pluginsDir);
        cmd.add("-Dviaplugin.agent.testLoader=viaplugin.agent.harness.PluginClassLoader");
        cmd.add("-Dviaplugin.serverBuild=74");
        if (withAgent) {
            cmd.add("-javaagent:" + agentJar);
        }
        cmd.add("-cp");
        cmd.add(fixture.harnessJar.toString());
        cmd.add("viaplugin.agent.harness.AgentChildMain");
        cmd.add("--target-jar");
        cmd.add(fixture.targetJar.toString());
        cmd.add("--plugin-jar");
        cmd.add(fixture.pluginJar.toString());
        cmd.add("--mode");
        cmd.add(withAgent ? "with-agent" : "no-agent");
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        boolean finished = process.waitFor(120, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            fail("Child JVM timed out. Command: " + cmd);
        }
        String output;
        try (InputStream in = process.getInputStream()) {
            output = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        if (!finished) {
            process.destroyForcibly();
        }
        return new ProcessResult(process.exitValue(), output);
    }

    private Fixture buildFixture() throws Exception {
        Path pluginsDir = temp.resolve("plugins");
        Path work = temp.resolve("work");
        Files.createDirectories(pluginsDir);
        Files.createDirectories(work);
        Path targetJar = work.resolve("target-26.1.2-sim.jar");
        Path pluginJar = pluginsDir.resolve("legacy-probe.jar");
        buildTargetJar(targetJar);
        buildPluginJar(pluginJar);
        Path harnessJar = buildHarnessJar(work.resolve("agent-harness.jar"));
        return new Fixture(pluginsDir, targetJar, pluginJar, harnessJar);
    }

    private Path buildHarnessJar(Path jarPath) throws Exception {
        Path classesDir = Path.of(AgentIsolationTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path harnessDir = classesDir.resolve("viaplugin").resolve("agent").resolve("harness");
        assertTrue(Files.isDirectory(harnessDir), "Harness classes not found at " + harnessDir);
        java.util.List<Path> classFiles;
        try (var stream = Files.walk(harnessDir)) {
            classFiles = stream.filter(p -> p.getFileName().toString().endsWith(".class")).sorted().toList();
        }
        assertFalse(classFiles.isEmpty(), "No harness class files found");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jarPath))) {
            for (Path classFile : classFiles) {
                String entryName = classesDir.relativize(classFile).toString().replace('\\', '/');
                JarEntry entry = new JarEntry(entryName);
                entry.setTime(0L);
                out.putNextEntry(entry);
                out.write(Files.readAllBytes(classFile));
                out.closeEntry();
            }
        }
        return jarPath;
    }

    private static void buildTargetJar(Path jar) throws IOException {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "net/minecraft/nbt/CompoundTag", null,
                "java/lang/Object", null);
        cw.visitField(Opcodes.ACC_PRIVATE, "value", "Ljava/lang/String;", null, null).visitEnd();
        MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(0, 0);
        ctor.visitEnd();

        MethodVisitor put = cw.visitMethod(Opcodes.ACC_PUBLIC, "putString", "(Ljava/lang/String;Ljava/lang/String;)V", null, null);
        put.visitCode();
        put.visitVarInsn(Opcodes.ALOAD, 0);
        put.visitVarInsn(Opcodes.ALOAD, 2);
        put.visitFieldInsn(Opcodes.PUTFIELD, "net/minecraft/nbt/CompoundTag", "value", "Ljava/lang/String;");
        put.visitInsn(Opcodes.RETURN);
        put.visitMaxs(0, 0);
        put.visitEnd();

        MethodVisitor get = cw.visitMethod(Opcodes.ACC_PUBLIC, "getString", "(Ljava/lang/String;)Ljava/util/Optional;", null, null);
        get.visitCode();
        get.visitVarInsn(Opcodes.ALOAD, 0);
        get.visitFieldInsn(Opcodes.GETFIELD, "net/minecraft/nbt/CompoundTag", "value", "Ljava/lang/String;");
        get.visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/Optional", "ofNullable", "(Ljava/lang/Object;)Ljava/util/Optional;", false);
        get.visitInsn(Opcodes.ARETURN);
        get.visitMaxs(0, 0);
        get.visitEnd();
        cw.visitEnd();

        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            addEntry(out, "net/minecraft/nbt/CompoundTag.class", cw.toByteArray());
        }
    }

    private static void buildPluginJar(Path jar) throws IOException {
        ClassWriter legacy = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        legacy.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "testplugin/LegacyPlugin", null,
                "java/lang/Object", null);
        MethodVisitor run = legacy.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "()Ljava/lang/String;", null, null);
        run.visitCode();
        run.visitTypeInsn(Opcodes.NEW, "net/minecraft/nbt/NBTTagCompound");
        run.visitInsn(Opcodes.DUP);
        run.visitMethodInsn(Opcodes.INVOKESPECIAL, "net/minecraft/nbt/NBTTagCompound", "<init>", "()V", false);
        run.visitVarInsn(Opcodes.ASTORE, 0);
        run.visitVarInsn(Opcodes.ALOAD, 0);
        run.visitLdcInsn("probe");
        run.visitLdcInsn("ok");
        // Spigot-mapped 1.21.11 names: putString -> a, getString -> i on NBTTagCompound.
        run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "net/minecraft/nbt/NBTTagCompound", "a",
                "(Ljava/lang/String;Ljava/lang/String;)V", false);
        run.visitVarInsn(Opcodes.ALOAD, 0);
        run.visitLdcInsn("probe");
        run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "net/minecraft/nbt/NBTTagCompound", "i",
                "(Ljava/lang/String;)Ljava/util/Optional;", false);
        run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/util/Optional", "get", "()Ljava/lang/Object;", false);
        run.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/String");
        run.visitVarInsn(Opcodes.ASTORE, 1);
        run.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        run.visitInsn(Opcodes.DUP);
        run.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "()V", false);
        run.visitLdcInsn("legacy:");
        run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        run.visitVarInsn(Opcodes.ALOAD, 1);
        run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        run.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false);
        run.visitInsn(Opcodes.ARETURN);
        run.visitMaxs(0, 0);
        run.visitEnd();
        legacy.visitEnd();

        ClassWriter reflective = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        reflective.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "testplugin/ReflectivePlugin", null,
                "java/lang/Object", null);
        MethodVisitor rr = reflective.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "()Ljava/lang/String;", null, null);
        rr.visitCode();
        rr.visitLdcInsn("net.minecraft.nbt.NBTTagCompound");
        rr.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Class", "forName", "(Ljava/lang/String;)Ljava/lang/Class;", false);
        rr.visitVarInsn(Opcodes.ASTORE, 0);
        rr.visitVarInsn(Opcodes.ALOAD, 0);
        rr.visitInsn(Opcodes.ICONST_0);
        rr.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Class");
        rr.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getDeclaredConstructor",
                "([Ljava/lang/Class;)Ljava/lang/reflect/Constructor;", false);
        rr.visitInsn(Opcodes.ICONST_0);
        rr.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        rr.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/reflect/Constructor", "newInstance",
                "([Ljava/lang/Object;)Ljava/lang/Object;", false);
        rr.visitInsn(Opcodes.POP);
        rr.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        rr.visitInsn(Opcodes.DUP);
        rr.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "()V", false);
        rr.visitLdcInsn("reflection:");
        rr.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        rr.visitVarInsn(Opcodes.ALOAD, 0);
        rr.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getName", "()Ljava/lang/String;", false);
        rr.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        rr.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false);
        rr.visitInsn(Opcodes.ARETURN);
        rr.visitMaxs(0, 0);
        rr.visitEnd();
        reflective.visitEnd();

        ClassWriter plain = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        plain.visit(Opcodes.V21, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "testplugin/PlainPlugin", null,
                "java/lang/Object", null);
        MethodVisitor pr = plain.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "()Ljava/lang/String;", null, null);
        pr.visitCode();
        pr.visitLdcInsn("plain:ok");
        pr.visitInsn(Opcodes.ARETURN);
        pr.visitMaxs(0, 0);
        pr.visitEnd();
        plain.visitEnd();

        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            addEntry(out, "plugin.yml", "name: LegacyProbe\nversion: '1.0'\nmain: testplugin.LegacyPlugin\n".getBytes(StandardCharsets.UTF_8));
            addEntry(out, "testplugin/LegacyPlugin.class", legacy.toByteArray());
            addEntry(out, "testplugin/ReflectivePlugin.class", reflective.toByteArray());
            addEntry(out, "testplugin/PlainPlugin.class", plain.toByteArray());
        }
    }

    private static void addEntry(JarOutputStream out, String name, byte[] bytes) throws IOException {
        JarEntry entry = new JarEntry(name);
        entry.setTime(0L);
        out.putNextEntry(entry);
        out.write(bytes);
        out.closeEntry();
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(Files.readAllBytes(file)));
    }

    private record Fixture(Path pluginsDir, Path targetJar, Path pluginJar, Path harnessJar) {
    }

    private record ProcessResult(int exitCode, String output) {
    }
}
