package viaplugin.testing;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Level 5 robot end-to-end test on a real isolated Paper 26.1.2 server.
 *
 * <p>Runtime: mineflayer 4.39.1 + minecraft-data 3.120.0 (protocol 775 / Minecraft 26.1.2),
 * installed locally under {@code .cache/tools/vitaminmcp} (the dependency set shipped with
 * VitaminMCP 3.2.3, MIT). The bot logs in, chats, runs a plugin command, walks, places and breaks
 * a block, then quits; the server-side ViaProbeBot plugin records the real server events. After a
 * server restart the harness verifies the plugin's persisted value survived (data save/restore).</p>
 *
 * <p>EULA: requires an existing {@code eula.txt} with {@code eula=true} in the isolated server
 * directory; otherwise SKIPPED (NOT A PASS). The harness never writes eula.txt.</p>
 */
public final class E2eTestMain {
    private static final String[] PROBE_MARKERS = {
            "bot-plugin=ok",
            "bot-join=ok",
            "bot-chat=ok",
            "bot-command=ok",
            "bot-move=ok",
            "bot-place=ok",
            "bot-break=ok",
            "bot-quit=ok",
            "bot-remember=ok"
    };

    private E2eTestMain() {
    }

    public static void main(String[] args) {
        int code = run(args);
        if (code != 0) {
            System.exit(code);
        }
    }

