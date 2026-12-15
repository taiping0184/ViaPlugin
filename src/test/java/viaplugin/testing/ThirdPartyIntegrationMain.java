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
 * Real Paper integration runner for the ten pinned third-party open-source plugins in
 * {@code test-fixtures/plugins-thirdparty/}. It starts an isolated server, deploys all jars,
 * sends console commands that exercise real plugin commands, records the complete console
 * log, and writes a machine-readable summary.
 *
 * <p>EULA: this runner only proceeds when the isolated server directory already contains an
 * {@code eula.txt} with {@code eula=true}. That file is created by the operator after the user
 * authorised EULA acceptance for the isolated test environment; the runner never creates or
 * modifies it. Without it the run is SKIPPED (NOT A PASS).</p>
 *
 * <p>Groups: {@code TB} = Paper 26.1.2 without ViaPlugin; {@code TC} = Paper 26.1.2 with
 * ViaPlugin (javaagent + plugin); {@code TA} = Paper 1.21.11 without ViaPlugin (native baseline).</p>
 */
public final class ThirdPartyIntegrationMain {
    private static final Pattern COLOR = Pattern.compile("§[0-9a-fk-orxA-FK-ORX]|\\x1B\\[[0-9;]*m");
    private static final String[] COMMAND_PROBES = {
            "plugins",
            "version",
            "viaversion",
            "viaversion list",
            "papi version",
            "chunky help",
            "skript info",
            "viaprobe",
            "tab",
            "vault-info",
            "worldedit version",
            "worldedit help",
            "skinsrestorer help",
            "chunky world world",
            "chunky center 0 0",
            "chunky radius 32",
            "chunky start"
    };