    static int run(String[] args) {
        Map<String, String> opts = parse(args);
        Path projectRoot = Path.of(opts.getOrDefault("project-root", ".")).toAbsolutePath().normalize();
        int timeoutSeconds = Integer.parseInt(opts.getOrDefault("timeout-seconds", "180"));
        Path resultsDir = projectRoot.resolve("build/test-results/e2e");
        Path logDir = resultsDir.resolve("logs");
        Path serverDir = projectRoot.resolve("test-fixtures/servers/e2e-c").normalize();
        int port = 25580;
        String remember = "e2e-persist-1";
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("level", "e2e");
        summary.put("harness", "viaplugin.testing.E2eTestMain");
        summary.put("botRuntime", "mineflayer 4.39.1 / minecraft-data 3.120.0 (protocol 775, Minecraft 26.1.2)");
        summary.put("timestamp", TestSupport.timestamp());
        summary.put("projectRoot", projectRoot.toString());

        if (!TestSupport.eulaAccepted(serverDir)) {
            return skip(resultsDir, summary, "NOT A PASS — isolated server directory does not contain eula.txt with eula=true; no server or bot started.");
        }
        Path node = findNode();
        if (node == null) {
            return skip(resultsDir, summary, "Node.js not found (set VIAPLUGIN_NODE or put node on PATH); no server or bot started.");
        }
        Path mineflayer = projectRoot.resolve(".cache/tools/vitaminmcp/node_modules/mineflayer");
        if (System.getenv("VIAPLUGIN_MINEFLAYER_PATH") != null && !System.getenv("VIAPLUGIN_MINEFLAYER_PATH").isBlank()) {
            mineflayer = Path.of(System.getenv("VIAPLUGIN_MINEFLAYER_PATH")).toAbsolutePath().normalize();
        }
        if (!Files.isDirectory(mineflayer)) {
            return skip(resultsDir, summary, "mineflayer dependency not installed at " + mineflayer
                    + " (run the local bot dependency setup; no server or bot started).");
        }
        Path botScript = projectRoot.resolve("tools/e2e/bot-e2e.mjs");
        Path probeJar = projectRoot.resolve("test-fixtures/e2e-probes/bot-probe.jar");
        Path viaJar = projectRoot.resolve("build/libs/ViaPlugin.jar");
        Path bootstrapDir = projectRoot.resolve(".cache/paper-bootstrap-26.1.2");
        if (!Files.isRegularFile(botScript) || !Files.isRegularFile(probeJar) || !Files.isRegularFile(viaJar)
                || !Files.isRegularFile(bootstrapDir.resolve("paper.jar"))) {
            return skip(resultsDir, summary, "E2E prerequisites missing (bot script, bot-probe.jar, ViaPlugin.jar or Paper bootstrap).");
        }

        List<Map<String, Object>> checks = new ArrayList<>();
        List<String> botOutput1 = new ArrayList<>();
        List<String> console1 = new ArrayList<>();
        List<String> console2 = new ArrayList<>();
        try {
            prepareServerDir(projectRoot, serverDir, bootstrapDir, viaJar, probeJar);

            // ---- Run 1: bot login/chat/command/move/place/break/quit + write persisted state ----
            ServerRun run1 = startServer(serverDir, viaJar, projectRoot, port, timeoutSeconds);
            boolean started1 = run1.started;
            checks.add(check("run1-server-started", started1, "Done marker=" + started1 + " after " + run1.startupMs + " ms"));
            if (started1) {
                Thread.sleep(1200);
                ProcessBuilder botPb = new ProcessBuilder(node.toString(), botScript.toString(),
                        "--port", String.valueOf(port), "--username", "ViaBot", "--remember", remember);
                botPb.directory(projectRoot.toFile());
                botPb.redirectErrorStream(true);
                botPb.environment().put("VIAPLUGIN_MINEFLAYER_PATH", mineflayer.toString());
                Process bot = botPb.start();
                Thread botReader = new Thread(() -> {
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(bot.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            synchronized (botOutput1) {
                                botOutput1.add(line);
                            }
                        }
                    } catch (IOException ignored) {
                        // stream closed
                    }
                }, "viaplugin-bot-output");
                botReader.setDaemon(true);
                botReader.start();
                boolean botDone = bot.waitFor(70, TimeUnit.SECONDS);
                if (!botDone) {
                    destroyTree(bot);
                } else {
                    botReader.join(3000);
                }
                String botText = String.join("\n", botOutput1);
                checks.add(check("run1-bot-process", botDone && bot.exitValue() == 0, "exit=" + (botDone ? bot.exitValue() : "TIMEOUT") + " outputHasDone=" + botText.contains("BOT_E2E_DONE")));
                checks.add(check("run1-bot-client-sequence", botText.contains("BOT_E2E_DONE") && !botText.contains("BOT_E2E_FAIL"),
                        "tail=" + TestSupport.truncate(botText.replace('\n', ' '), 500)));
                Thread.sleep(1200);
                send(run1.process, "stop");
                if (!run1.process.waitFor(60, TimeUnit.SECONDS)) {
                    destroyTree(run1.process);
                }
            } else {
                destroyTree(run1.process);
            }
            run1.reader.join(4000);
            console1.addAll(run1.lines);
            Files.createDirectories(logDir);
            Files.writeString(logDir.resolve("run1-server.log"), String.join(System.lineSeparator(), console1), StandardCharsets.UTF_8);
            Files.writeString(logDir.resolve("run1-bot.log"), String.join(System.lineSeparator(), botOutput1), StandardCharsets.UTF_8);
            String text1 = String.join("\n", console1);
            for (String marker : PROBE_MARKERS) {
                checks.add(check("run1-" + marker, text1.contains("[VIAPLUGIN-PROBE] " + marker), "marker=" + marker));
            }

            // ---- Run 2: restart and verify persisted plugin data survives ----
            ServerRun run2 = startServer(serverDir, viaJar, projectRoot, port, timeoutSeconds);
            if (run2.started) {
                Thread.sleep(1200);
                send(run2.process, "stop");
                if (!run2.process.waitFor(60, TimeUnit.SECONDS)) {
                    destroyTree(run2.process);
                }
            } else {
                destroyTree(run2.process);
            }
            run2.reader.join(4000);
            console2.addAll(run2.lines);
            Files.writeString(logDir.resolve("run2-server.log"), String.join(System.lineSeparator(), console2), StandardCharsets.UTF_8);
            String text2 = String.join("\n", console2);
            checks.add(check("run2-server-restarted", run2.started, "Done marker=" + run2.started + " after " + run2.startupMs + " ms"));
            checks.add(check("run2-data-persistence", text2.contains("[VIAPLUGIN-PROBE] bot-persist=" + remember),
                    "persisted marker=" + remember));
            checks.add(check("run2-viaplugin-loaded", text2.contains("[ViaPlugin] ViaPlugin " + viaplugin.core.ViaConstants.VERSION + " plugin enabled"),
                    "ViaPlugin enabled after restart"));

            boolean allPass = checks.stream().allMatch(c -> "PASS".equals(c.get("status")));
            boolean skipped = checks.stream().anyMatch(c -> "SKIPPED".equals(c.get("status")));
            summary.put("status", allPass ? "PASS" : (skipped ? "SKIPPED" : "FAIL"));
            summary.put("eulaConsent", true);
            summary.put("serverVersion", "26.1.2");
            summary.put("serverDir", serverDir.toString());
            summary.put("port", port);
            summary.put("checks", checks);
            summary.put("logs", Map.of("run1Server", logDir.resolve("run1-server.log").toString(),
                    "run1Bot", logDir.resolve("run1-bot.log").toString(),
                    "run2Server", logDir.resolve("run2-server.log").toString()));
            summary.put("note", "mineflayer bot connects to isolated Paper 26.1.2 (protocol 775). Not a substitute for client rendering/GUI coverage; GUI/container clicks are not exercised by this run.");
            writeSummary(resultsDir, summary);
            System.out.println("e2eTest: status=" + summary.get("status") + " checks=" + checks.size()
                    + " viaPlugin=" + viaJar.getFileName() + " logDir=" + logDir);
            for (Map<String, Object> c : checks) {
                System.out.println("  " + c.get("id") + " : " + c.get("status") + " " + c.get("detail"));
            }
            return allPass ? 0 : 1;
        } catch (Exception e) {
            summary.put("status", "FAIL");
            summary.put("reason", e.getClass().getSimpleName() + ": " + e.getMessage());
            summary.put("stackTrace", TestSupport.stackTrace(e));
            summary.put("checks", checks);
            writeSummary(resultsDir, summary);
            System.err.println("e2eTest: FAIL " + e);
            e.printStackTrace();
            return 1;
        }
    }

    private static int skip(Path resultsDir, Map<String, Object> summary, String reason) {
        summary.put("status", "SKIPPED");
        summary.put("eulaConsent", false);
        summary.put("reason", reason);
        writeSummary(resultsDir, summary);
        System.out.println("e2eTest: SKIPPED (NOT A PASS): " + reason);
        return 0;
    }

    private static void writeSummary(Path resultsDir, Map<String, Object> summary) {
        try {
            Files.createDirectories(resultsDir);
            Files.writeString(resultsDir.resolve("summary.json"), TestSupport.toJson(summary), StandardCharsets.UTF_8);
            StringBuilder md = new StringBuilder();
            md.append("# ViaPlugin E2E (robot) summary\n\n");
            md.append("- Status: **").append(summary.get("status")).append("**\n");
            md.append("- Bot runtime: ").append(summary.get("botRuntime")).append("\n");
            if (summary.get("reason") != null) {
                md.append("- Reason: ").append(summary.get("reason")).append("\n");
            }
            md.append("\n## Checks\n\n| Check | Status | Details |\n|---|---|---|\n");
            if (summary.get("checks") instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m) {
                        md.append("| ").append(m.get("id")).append(" | ").append(m.get("status")).append(" | ")
                                .append(String.valueOf(m.get("detail")).replace("|", "\\|").replace("\n", " ")).append(" |\n");
                    }
                }
            }
            Files.writeString(resultsDir.resolve("summary.md"), md.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("Failed to write E2E summary: " + e);
        }
    }

    private static Map<String, Object> check(String id, boolean ok, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("status", ok ? "PASS" : "FAIL");
        m.put("detail", detail == null ? "" : detail);
        return m;
    }

    static Path findNode() {
        String env = System.getenv("VIAPLUGIN_NODE");
        if (env != null && !env.isBlank()) {
            Path p = Path.of(env).toAbsolutePath().normalize();
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        // Optional repository-local Node.js install (git-ignored); set VIAPLUGIN_NODE for other locations.
        for (String rel : new String[]{"node/bin/node.exe", "node/bin/node", "node/node.exe", "node/node"}) {
            Path local = Path.of(".cache/tools", rel).toAbsolutePath().normalize();
            if (Files.isRegularFile(local)) {
                return local;
            }
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            for (String dir : pathEnv.split(Pattern.quote(java.io.File.pathSeparator))) {
                for (String name : new String[]{"node.exe", "node"}) {
                    Path candidate = Path.of(dir, name);
                    if (Files.isRegularFile(candidate)) {
                        return candidate.toAbsolutePath().normalize();
                    }
                }
            }
        }
        return null;
    }

    private static void prepareServerDir(Path projectRoot, Path serverDir, Path bootstrapDir, Path viaJar, Path probeJar) throws IOException {
        Files.createDirectories(serverDir);
        copyIfNeeded(bootstrapDir.resolve("paper.jar"), serverDir.resolve("paper.jar"));
        for (String dir : new String[]{"versions", "libraries", "cache"}) {
            Path src = bootstrapDir.resolve(dir);
            if (Files.isDirectory(src)) {
                copyTreeIfNeeded(src, serverDir.resolve(dir));
            }
        }
        String props = "# ViaPlugin robot E2E isolated test server\n"
                + "server-ip=127.0.0.1\n"
                + "server-port=25580\n"
                + "online-mode=false\n"
                + "motd=ViaPlugin robot E2E test server\n"
                + "level-name=world\n"
                + "level-type=minecraft\\:flat\n"
                + "spawn-protection=0\n"
                + "max-players=4\n"
                + "view-distance=4\n"
                + "simulation-distance=4\n"
                + "enable-rcon=false\n"
                + "enable-query=false\n"
                + "allow-nether=false\n"
                + "generate-structures=false\n"
                + "spawn-animals=false\n"
                + "spawn-monsters=false\n"
                + "spawn-npcs=false\n"
                + "difficulty=peaceful\n"
                + "pause-when-empty-seconds=-1\n";
        Files.writeString(serverDir.resolve("server.properties"), props, StandardCharsets.UTF_8);

        Path pluginsDir = serverDir.resolve("plugins");
        Files.createDirectories(pluginsDir);
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(pluginsDir, "*.jar")) {
            for (Path stale : ds) {
                Files.deleteIfExists(stale);
            }
        }
        Files.copy(viaJar, pluginsDir.resolve("ViaPlugin.jar"), StandardCopyOption.REPLACE_EXISTING);
        Files.copy(probeJar, pluginsDir.resolve("bot-probe.jar"), StandardCopyOption.REPLACE_EXISTING);
        // Deploy the legacy fixtures (not incompatible-missing, which is expected to fail).
        Path built = projectRoot.resolve("test-fixtures/plugins-built");
        for (String name : new String[]{"modern-baseline.jar", "legacy-1.21.11-nms.jar", "legacy-1.21.8-nms.jar",
                "legacy-reflection.jar", "legacy-api.jar"}) {
            Path jar = built.resolve(name);
            if (Files.isRegularFile(jar)) {
                Files.copy(jar, pluginsDir.resolve(name), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        // On the very first run (no marker yet), clear the bot probe's previous persisted state.
        Path stateDir = pluginsDir.resolve("ViaProbeBot");
        Path marker = serverDir.resolve(".e2e-prepared");
        if (!Files.exists(marker)) {
            if (Files.isDirectory(stateDir)) {
                try (var stream = Files.walk(stateDir)) {
                    for (Path p : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(p);
                    }
                }
            }
            Files.writeString(marker, rememberMarker(), StandardCharsets.UTF_8);
            Path world = serverDir.resolve("world");
            if (Files.isDirectory(world)) {
                try (var stream = Files.walk(world)) {
                    for (Path p : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(p);
                    }
                }
            }
        }
    }

    private static String rememberMarker() {
        return "e2e-prepared";
    }

    private static ServerRun startServer(Path serverDir, Path viaJar, Path projectRoot, int port, int timeoutSeconds) throws Exception {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString());
        cmd.add("-Xms1G");
        cmd.add("-Xmx2G");
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-Dstdout.encoding=UTF-8");
        cmd.add("-Dstderr.encoding=UTF-8");
        cmd.add("-javaagent:" + viaJar.toAbsolutePath());
        cmd.add("-jar");
        cmd.add(serverDir.resolve("paper.jar").toAbsolutePath().toString());
        cmd.add("nogui");
        Process process = new ProcessBuilder(cmd).directory(serverDir.toFile()).redirectErrorStream(true).start();
        List<String> lines = new ArrayList<>();
        AtomicBoolean done = new AtomicBoolean(false);
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        long start = System.nanoTime();
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    synchronized (lines) {
                        lines.add(line);
                    }
                    if (line.contains("Done (") && done.compareAndSet(false, true)) {
                        latch.countDown();
                    }
                }
            } catch (IOException ignored) {
                // stream closed
            } finally {
                latch.countDown();
            }
        }, "viaplugin-e2e-console");
        reader.setDaemon(true);
        reader.start();
        long deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (latch.await(200, TimeUnit.MILLISECONDS)) {
                break;
            }
            if (!process.isAlive()) {
                break;
            }
        }
        long startupMs = (System.nanoTime() - start) / 1_000_000L;
        return new ServerRun(process, reader, lines, done.get(), startupMs);
    }

    private static void send(Process process, String command) {
        try {
            OutputStream out = process.getOutputStream();
            out.write((command + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException ignored) {
            // server may have exited
        }
    }

    private static void destroyTree(Process process) {
        if (process == null) {
            return;
        }
        try {
            process.toHandle().descendants().forEach(h -> {
                try {
                    h.destroyForcibly();
                } catch (Exception ignored) {
                    // ignore
                }
            });
            process.destroyForcibly();
        } catch (Exception ignored) {
            // ignore
        }
    }

    private static void copyIfNeeded(Path src, Path dst) throws IOException {
        if (!Files.isRegularFile(src)) {
            return;
        }
        if (Files.isRegularFile(dst) && Files.size(dst) == Files.size(src)) {
            return;
        }
        Files.createDirectories(dst.getParent());
        Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void copyTreeIfNeeded(Path srcDir, Path dstDir) throws IOException {
        Files.createDirectories(dstDir);
        try (var stream = Files.walk(srcDir)) {
            for (Path src : (Iterable<Path>) stream::iterator) {
                Path rel = srcDir.relativize(src);
                Path dst = dstDir.resolve(rel);
                if (Files.isDirectory(src)) {
                    Files.createDirectories(dst);
                } else {
                    copyIfNeeded(src, dst);
                }
            }
        }
    }

    private static Map<String, String> parse(String[] args) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < args.length; i += 2) {
            map.put(args[i].replaceFirst("^--", ""), args[i + 1]);
        }
        return map;
    }

    private record ServerRun(Process process, Thread reader, List<String> lines, boolean started, long startupMs) {
    }
}