    private ThirdPartyIntegrationMain() {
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
        String group = opts.getOrDefault("group", "TC").toUpperCase(Locale.ROOT);
        int timeoutSeconds = Integer.parseInt(opts.getOrDefault("timeout-seconds", "180"));
        String suffix = switch (group) {
            case "TB" -> "b";
            case "TC" -> "c";
            case "TA" -> "a";
            default -> null;
        };
        if (suffix == null) {
            System.err.println("Unknown group: " + group + " (expected TB, TC or TA)");
            return 2;
        }
        boolean useVia = group.equals("TC");
        String mcVersion = group.equals("TA") ? "1.21.11" : "26.1.2";
        String bootstrapRel = group.equals("TA") ? ".cache/paper-bootstrap-1.21.11" : ".cache/paper-bootstrap-26.1.2";
        int port = switch (group) {
            case "TB" -> 25577;
            case "TC" -> 25578;
            default -> 25579;
        };
        Path serverDir = projectRoot.resolve("test-fixtures/servers/thirdparty-" + suffix).normalize();
        Path resultsDir = projectRoot.resolve("build/test-results/thirdparty");
        Path logDir = resultsDir.resolve("logs");
        Path viaJar = projectRoot.resolve("build/libs/ViaPlugin.jar");
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("level", "thirdparty-integration");
        summary.put("harness", "viaplugin.testing.ThirdPartyIntegrationMain");
        summary.put("group", group);
        summary.put("serverVersion", mcVersion);
        summary.put("viaPlugin", useVia);
        summary.put("timestamp", TestSupport.timestamp());
        summary.put("projectRoot", projectRoot.toString());

        // EULA gate: only an existing isolated eula.txt with eula=true is accepted.
        if (!TestSupport.eulaAccepted(serverDir)) {
            summary.put("status", "SKIPPED");
            summary.put("eulaConsent", false);
            summary.put("reason", "NOT A PASS — isolated server directory does not contain eula.txt with eula=true; no server started.");
            writeSummary(resultsDir, group, summary, null);
            System.out.println("thirdPartyTest: SKIPPED (NOT A PASS): eula.txt with eula=true missing in " + serverDir);
            return 0;
        }

        try {
            Path bootstrapDir = projectRoot.resolve(bootstrapRel).normalize();
            Path bootstrapJar = bootstrapDir.resolve("paper.jar");
            if (!Files.isRegularFile(bootstrapJar)) {
                summary.put("status", "SKIPPED");
                summary.put("eulaConsent", true);
                summary.put("reason", "Paper bootstrap missing at " + bootstrapDir);
                writeSummary(resultsDir, group, summary, null);
                System.out.println("thirdPartyTest: SKIPPED: bootstrap missing " + bootstrapDir);
                return 0;
            }
            if (useVia && !Files.isRegularFile(viaJar)) {
                summary.put("status", "FAIL");
                summary.put("reason", "build/libs/ViaPlugin.jar is missing");
                writeSummary(resultsDir, group, summary, null);
                System.out.println("thirdPartyTest: FAIL: missing " + viaJar);
                return 1;
            }
            List<Path> thirdPartyJars = listJars(projectRoot.resolve("test-fixtures/plugins-thirdparty"));
            List<Path> probeJars = listJars(projectRoot.resolve("test-fixtures/thirdparty-probes"));
            if (thirdPartyJars.isEmpty()) {
                summary.put("status", "SKIPPED");
                summary.put("reason", "No third-party plugin jars found");
                writeSummary(resultsDir, group, summary, null);
                System.out.println("thirdPartyTest: SKIPPED: no third-party jars");
                return 0;
            }
            summary.put("pluginsDeployed", thirdPartyJars.stream().map(p -> p.getFileName().toString()).toList());
            summary.put("probeJarsDeployed", probeJars.stream().map(p -> p.getFileName().toString()).toList());

            prepareServerDir(serverDir, bootstrapDir, useVia ? viaJar : null, thirdPartyJars, probeJars);
            // Keep the pinned SkinsRestorer fixture at its manifest version across restarts.
            Path noUpdate = serverDir.resolve("plugins/SkinsRestorer/noautoupdate.txt");
            Files.createDirectories(noUpdate.getParent());
            if (!Files.exists(noUpdate)) Files.createFile(noUpdate);
            prepareSkriptProbe(serverDir);

            long startNanos = System.nanoTime();
            List<String> cmd = buildLaunchCommand(serverDir, useVia ? viaJar : null, group);
            long logStart = TestSupport.agentLogSize(serverDir);
            Process process = new ProcessBuilder(cmd).directory(serverDir.toFile()).redirectErrorStream(true).start();
            List<String> consoleLines = new ArrayList<>();
            AtomicBoolean doneSeen = new AtomicBoolean(false);
            java.util.concurrent.CountDownLatch doneLatch = new java.util.concurrent.CountDownLatch(1);
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        synchronized (consoleLines) {
                            consoleLines.add(line);
                        }
                        if (line.contains("Done (") && doneSeen.compareAndSet(false, true)) {
                            doneLatch.countDown();
                        }
                    }
                } catch (IOException ignored) {
                    // stream closed during shutdown
                } finally {
                    doneLatch.countDown();
                }
            }, "viaplugin-thirdparty-console-" + group);
            reader.setDaemon(true);
            reader.start();

            boolean started = false;
            long deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000L;
            while (System.nanoTime() < deadline) {
                if (doneLatch.await(200, TimeUnit.MILLISECONDS)) {
                    break;
                }
                if (!process.isAlive()) {
                    break;
                }
            }
            started = doneSeen.get();
            long startupMs = (System.nanoTime() - startNanos) / 1_000_000L;

            if (started) {
                // Let all plugins finish enabling before probing commands.
                Thread.sleep(1500);
                if (useVia) {
                    send(process, "viaplugin scan");
                    Thread.sleep(1200);
                    send(process, "viaplugin list");
                    Thread.sleep(800);
                    send(process, "viaplugin report");
                    Thread.sleep(800);
                }
                for (String command : COMMAND_PROBES) {
                    send(process, command);
                    Thread.sleep(700);
                }
                // Give the Chunky console-requested generation a moment, then probe progress and cancel.
                Thread.sleep(5000);
                send(process, "chunky progress");
                Thread.sleep(800);
                send(process, "chunky cancel");
                Thread.sleep(500);
                if ("1".equals(System.getenv("VIAPLUGIN_TAB_PAIR"))) {
                    Files.createDirectories(logDir);
                    Path botLog = logDir.resolve("tab-pair-" + group + ".log");
                    Path node = E2eTestMain.findNode();
                    if (node == null) summary.put("tabPair", "SKIPPED");
                    else {
                        Process bot = new ProcessBuilder(node.toString(), "tools/e2e/tab-pair.mjs",
                                String.valueOf(port), mcVersion).directory(projectRoot.toFile())
                                .redirectErrorStream(true).redirectOutput(botLog.toFile()).start();
                        if (!bot.waitFor(45, TimeUnit.SECONDS)) destroyTree(bot);
                        summary.put("tabPair", !bot.isAlive() && bot.exitValue() == 0 ? "PASS" : "FAIL");
                    }
                }
                Path jcmd = Path.of(System.getProperty("java.home"), "bin",
                        System.getProperty("os.name").startsWith("Windows") ? "jcmd.exe" : "jcmd");
                if (Files.isRegularFile(jcmd)) {
                    Files.createDirectories(logDir);
                    Process heap = new ProcessBuilder(jcmd.toString(), Long.toString(process.pid()), "GC.heap_info")
                            .redirectErrorStream(true).redirectOutput(logDir.resolve("heap-" + group + ".txt").toFile()).start();
                    if (!heap.waitFor(10, TimeUnit.SECONDS)) destroyTree(heap);
                }
                send(process, "tps");
                send(process, "mspt");
                Thread.sleep(900);
                process.info().totalCpuDuration().ifPresent(cpu -> summary.put("processCpuMs", cpu.toMillis()));
                send(process, "stop");
                if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                    destroyTree(process);
                }
            } else {
                destroyTree(process);
            }
            // Drain remaining output.
            reader.join(5000);
            String exit = process.isAlive() ? "TIMEOUT" : String.valueOf(process.exitValue());

            List<String> snapshot;
            synchronized (consoleLines) {
                snapshot = new ArrayList<>(consoleLines);
            }
            Files.createDirectories(logDir);
            Path logFile = logDir.resolve("thirdparty-" + suffix + ".log");
            Files.writeString(logFile, String.join(System.lineSeparator(), snapshot), StandardCharsets.UTF_8);

            List<Map<String, Object>> pluginStates = analyzePlugins(snapshot, thirdPartyJars, useVia);
            List<Map<String, Object>> probeResults = analyzeProbes(snapshot);
            List<Map<String, Object>> functionalChecks = evaluateFunctionalChecks(snapshot);
            List<String> knownIssues = collectKnownIssues(snapshot);
            List<String> errors = collectErrors(snapshot);
            summary.put("status", completed(started, exit, functionalChecks) ? "COMPLETED" : "FAIL");
            if (useVia) {
                summary.put("mappingSha256", TestSupport.newPackDigest(serverDir, logStart));
                summary.put("agentSha256", TestSupport.sha256(viaJar));
            }
            if ("FAIL".equals(summary.get("tabPair"))) summary.put("status", "FAIL");
            summary.put("serverStarted", started);
            summary.put("startupMs", startupMs);
            summary.put("serverExitCode", exit);
            summary.put("consoleLog", logFile.toString());
            summary.put("consoleLines", snapshot.size());
            summary.put("pluginStates", pluginStates);
            summary.put("probeResults", probeResults);
            summary.put("functionalChecks", functionalChecks);
            summary.put("knownIssues", knownIssues);
            summary.put("runtimeVerificationNote", "Command/probe checks exercise real plugin commands and APIs on a real Paper server; they are not a full gameplay/client protocol verification. Check knownIssues.");
            summary.put("errorsObserved", errors);
            summary.put("commandProbes", COMMAND_PROBES);
            summary.put("note", "COMPLETED means the server started, all functional checks passed and the server exited cleanly; inspect pluginStates/errorsObserved and command outputs for actual compatibility. Not every command is expected to be recognised by every plugin.");

            writeSummary(resultsDir, group, summary, snapshot);
            System.out.println("thirdPartyTest [" + group + "]: status=" + summary.get("status") + " started=" + started
                    + " exit=" + exit + " log=" + logFile);
            for (Map<String, Object> ps : pluginStates) {
                System.out.println("  " + ps.get("jar") + " : " + ps.get("state") + " " + ps.get("note"));
            }
            for (Map<String, Object> pr : probeResults) {
                System.out.println("  probe " + pr.get("probe") + " : " + pr.get("status") + " " + pr.get("detail"));
            }
            for (Map<String, Object> fc : functionalChecks) {
                System.out.println("  check " + fc.get("id") + " : " + fc.get("status"));
            }
            for (String issue : knownIssues) {
                System.out.println("  knownIssue: " + issue);
            }
            System.out.println("  errors=" + errors.size() + " (see summary)");
            return "COMPLETED".equals(summary.get("status")) ? 0 : 1;
        } catch (Exception e) {
            summary.put("status", "FAIL");
            summary.put("reason", e.getClass().getSimpleName() + ": " + e.getMessage());
            summary.put("stackTrace", TestSupport.stackTrace(e));
            writeSummary(resultsDir, group, summary, null);
            System.err.println("thirdPartyTest: FAIL " + e);
            e.printStackTrace();
            return 1;
        }
    }

    private static List<Path> listJars(Path dir) {
        List<Path> result = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return result;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.jar")) {
            for (Path p : ds) {
                if (Files.isRegularFile(p)) {
                    result.add(p.toAbsolutePath().normalize());
                }
            }
        } catch (IOException ignored) {
            // empty
        }
        result.sort((a, b) -> a.getFileName().toString().compareToIgnoreCase(b.getFileName().toString()));
        return result;
    }

    private static void prepareServerDir(Path serverDir, Path bootstrapDir, Path viaJar, List<Path> pluginJars,
                                         List<Path> probeJars) throws IOException {
        Files.createDirectories(serverDir);
        copyIfNeeded(bootstrapDir.resolve("paper.jar"), serverDir.resolve("paper.jar"));
        for (String name : new String[]{"versions", "libraries", "cache"}) {
            Path src = bootstrapDir.resolve(name);
            if (Files.isDirectory(src)) {
                copyTreeIfNeeded(src, serverDir.resolve(name));
            }
        }
        StringBuilder props = new StringBuilder();
        props.append("# Third-party integration test server (isolated)\n");
        props.append("server-ip=127.0.0.1\n");
        props.append("server-port=").append(serverDir.getFileName().toString().endsWith("-a") ? 25579
                : serverDir.getFileName().toString().endsWith("-b") ? 25577 : 25578).append('\n');
        props.append("online-mode=false\n");
        props.append("motd=ViaPlugin third-party test server\n");
        props.append("level-name=world\n");
        props.append("level-type=minecraft\\:flat\n");
        props.append("spawn-protection=0\n");
        props.append("max-players=4\n");
        props.append("view-distance=4\n");
        props.append("simulation-distance=4\n");
        props.append("enable-rcon=false\n");
        props.append("enable-query=false\n");
        props.append("allow-nether=false\n");
        props.append("generate-structures=false\n");
        props.append("spawn-animals=false\n");
        props.append("spawn-monsters=false\n");
        props.append("spawn-npcs=false\n");
        props.append("difficulty=peaceful\n");
        props.append("pause-when-empty-seconds=-1\n");
        Files.writeString(serverDir.resolve("server.properties"), props.toString(), StandardCharsets.UTF_8);

        Path pluginsDir = serverDir.resolve("plugins");
        Files.createDirectories(pluginsDir);
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(pluginsDir, "*.jar")) {
            for (Path stale : ds) {
                Files.deleteIfExists(stale);
            }
        }
        if (viaJar != null) {
            Files.copy(viaJar, pluginsDir.resolve("ViaPlugin.jar"), StandardCopyOption.REPLACE_EXISTING);
        }
        for (Path jar : pluginJars) {
            Files.copy(jar, pluginsDir.resolve(jar.getFileName().toString()), StandardCopyOption.REPLACE_EXISTING);
        }
        for (Path jar : probeJars) {
            Files.copy(jar, pluginsDir.resolve(jar.getFileName().toString()), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void prepareSkriptProbe(Path serverDir) throws IOException {
        Path scriptsDir = serverDir.resolve("plugins").resolve("Skript").resolve("scripts");
        Files.createDirectories(scriptsDir);
        String script = """
                command /viaprobe:
                    trigger:
                        send "[VIAPLUGIN-PROBE] skript-probe=ok" to console
                """;
        Files.writeString(scriptsDir.resolve("viaprobe.sk"), script, StandardCharsets.UTF_8);
    }

    private static List<Map<String, Object>> analyzeProbes(List<String> lines) {
        List<Map<String, Object>> results = new ArrayList<>();
        Pattern marker = Pattern.compile("\\[VIAPLUGIN-PROBE]\\s+([A-Za-z0-9_.-]+)=(.*)$");
        for (String line : lines) {
            String clean = COLOR.matcher(line).replaceAll("");
            java.util.regex.Matcher m = marker.matcher(clean);
            if (m.find()) {
                String probe = m.group(1);
                String detail = m.group(2);
                if (probe.contains("worldedit") || probe.contains("skript")) {
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("probe", probe);
                    r.put("status", detail.startsWith("ok") ? "OK" : "FAIL");
                    r.put("detail", detail.length() > 300 ? detail.substring(0, 300) + "..." : detail);
                    results.add(r);
                }
            }
        }
        return results;
    }

    private static List<String> buildLaunchCommand(Path serverDir, Path viaJar, String group) {
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString());
        cmd.add("-Xms1G");
        cmd.add("-Xmx2G");
        if ("1".equals(System.getenv("VIAPLUGIN_TAB_PAIR"))) {
            cmd.add("-Xlog:exceptions=info:file=logs/tab-exceptions.log:uptime:filecount=2,filesize=24M");
        }
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-Dstdout.encoding=UTF-8");
        cmd.add("-Dstderr.encoding=UTF-8");
        cmd.add("-Dviaplugin.test.group=" + group);
        if (viaJar != null) {
            cmd.add("-javaagent:" + viaJar.toAbsolutePath());
        }
        cmd.add("-jar");
        cmd.add(serverDir.resolve("paper.jar").toAbsolutePath().toString());
        cmd.add("nogui");
        return cmd;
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

    private static List<Map<String, Object>> analyzePlugins(List<String> lines, List<Path> jars, boolean useVia) {
        List<Map<String, Object>> states = new ArrayList<>();
        String text = COLOR.matcher(String.join("\n", lines)).replaceAll("");
        for (Path jar : jars) {
            String file = jar.getFileName().toString();
            String base = file.replace(".jar", "");
            String expectedName = switch (base) {
                case "worldedit-bukkit-7.4.2" -> "WorldEdit";
                case "VaultUnlocked-2.17.0" -> "Vault";
                default -> base.substring(0, base.lastIndexOf('-') > 0 ? base.lastIndexOf('-') : base.length());
            };
            String state = "UNKNOWN";
            String note = "";
            boolean loadFailed = text.contains("Could not load plugin '" + file + "'")
                    || text.contains("Could not load plugin \"" + file + "\"");
            boolean enabled = Pattern.compile("\\[?" + Pattern.quote(expectedName) + "\\]? Enabling " + Pattern.quote(expectedName) + "\\b")
                    .matcher(text).find() || text.contains("Enabling " + expectedName + " v");
            boolean enableError = text.contains("Error occurred while enabling " + expectedName)
                    || text.contains("Error occurred while enabling " + expectedName + " ");
            if (loadFailed) {
                state = "LOAD_FAILED";
                note = "Paper reported Could not load plugin '" + file + "'";
            } else if (enableError) {
                state = "ENABLE_ERROR";
                note = "Paper reported Error occurred while enabling " + expectedName;
            } else if (enabled) {
                state = "ENABLED";
            } else if (text.contains("Disabling " + expectedName)) {
                state = "DISABLED";
            }
            Map<String, Object> ps = new LinkedHashMap<>();
            ps.put("jar", file);
            ps.put("pluginName", expectedName);
            ps.put("state", state);
            ps.put("note", note);
            states.add(ps);
        }
        return states;
    }

    static boolean completed(boolean started, String exit, List<Map<String, Object>> checks) {
        return started && "0".equals(exit) && !checks.isEmpty()
                && checks.stream().allMatch(check -> "PASS".equals(check.get("status")));
    }

    static List<Map<String, Object>> evaluateFunctionalChecks(List<String> lines) {
        String text = COLOR.matcher(String.join("\n", lines)).replaceAll("");
        List<Map<String, Object>> checks = new ArrayList<>();
        check(checks, "viaversion-command", text.contains("ViaVersion 5.7.2") && text.contains("Commands:"));
        check(checks, "viaversion-list", text.contains("No players found!"));
        check(checks, "viabackwards-protocols", text.contains("[ViaBackwards] Registering protocols"));
        check(checks, "viarewind-protocols", text.contains("[ViaRewind] Registering protocols"));
        check(checks, "placeholderapi-version", text.contains("PlaceholderAPI (2.12.2)"));
        check(checks, "chunky-chunk-generation", Pattern.compile("Task finished for world\\. Processed: \\d+ chunks \\(100\\.00%\\)").matcher(text).find());
        check(checks, "skript-script-command", text.contains("skript-probe=ok"));
        check(checks, "tab-command", text.contains("[TAB] TAB v5.0.7"));
        check(checks, "vault-info", text.contains("[Vault] Vault v2.17.0 Information"));
        check(checks, "worldedit-version", Pattern.compile("WorldEdit[^\\n]*7\\.4\\.2").matcher(text).find());
        check(checks, "worldedit-block-edit", text.contains("worldedit-probe=ok"));
        check(checks, "skinsrestorer-command-help", text.contains("/sr applyskin"));
        return checks;
    }

    private static void check(List<Map<String, Object>> checks, String id, boolean ok) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("status", ok ? "PASS" : "FAIL");
        checks.add(m);
    }

    private static List<String> collectKnownIssues(List<String> lines) {
        String text = COLOR.matcher(String.join("\n", lines)).replaceAll("");
        List<String> issues = new ArrayList<>();
        if (text.contains("is not supported by this version of SkinsRestorer")) {
            issues.add("SkinsRestorer 15.11.1 explicitly reports Minecraft 26.1.2 as unsupported by this version");
        }
        if (text.contains("Server version has not been loaded yet")) {
            issues.add("ViaVersion 5.7.2 reports 'Server version has not been loaded yet' (pre-26.1 release; newer ViaVersion required)");
        }
        if (text.contains("Failed to initialize minecraft fields")) {
            issues.add("TAB 5.0.7 falls back to Paper/Bukkit API for some NMS scoreboard/tablist fields (made for 1.5-1.21.4)");
        }
        if (text.contains("Could not hook into Vault")) {
            issues.add("Skript 2.17.2 could not hook into Vault (VaultUnlocked 2.17.0); Vault integration unverified");
        }
        if (text.contains("has not been tested with the current Minecraft version")) {
            issues.add("WorldEdit 7.4.2 warns it was not tested with 26.1.2 (functional probe still passed)");
        }
        return issues;
    }

    private static List<String> collectErrors(List<String> lines) {
        List<String> errors = new ArrayList<>();
        for (String line : lines) {
            String clean = COLOR.matcher(line).replaceAll("");
            String lower = clean.toLowerCase(Locale.ROOT);
            if (clean.contains("Could not load plugin") || clean.contains("Error occurred while enabling")
                    || clean.contains("Exception") || clean.contains("InvalidPluginException")
                    || (lower.contains("error") && !lower.contains("error occurred while enabling"))
                    || clean.contains("NoClassDefFoundError") || clean.contains("ClassNotFoundException")) {
                String trimmed = clean.length() > 500 ? clean.substring(0, 500) + "..." : clean;
                if (errors.size() < 100) {
                    errors.add(trimmed);
                }
            }
        }
        return errors;
    }

    private static void writeSummary(Path resultsDir, String group, Map<String, Object> summary, List<String> lines) {
        try {
            Files.createDirectories(resultsDir);
            Files.writeString(resultsDir.resolve("summary-" + group + ".json"), TestSupport.toJson(summary), StandardCharsets.UTF_8);
            StringBuilder md = new StringBuilder();
            md.append("# Third-party integration ").append(group).append("\n\n");
            md.append("- Status: **").append(summary.get("status")).append("**\n");
            md.append("- Server version: ").append(summary.get("serverVersion")).append("\n");
            md.append("- ViaPlugin: ").append(summary.get("viaPlugin")).append("\n");
            md.append("- Started: ").append(summary.get("serverStarted")).append("\n");
            md.append("- Exit: ").append(summary.get("serverExitCode")).append("\n\n");
            md.append("## Plugin states\n\n| Jar | Plugin | State | Note |\n|---|---|---|---|\n");
            Object ps = summary.get("pluginStates");
            if (ps instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m) {
                        md.append("| ").append(m.get("jar")).append(" | ").append(m.get("pluginName")).append(" | ")
                                .append(m.get("state")).append(" | ").append(m.get("note")).append(" |\n");
                    }
                }
            }
            md.append("\n## Functional checks\n\n| Check | Status |\n|---|---|\n");
            Object fc = summary.get("functionalChecks");
            if (fc instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m) {
                        md.append("| ").append(m.get("id")).append(" | ").append(m.get("status")).append(" |\n");
                    }
                }
            }
            md.append("\n## Known issues\n\n");
            Object ki = summary.get("knownIssues");
            if (ki instanceof List<?> list) {
                for (Object o : list) {
                    md.append("- ").append(o).append('\n');
                }
            }
            md.append("\n## Console tail\n\n```\n");
            if (lines != null) {
                int from = Math.max(0, lines.size() - 80);
                for (int i = from; i < lines.size(); i++) {
                    md.append(COLOR.matcher(lines.get(i)).replaceAll("")).append('\n');
                }
            }
            md.append("```\n");
            Files.writeString(resultsDir.resolve("summary-" + group + ".md"), md.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("Failed to write third-party summary: " + e);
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
}
