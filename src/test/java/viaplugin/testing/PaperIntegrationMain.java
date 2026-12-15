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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Level 4 integration harness: launches a real Paper server in an isolated directory and drives it
 * through stdin console commands.
 *
 * <p><b>EULA gate:</b> the harness NEVER creates or modifies {@code eula.txt}. It only proceeds when
 * the user has signalled consent explicitly ({@code --eula-consent},
 * {@code -Dviaplugin.eulaConsent=true}, {@code VIAPLUGIN_EULA_CONSENT=true}) or when the target
 * server directory already contains an {@code eula.txt} declaring {@code eula=true}. Without
 * consent it writes a SKIPPED summary, starts NO process and creates NO server directory.</p>
 *
 * <p><b>Not verified in the current session:</b> EULA consent was declined, so the server-launch
 * code path in this class has not been executed against a live Paper server. It is compiled and
 * carefully reviewed only.</p>
 *
 * <p>Groups:</p>
 * <ul>
 *   <li>B - Paper 26.1.2, no ViaPlugin, legacy plugins deployed (expected failures / linkage errors)</li>
 *   <li>C - Paper 26.1.2, ViaPlugin javaagent + plugin, legacy plugins deployed (expected probes OK)</li>
 *   <li>A - Paper 1.21.11 baseline, legacy 1.21.11 plugins deployed, no ViaPlugin</li>
 * </ul>
 */
public final class PaperIntegrationMain {
    private static final boolean RELEASE = Boolean.getBoolean("viaplugin.test.release");
    private static final String RESULTS = RELEASE ? "build/test-results/integration-release" : "build/test-results/integration";
    static final String[] GROUP_ORDER = {"B", "C", "A"};
    static final String PROBE_MARKER = "[VIAPLUGIN-PROBE]";
    static final int DEFAULT_TIMEOUT_SECONDS = 180;
    static final int STOP_TIMEOUT_SECONDS = 45;

    private static final Pattern LINKAGE_ERROR = Pattern.compile(
            "(NoClassDefFoundError|NoSuchMethodError|NoSuchFieldError|ClassNotFoundException|LinkageError|"
                    + "IncompatibleClassChangeError|AbstractMethodError|VerifyError|UnsupportedClassVersionError)");
    private static final Pattern VERSION_OUTPUT = Pattern.compile(
            "(?i)(this server is running|paper version|server version)");

    private PaperIntegrationMain() {
    }

    public static void main(String[] args) {
        int exitCode;
        try {
            exitCode = run(args);
        } catch (Throwable t) {
            System.err.println("integrationTest: FAILED with unexpected harness error: " + TestSupport.stackTrace(t));
            t.printStackTrace(System.err);
            exitCode = 1;
        }
        System.out.flush();
        System.err.flush();
        System.exit(exitCode);
    }

    // ------------------------------------------------------------------
    // Argument handling / EULA gate
    // ------------------------------------------------------------------

    static int run(String[] args) {
        TestSupport.CliArgs cli = TestSupport.CliArgs.parse(args);
        Path projectRoot = TestSupport.resolveProjectRoot(cli);
        int timeoutSeconds = Math.max(10, Math.min(3600, cli.getInt("timeout-seconds", DEFAULT_TIMEOUT_SECONDS)));
        List<String> groups = parseGroups(cli.get("group", "ALL"));
        if (groups.isEmpty()) {
            System.err.println("integrationTest: invalid --group value '" + cli.get("group", "ALL")
                    + "' (expected A, B, C or ALL)");
            return 2;
        }
        List<ServerSpec> specs = new ArrayList<>();
        for (String group : groups) {
            specs.add(ServerSpec.forGroup(group, projectRoot));
        }
        boolean explicitConsent = TestSupport.explicitEulaConsent(cli);
        for (ServerSpec spec : specs) {
            // Read-only check; eulaAccepted() never creates directories or files.
            spec.consent = explicitConsent || TestSupport.eulaAccepted(spec.serverDir);
        }
        List<ServerSpec> consented = specs.stream().filter(s -> s.consent).toList();

        if (consented.isEmpty()) {
            Map<String, Object> summary = skippedSummary(projectRoot, specs, cli, groups);
            writeSummary(projectRoot, summary);
            // Exact, unambiguous machine/user readable marker. SKIPPED is NOT a pass.
            System.out.println("SKIPPED (NOT A PASS): EULA consent not granted");
            System.out.println("  " + TestSupport.eulaReason());
            System.out.println("  No server directory was created and no Paper process was started.");
            System.out.println("  Summary: " + projectRoot.resolve(RESULTS + "/summary.json"));
            return 0;
        }

        System.out.println("integrationTest: EULA consent present for group(s) "
                + consented.stream().map(s -> s.group).toList()
                + " (explicitFlag=" + explicitConsent + "). Starting isolated Paper runs; timeout="
                + timeoutSeconds + "s.");
        List<Map<String, Object>> groupResults = new ArrayList<>();
        List<Map<String, Object>> allChecks = new ArrayList<>();
        boolean anyFail = false;
        boolean anyPass = false;
        for (ServerSpec spec : specs) {
            Map<String, Object> groupResult;
            if (!spec.consent) {
                groupResult = groupSkippedResult(spec, "EULA consent not granted for target server directory "
                        + spec.serverDir + " (no explicit consent and no eula.txt with eula=true)");
            } else {
                groupResult = runGroup(spec, projectRoot, timeoutSeconds);
            }
            String gStatus = String.valueOf(groupResult.get("status"));
            if ("FAIL".equals(gStatus)) {
                anyFail = true;
            } else if ("PASS".equals(gStatus)) {
                anyPass = true;
            }
            groupResults.add(groupResult);
            Object checks = groupResult.get("checks");
            if (checks instanceof List<?> list) {
                for (Object c : list) {
                    if (c instanceof Map<?, ?> m) {
                        Map<String, Object> copy = new LinkedHashMap<>();
                        copy.put("group", spec.group);
                        for (Map.Entry<?, ?> e : m.entrySet()) {
                            copy.put(String.valueOf(e.getKey()), e.getValue());
                        }
                        allChecks.add(copy);
                    }
                }
            }
            System.out.println("integrationTest: group " + spec.group + " (" + spec.name + ") -> " + gStatus);
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("level", "integration");
        summary.put("harness", "viaplugin.testing.PaperIntegrationMain");
        String overall = anyFail ? "FAIL" : (anyPass ? "PASS" : "SKIPPED");
        summary.put("status", overall);
        summary.put("reason", overall.equals("FAIL")
                ? "One or more integration checks failed; see checks[] and group results."
                : (overall.equals("PASS")
                ? "All executed integration checks passed for the consented group(s). Any group listed as SKIPPED was not executed."
                : "No group was executed; see checks[]."));
        summary.put("eulaConsent", true);
        summary.put("explicitEulaConsentFlag", explicitConsent);
        summary.put("timestamp", TestSupport.timestamp());
        summary.put("projectRoot", projectRoot.toString());
        summary.put("timeoutSeconds", timeoutSeconds);
        summary.put("runtimeVerificationNote",
                "Real server execution path. Results only apply to the groups that ran; SKIPPED groups are unverified.");
        summary.put("groups", new ArrayList<>(groups));
        summary.put("checks", allChecks);
        summary.put("groupResults", groupResults);
        summary.put("environment", TestSupport.environment());
        writeSummary(projectRoot, summary);
        System.out.println("integrationTest: overall status " + overall
                + " -> " + projectRoot.resolve(RESULTS + "/summary.json"));
        return anyFail ? 1 : 0;
    }

    static List<String> parseGroups(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (normalized.isEmpty() || normalized.equals("ALL")) {
            Collections.addAll(out, GROUP_ORDER);
            return out;
        }
        for (String token : normalized.split(",")) {
            String t = token.trim();
            if (t.isEmpty()) {
                continue;
            }
            boolean valid = false;
            for (String g : GROUP_ORDER) {
                if (g.equals(t)) {
                    valid = true;
                    break;
                }
            }
            if (!valid) {
                return new ArrayList<>();
            }
            if (!out.contains(t)) {
                out.add(t);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Summary for the no-consent path
    // ------------------------------------------------------------------

    static Map<String, Object> skippedSummary(Path projectRoot, List<ServerSpec> specs, TestSupport.CliArgs cli,
                                              List<String> groups) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("level", "integration");
        summary.put("harness", "viaplugin.testing.PaperIntegrationMain");
        summary.put("status", "SKIPPED");
        summary.put("reason", TestSupport.eulaReason());
        summary.put("eulaConsent", false);
        summary.put("timestamp", TestSupport.timestamp());
        summary.put("projectRoot", projectRoot.toString());
        summary.put("timeoutSeconds", cli.getInt("timeout-seconds", DEFAULT_TIMEOUT_SECONDS));
        summary.put("groups", new ArrayList<>(groups));
        List<Object> checks = new ArrayList<>();
        for (ServerSpec spec : specs) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("id", "group-" + spec.group + ":paper-server-run");
            c.put("group", spec.group);
            c.put("name", spec.label);
            c.put("status", "SKIPPED");
            c.put("durationMs", 0);
            c.put("error", null);
            c.put("details", "NOT A PASS — EULA consent not granted; server directory was not created and Paper was not started.");
            checks.add(c);
        }
        summary.put("checks", checks);
        summary.put("groupResults", new ArrayList<>());
        summary.put("notes", TestSupport.list(
                "SKIPPED is not a pass: integration behaviour on a real Paper server remains UNVERIFIED.",
                "The harness never writes or modifies eula.txt and never starts a server without consent.",
                "Consent signals: --eula-consent, -Dviaplugin.eulaConsent=true, VIAPLUGIN_EULA_CONSENT=true, "
                        + "or an existing eula.txt containing eula=true in the target server directory."));
        return summary;
    }

    static Map<String, Object> groupSkippedResult(ServerSpec spec, String reason) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("group", spec.group);
        result.put("serverId", spec.name);
        result.put("serverDir", spec.serverDir.toString());
        result.put("status", "SKIPPED");
        result.put("reason", reason);
        result.put("durationMs", 0);
        List<Object> checks = new ArrayList<>();
        checks.add(check("group-" + spec.group + ":preflight", "SKIPPED", 0, null, reason));
        result.put("checks", checks);
        return result;
    }

    static void writeSummary(Path projectRoot, Map<String, Object> summary) {
        Path dir = projectRoot.resolve(RESULTS);
        TestSupport.writeText(dir.resolve("summary.json"), TestSupport.toJson(summary));
        TestSupport.writeText(dir.resolve("summary.md"), integrationMarkdown(summary));
    }

    static String integrationMarkdown(Map<String, Object> summary) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ViaPlugin Integration Test Summary\n\n");
        sb.append("- Status: **").append(summary.get("status")).append("**\n");
        sb.append("- EULA consent: ").append(summary.get("eulaConsent")).append("\n");
        sb.append("- Timestamp: ").append(summary.get("timestamp")).append("\n");
        sb.append("- Harness: `").append(summary.get("harness")).append("`\n");
        if (summary.get("projectRoot") != null) {
            sb.append("- Project root: `").append(summary.get("projectRoot")).append("`\n");
        }
        sb.append("\n## Reason\n\n").append(summary.get("reason")).append("\n");
        if ("SKIPPED".equals(summary.get("status"))) {
            sb.append("\n> **SKIPPED (NOT A PASS):** no real Paper server was started. Integration behaviour remains UNVERIFIED.\n");
        }
        sb.append("\n## Checks\n\n| Group | Check | Status | Duration (ms) | Details |\n|---|---|---|---|---|\n");
        Object checks = summary.get("checks");
        if (checks instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    sb.append("| ").append(cell(m.get("group")));
                    sb.append(" | ").append(cell(m.get("id")));
                    sb.append(" | ").append(cell(m.get("status")));
                    sb.append(" | ").append(cell(m.get("durationMs")));
                    sb.append(" | ").append(cell(m.get("error") != null ? m.get("error") : m.get("details")));
                    sb.append(" |\n");
                }
            }
        }
        Object notes = summary.get("notes");
        if (notes instanceof List<?> list && !list.isEmpty()) {
            sb.append("\n## Notes\n\n");
            for (Object n : list) {
                sb.append("- ").append(n).append("\n");
            }
        }
        return sb.toString();
    }

    private static String cell(Object value) {
        if (value == null) {
            return "";
        }
        return String.valueOf(value).replace("|", "\\|").replace("\r", " ").replace("\n", " ");
    }

    // ------------------------------------------------------------------
    // Real server run (only reachable with consent)
    // ------------------------------------------------------------------

    static Map<String, Object> runGroup(ServerSpec spec, Path projectRoot, int timeoutSeconds) {
        long groupStart = System.nanoTime();
        List<Map<String, Object>> checks = new ArrayList<>();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("group", spec.group);
        result.put("serverId", spec.name);
        result.put("serverVersion", spec.minecraftVersion);
        result.put("serverDir", spec.serverDir.toString());
        result.put("port", spec.port);
        result.put("viaPluginAgent", spec.useViaPlugin);

        Path bootstrapDir = projectRoot.resolve(spec.bootstrapRel).normalize();
        Path bootstrapJar = bootstrapDir.resolve("paper.jar");
        Path viaJar = projectRoot.resolve(RELEASE ? "build/release/ViaPlugin.jar" : "build/libs/ViaPlugin.jar");

        // ---- preflight ----
        long preflightStart = System.nanoTime();
        if (!Files.isRegularFile(bootstrapJar)) {
            checks.add(check("group-" + spec.group + ":preflight", "SKIPPED", elapsedMs(preflightStart), null,
                    "Paper bootstrap not available at " + bootstrapDir
                            + " (paper.jar missing); group skipped and remains untested."));
            return finishGroup(result, checks, "SKIPPED", groupStart,
                    "Paper bootstrap " + bootstrapDir + " is not available");
        }
        if (spec.useViaPlugin && !Files.isRegularFile(viaJar)) {
            checks.add(check("group-" + spec.group + ":preflight", "FAIL", elapsedMs(preflightStart),
                    "build/libs/ViaPlugin.jar is missing; build the jar before running the ViaPlugin group",
                    "ViaPlugin jar missing"));
            return finishGroup(result, checks, "FAIL", groupStart, "build/libs/ViaPlugin.jar missing");
        }
        List<Path> pluginJars = selectPluginJars(projectRoot, spec);
        if (pluginJars.isEmpty()) {
            checks.add(check("group-" + spec.group + ":preflight", "SKIPPED", elapsedMs(preflightStart), null,
                    "No deployable test plugin jars found for group " + spec.group
                            + " in test-fixtures/plugins-built. Provide deploy-" + spec.group
                            + ".txt or matching jar names; group remains untested."));
            return finishGroup(result, checks, "SKIPPED", groupStart,
                    "no deployable test plugin jars for group " + spec.group);
        }
        Path memberProbe = projectRoot.resolve("build/fixtures/legacy-members.jar");
        if (!Files.isRegularFile(memberProbe)) {
            return finishGroup(result, checks, "FAIL", groupStart, "missing " + memberProbe);
        }
        pluginJars.add(memberProbe);
        result.put("deployedPlugins", pluginJars.stream().map(p -> p.getFileName().toString()).toList());
        checks.add(check("group-" + spec.group + ":preflight", "PASS", elapsedMs(preflightStart), null,
                "bootstrap=" + bootstrapDir + "; viaJar=" + (spec.useViaPlugin ? viaJar : "not used")
                        + "; plugins=" + pluginJars.stream().map(p -> p.getFileName().toString()).toList()));

        // ---- prepare isolated server directory ----
        long prepareStart = System.nanoTime();
        try {
            prepareServerDir(spec, bootstrapDir, viaJar, pluginJars);
            checks.add(check("group-" + spec.group + ":server_prepared", "PASS", elapsedMs(prepareStart), null,
                    "isolated dir " + spec.serverDir + "; copied paper.jar, versions/, libraries/, cache/; "
                            + "wrote server.properties (127.0.0.1:" + spec.port + ", online-mode=false, flat world, max-players=4); "
                            + "eula.txt was NOT written or modified by the harness"));
        } catch (IOException e) {
            checks.add(check("group-" + spec.group + ":server_prepared", "FAIL", elapsedMs(prepareStart),
                    "failed to prepare server directory: " + e, spec.serverDir.toString()));
            return finishGroup(result, checks, "FAIL", groupStart, "server preparation failed: " + e);
        }

        // ---- launch ----
        long logStart = TestSupport.agentLogSize(spec.serverDir);
        List<String> command = buildLaunchCommand(spec, projectRoot, viaJar);
        result.put("command", command);
        Path consoleLog = projectRoot.resolve(RESULTS + "/logs").resolve(spec.name + ".log");
        List<String> consoleLines = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch doneLatch = new CountDownLatch(1);
        AtomicBoolean doneSeen = new AtomicBoolean(false);
        Process process;
        long launchStart = System.nanoTime();
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(spec.serverDir.toFile());
            pb.redirectErrorStream(true);
            pb.redirectInput(ProcessBuilder.Redirect.PIPE);
            process = pb.start();
        } catch (IOException e) {
            checks.add(check("group-" + spec.group + ":server_started", "FAIL", elapsedMs(launchStart),
                    "failed to start Java/Paper process: " + e, null));
            return finishGroup(result, checks, "FAIL", groupStart, "process launch failed: " + e);
        }
        result.put("pid", process.pid());

        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    consoleLines.add(line);
                    if (line.contains("Done (") && doneSeen.compareAndSet(false, true)) {
                        doneLatch.countDown();
                    }
                }
            } catch (IOException ignored) {
                // stream closed while shutting down
            } finally {
                doneLatch.countDown();
            }
        }, "viaplugin-paper-console-" + spec.name);
        reader.setDaemon(true);
        reader.start();

        boolean started = false;
        boolean timedOut = false;
        try {
            long deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000L;
            while (System.nanoTime() < deadline) {
                try {
                    if (doneLatch.await(200, TimeUnit.MILLISECONDS)) {
                        break;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (!process.isAlive() && !doneSeen.get()) {
                    // Process exited before the Done marker; give the reader a moment to drain.
                    TestSupport.sleepQuietly(300);
                    break;
                }
            }
            started = doneSeen.get();
            if (!started && process.isAlive()) {
                timedOut = true;
            }
        } finally {
            // Ensure no orphan process survives even if an unexpected error occurred above.
            if (!started && process.isAlive()) {
                destroyTree(process);
            }
        }
        long startMs = elapsedMs(launchStart);

        List<String> snapshot = new ArrayList<>();
        if (started) {
            checks.add(check("group-" + spec.group + ":server_started", "PASS", startMs, null,
                    "'Done (' marker observed after " + startMs + " ms"));
        } else {
            TestSupport.sleepQuietly(500);
            snapshot = copyLines(consoleLines);
            String tail = String.join(" | ", tail(snapshot, 8));
            String hint = snapshot.stream().anyMatch(l -> l.contains("You need to agree to the EULA") || l.contains("Failed to load eula.txt"))
                    ? "Paper refused to start: eula.txt does not declare eula=true. The harness never writes eula.txt; an operator must provide it explicitly."
                    : (timedOut ? "Timed out after " + timeoutSeconds + "s waiting for 'Done (' marker."
                    : "Process exited (code " + safeExit(process) + ") before 'Done (' marker.");
            checks.add(check("group-" + spec.group + ":server_started", "FAIL", startMs, hint + " Last output: " + tail,
                    "server did not reach ready state"));
            destroyTree(process);
            try {
                reader.join(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            snapshot = copyLines(consoleLines);
            writeConsoleLogs(spec, projectRoot, consoleLog, snapshot);
            result.put("consoleTail", tail(snapshot, 40));
            return finishGroup(result, checks, "FAIL", groupStart, hint);
        }

        // ---- drive console via stdin (no shell) ----
        long commandsStart = System.nanoTime();
        boolean commandsSent = true;
        StringBuilder failedCommands = new StringBuilder();
        TestSupport.sleepQuietly(2000);
        for (String cmd : List.of("viaplugin scan", "viaplugin list", "viaplugin report", "version")) {
            if (!sendConsole(process, cmd)) {
                commandsSent = false;
                failedCommands.append(cmd).append("; ");
            }
            TestSupport.sleepQuietly(1000);
        }
        TestSupport.sleepQuietly(1500);
        boolean stopSent = sendConsole(process, "stop");
        if (!stopSent) {
            commandsSent = false;
            failedCommands.append("stop; ");
        }
        checks.add(check("group-" + spec.group + ":console_commands", commandsSent ? "PASS" : "FAIL",
                elapsedMs(commandsStart), commandsSent ? null : "failed to write to server stdin: " + failedCommands,
                "sent via stdin: viaplugin scan, viaplugin list, viaplugin report, version, stop"));

        // ---- wait for stop ----
        long stopStart = System.nanoTime();
        boolean exited = false;
        boolean interrupted = false;
        try {
            exited = process.waitFor(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            interrupted = true;
            Thread.currentThread().interrupt();
        }
        if (!exited || process.isAlive()) {
            destroyTree(process);
        }
        try {
            reader.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        snapshot = copyLines(consoleLines);
        writeConsoleLogs(spec, projectRoot, consoleLog, snapshot);
        int exitCode = safeExit(process);
        boolean cleanStop = exited && !interrupted && exitCode == 0;
        checks.add(check("group-" + spec.group + ":server_stopped", cleanStop ? "PASS" : "FAIL",
                elapsedMs(stopStart), cleanStop ? null : (exited
                        ? "server exited with code " + exitCode + " after 'stop'"
                        : "server did not stop within " + STOP_TIMEOUT_SECONDS + "s; process tree was destroyed"),
                "exitCode=" + exitCode));

        // ---- analyse console ----
        List<String[]> probes = new ArrayList<>(); // {probeName, result, line}
        List<String> probeOk = new ArrayList<>();
        List<String> probeFail = new ArrayList<>();
        List<String> probeUnexpectedOk = new ArrayList<>();
        List<String> linkage = new ArrayList<>();
        List<String> linkageIncompatibleMissing = new ArrayList<>();
        List<String> versionHits = new ArrayList<>();
        List<Integer> linkageCandidates = new ArrayList<>();
        int viaMentions = 0;
        for (int lineIndex = 0; lineIndex < snapshot.size(); lineIndex++) {
            String line = snapshot.get(lineIndex);
            String lower = line.toLowerCase(Locale.ROOT);
            int idx = line.indexOf(PROBE_MARKER);
            if (idx >= 0) {
                String rest = line.substring(idx + PROBE_MARKER.length()).trim();
                int eq = rest.indexOf('=');
                String probeName = (eq >= 0 ? rest.substring(0, eq) : rest).trim();
                if (probeName.isEmpty()) {
                    probeName = "unknown";
                }
                String probeResult = eq >= 0 ? rest.substring(eq + 1).trim() : "";
                probes.add(new String[] {probeName, probeResult, line});
                if (probeResult.equalsIgnoreCase("ok")) {
                    probeOk.add(line);
                } else if (probeResult.equalsIgnoreCase("unexpectedly-ok")) {
                    probeUnexpectedOk.add(line);
                } else {
                    probeFail.add(line);
                }
            }
            // Ignore ViaPlugin's own diagnostic prefixes when counting raw linkage failures from plugins.
            boolean viaOwnDiagnostic = lower.contains("[viaplugin]") || line.contains(PROBE_MARKER);
            if (!viaOwnDiagnostic && LINKAGE_ERROR.matcher(line).find()) {
                linkageCandidates.add(lineIndex);
            }
            if (VERSION_OUTPUT.matcher(line).find()) {
                versionHits.add(line);
            }
            if (lower.contains("viaplugin")) {
                viaMentions++;
            }
        }
        // incompatible-missing is EXPECTED to be rejected as UNSUPPORTED on 26.1.2 (group C) and to
        // fail on B; if a raw linkage error is attributable to that fixture (plugin name or package in
        // the surrounding stack trace), keep it separate from unexpected linkage errors of remappable
        // legacy plugins.
        for (int lineIndex : linkageCandidates) {
            boolean attributed = false;
            int from = Math.max(0, lineIndex - 8);
            int to = Math.min(snapshot.size() - 1, lineIndex + 8);
            for (int j = from; j <= to; j++) {
                String window = snapshot.get(j).toLowerCase(Locale.ROOT);
                if (window.contains("incompatible-missing") || window.contains("incompatiblemissing")
                        || window.contains("viaprobe/incompatible") || window.contains("viaprobe.incompatible")) {
                    attributed = true;
                    break;
                }
            }
            if (attributed) {
                linkageIncompatibleMissing.add(snapshot.get(lineIndex));
            } else {
                linkage.add(snapshot.get(lineIndex));
            }
        }
        if (spec.useViaPlugin) {
            result.put("mappingSha256", TestSupport.newPackDigest(spec.serverDir, logStart));
            result.put("agentSha256", TestSupport.sha256(viaJar));
            Map<String, String> hashes = new LinkedHashMap<>();
            for (Path plugin : pluginJars) hashes.put(plugin.getFileName().toString(), TestSupport.sha256(plugin));
            result.put("fixtureHashes", hashes);
        }
        result.put("probeOkCount", probeOk.size());
        result.put("probeFailCount", probeFail.size());
        result.put("probeUnexpectedlyOkCount", probeUnexpectedOk.size());
        result.put("linkageErrorLines", linkage.size());
        result.put("linkageErrorsAttributedToIncompatibleMissing", linkageIncompatibleMissing.size());
        result.put("viaPluginMentions", viaMentions);
        result.put("probeOk", capLines(probeOk, 50));
        result.put("probeFail", capLines(probeFail, 50));
        result.put("probeUnexpectedlyOk", capLines(probeUnexpectedOk, 20));
        result.put("linkageErrors", capLines(linkage, 30));
        result.put("linkageErrorsIncompatibleMissing", capLines(linkageIncompatibleMissing, 20));
        result.put("consoleTail", capLines(tail(snapshot, 40), 40));

        // ViaPlugin presence
        if (spec.useViaPlugin) {
            checks.add(check("group-" + spec.group + ":viaplugin_presence", viaMentions > 0 ? "PASS" : "FAIL", 0,
                    viaMentions > 0 ? null : "no console line mentioned ViaPlugin in the ViaPlugin group",
                    "console lines mentioning ViaPlugin: " + viaMentions));
        } else {
            checks.add(check("group-" + spec.group + ":viaplugin_presence", "SKIPPED", 0, null,
                    "ViaPlugin is intentionally not deployed in group " + spec.group
                            + " (console lines mentioning ViaPlugin: " + viaMentions + ")"));
        }

        // version command response
        checks.add(check("group-" + spec.group + ":console_version_response",
                versionHits.isEmpty() ? "FAIL" : "PASS", 0,
                versionHits.isEmpty() ? "'version' command produced no recognisable server version line" : null,
                versionHits.isEmpty() ? "no match" : TestSupport.truncate(versionHits.get(versionHits.size() - 1), 200)));

        // probe expectations + linkage expectations per group
        List<String> deployedNames = pluginJars.stream().map(p -> p.getFileName().toString()).toList();
        Map<String, String> probeByName = new LinkedHashMap<>();
        for (String[] p : probes) {
            probeByName.putIfAbsent(p[0], p[1]);
        }
        List<String> problems = new ArrayList<>();
        List<String> probeDetails = new ArrayList<>();
        probeDetails.add("probeOk=" + probeOk.size());
        probeDetails.add("probeFail=" + probeFail.size());
        probeDetails.add("probeUnexpectedlyOk=" + probeUnexpectedOk.size());
        probeDetails.add("linkageLines=" + linkage.size());
        probeDetails.add("linkageLinesAttributedToIncompatibleMissing=" + linkageIncompatibleMissing.size());
        probeDetails.add("probes=" + probeByName);

        if ("B".equals(spec.group)) {
            // Without ViaPlugin: legacy plugins must fail; pure-Bukkit/modern plugins are expected to work.
            if (probeFail.isEmpty() && linkage.isEmpty()) {
                problems.add("expected at least one failed probe or linkage error without ViaPlugin");
            }
            for (String name : List.of("modern-baseline", "legacy-api")) {
                if (deployedNames.contains(name + ".jar") && !"ok".equalsIgnoreCase(probeByName.getOrDefault(name, ""))) {
                    problems.add(name + " expected =ok on 26.1.2 without ViaPlugin");
                }
            }
            for (String legacy : List.of("legacy-1.21.11-nms", "legacy-1.21.10-nms", "legacy-1.21.9-nms",
                    "legacy-1.21.8-nms", "legacy-reflection")) {
                String res = probeByName.get(legacy);
                if ("ok".equalsIgnoreCase(res) || "unexpectedly-ok".equalsIgnoreCase(res)) {
                    problems.add(legacy + " unexpectedly produced a positive probe without ViaPlugin");
                }
                if (deployedNames.contains(legacy + ".jar") && res == null && linkage.isEmpty()) {
                    problems.add(legacy + " produced neither a probe marker nor a linkage error");
                }
            }
            String inc = probeByName.get("incompatible-missing");
            if (inc != null && (inc.equalsIgnoreCase("ok") || inc.equalsIgnoreCase("unexpectedly-ok"))) {
                problems.add("incompatible-missing must fail on 26.1.2");
            }
            if (!linkage.isEmpty()) {
                probeDetails.add("linkageFailuresExpectedInGroupB=true");
            }
        } else if ("C".equals(spec.group)) {
            // With ViaPlugin: all remappable plugins produce =ok; incompatible-missing must NOT enable.
            if (probeOk.isEmpty()) {
                problems.add("expected at least one '" + PROBE_MARKER + " ...=ok' marker");
            }
            if (!probeFail.isEmpty()) {
                problems.add(probeFail.size() + " failed probe(s)");
            }
            if (!linkage.isEmpty()) {
                problems.add(linkage.size() + " raw linkage error line(s) in group C");
            }
            for (String name : List.of("modern-baseline", "legacy-1.21.11-nms", "legacy-1.21.10-nms",
                    "legacy-1.21.9-nms", "legacy-1.21.8-nms", "legacy-reflection", "legacy-api")) {
                if (deployedNames.contains(name + ".jar") && !"ok".equalsIgnoreCase(probeByName.getOrDefault(name, ""))) {
                    problems.add(name + " expected =ok with ViaPlugin");
                }
            }
            String inc = probeByName.get("incompatible-missing");
            if (inc != null && (inc.equalsIgnoreCase("ok") || inc.equalsIgnoreCase("unexpectedly-ok"))) {
                problems.add("incompatible-missing must NOT enable on 26.1.2 even with ViaPlugin (expected UNSUPPORTED, no probe)");
            }
        } else {
            // Group A: old Paper 1.21.11 baseline; incompatible-missing is expected to load natively
            // and print "unexpectedly-ok" (it only lacks a mapping on 26.1.2).
            if (probeOk.isEmpty()) {
                problems.add("expected at least one '" + PROBE_MARKER + " ...=ok' marker");
            }
            if (!probeFail.isEmpty()) {
                problems.add(probeFail.size() + " failed probe(s)");
            }
            if (!linkage.isEmpty()) {
                problems.add(linkage.size() + " linkage error line(s) on the 1.21.11 baseline");
            }
            for (String name : List.of("legacy-1.21.11-nms", "legacy-reflection", "legacy-api")) {
                if (deployedNames.contains(name + ".jar") && !"ok".equalsIgnoreCase(probeByName.getOrDefault(name, ""))) {
                    problems.add(name + " expected =ok on 1.21.11");
                }
            }
            if (deployedNames.contains("incompatible-missing.jar")) {
                String inc = probeByName.get("incompatible-missing");
                if (!"unexpectedly-ok".equalsIgnoreCase(inc == null ? "" : inc)) {
                    problems.add("incompatible-missing expected 'unexpectedly-ok' on 1.21.11, observed " + inc);
                }
            }
        }
        for (String name : List.of("member-method", "member-field", "handle-virtual", "handle-static", "handle-field")) {
            String actual = probeByName.getOrDefault(name, "");
            String expected = "B".equals(spec.group)
                    ? "fail java.lang.NoSuch" + (name.endsWith("field") ? "Field" : "Method") + "Exception"
                    : "ok";
            if (!(expected.equals("ok") ? actual.equals("ok") : actual.startsWith(expected))) {
                problems.add(name + " expected " + expected + ", observed " + actual);
            }
        }
        if (!"A".equals(spec.group)) {
            for (String name : List.of("r6-9", "r6-10", "var-field", "inherited-write")) {
                String actual = probeByName.getOrDefault(name, "");
                String expected = !name.equals("var-field") ? "fail java.lang.ClassNotFoundException"
                        : "fail java.lang.NoSuchFieldException";
                if (spec.useViaPlugin ? !actual.equals("ok") : !actual.startsWith(expected)) {
                    problems.add(name + " actual=" + actual);
                }
            }
        }
        boolean probesPass = problems.isEmpty();
        checks.add(check("group-" + spec.group + ":probe_expectations", probesPass ? "PASS" : "FAIL", 0,
                probesPass ? null : String.join("; ", problems), String.join("; ", probeDetails)));
        // informational linkage summary for group B; C/A covered by probe_expectations
        checks.add(check("group-" + spec.group + ":linkage_errors",
                "B".equals(spec.group) ? "SKIPPED"
                        : (linkage.isEmpty() ? "PASS" : "FAIL"), 0,
                "B".equals(spec.group) ? null
                        : (linkage.isEmpty() ? null : "observed " + linkage.size() + " linkage error line(s): "
                        + TestSupport.truncate(linkage.get(0), 240)),
                "B".equals(spec.group)
                        ? "group B expects linkage errors without ViaPlugin; observed " + linkage.size() + " line(s)"
                        : "linkage error lines=" + linkage.size()));

        boolean anyCheckFail = checks.stream().anyMatch(c -> "FAIL".equals(c.get("status")));
        String status = anyCheckFail ? "FAIL" : "PASS";
        return finishGroup(result, checks, status, groupStart,
                anyCheckFail ? "one or more integration checks failed" : "all integration checks passed");
    }

    private static Map<String, Object> finishGroup(Map<String, Object> result, List<Map<String, Object>> checks,
                                                   String status, long groupStart, String reason) {
        result.put("status", status);
        result.put("reason", reason);
        result.put("durationMs", elapsedMs(groupStart));
        result.put("checks", checks);
        result.put("finishedAt", TestSupport.timestamp());
        return result;
    }

    static Map<String, Object> check(String id, String status, long durationMs, String error, String details) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("id", id);
        c.put("status", status);
        c.put("durationMs", durationMs);
        c.put("error", error);
        c.put("details", details);
        return c;
    }

    static void prepareServerDir(ServerSpec spec, Path bootstrapDir, Path viaJar, List<Path> pluginJars)
            throws IOException {
        Path serverDir = spec.serverDir;
        Files.createDirectories(serverDir);

        // Reuse ready-to-run paperclip layout already patched in .cache (never modify bootstrap):
        // paper.jar + versions/ + libraries/ + cache/. eula.txt, logs, plugins, worlds are NOT copied.
        copyIfNeeded(bootstrapDir.resolve("paper.jar"), serverDir.resolve("paper.jar"));
        for (String dirName : new String[] {"versions", "libraries", "cache"}) {
            Path src = bootstrapDir.resolve(dirName);
            if (Files.isDirectory(src)) {
                copyTreeIfNeeded(src, serverDir.resolve(dirName));
            }
        }

        // Write deterministic server.properties. Never touches eula.txt.
        StringBuilder props = new StringBuilder();
        props.append("# Written by viaplugin.testing.PaperIntegrationMain (isolated test server)\n");
        props.append("server-ip=127.0.0.1\n");
        props.append("server-port=").append(spec.port).append('\n');
        props.append("online-mode=false\n");
        props.append("motd=ViaPlugin automated test server\n");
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

        // Deploy plugins into the isolated plugins/ directory (clear stale jars first).
        Path pluginsDir = serverDir.resolve("plugins");
        Files.createDirectories(pluginsDir);
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(pluginsDir, "*.jar")) {
            for (Path stale : ds) {
                Files.deleteIfExists(stale);
            }
        }
        if (spec.useViaPlugin) {
            Files.copy(viaJar, pluginsDir.resolve("ViaPlugin.jar"), StandardCopyOption.REPLACE_EXISTING);
        }
        for (Path jar : pluginJars) {
            Files.copy(jar, pluginsDir.resolve(jar.getFileName().toString()), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static List<String> buildLaunchCommand(ServerSpec spec, Path projectRoot, Path viaJar) {
        List<String> cmd = new ArrayList<>();
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        Path javaBin = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
        cmd.add(javaBin.toString());
        cmd.add("-Xms1G");
        cmd.add("-Xmx2G");
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-Dstdout.encoding=UTF-8");
        cmd.add("-Dstderr.encoding=UTF-8");
        cmd.add("-Dviaplugin.test.group=" + spec.group);
        // Low-volume scope diagnostics for plugin classes (class loader / code source / decision).
        cmd.add("-Dviaplugin.agent.debugScope=true");
        if (spec.useViaPlugin) {
            // Premain agent from the ready-built jar; no shell interpolation anywhere.
            String pin = "-Dviaplugin.source." + TestSupport.sha256(projectRoot.resolve("build/fixtures/legacy-members.jar"));
            for (int version : List.of(9, 10, 11)) {
                cmd.add(pin + ".viaprobe.members.LegacyMembersPlugin$Adapter" + version + "=1.21." + version);
            }
            for (int version : List.of(8, 9, 10, 11)) {
                Path fixture = projectRoot.resolve("test-fixtures/plugins-built/legacy-1.21." + version + "-nms.jar");
                cmd.add("-Dviaplugin.source." + TestSupport.sha256(fixture) + "=1.21." + version);
            }
            if (RELEASE) {
                cmd.add("-Dviaplugin.mappingsDir=" + projectRoot.resolve("build/release/mapping-data").toAbsolutePath());
            }
            cmd.add("-javaagent:" + viaJar.toAbsolutePath());
        }
        cmd.add("-jar");
        cmd.add(spec.serverDir.resolve("paper.jar").toAbsolutePath().toString());
        cmd.add("nogui");
        return cmd;
    }

    static boolean sendConsole(Process process, String command) {
        try {
            OutputStream out = process.getOutputStream();
            out.write((command + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Destroys only the process tree rooted at the process handle this harness started. */
    static void destroyTree(Process process) {
        if (process == null) {
            return;
        }
        try {
            process.toHandle().descendants().forEach(h -> {
                try {
                    h.destroy();
                } catch (Exception ignored) {
                    // best effort
                }
            });
        } catch (Exception ignored) {
            // best effort
        }
        process.destroy();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                try {
                    process.toHandle().descendants().forEach(h -> {
                        try {
                            h.destroyForcibly();
                        } catch (Exception ignored) {
                            // best effort
                        }
                    });
                } catch (Exception ignored) {
                    // best effort
                }
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    static void writeConsoleLogs(ServerSpec spec, Path projectRoot, Path consoleLog, List<String> lines) {
        String content = String.join(System.lineSeparator(), lines) + System.lineSeparator();
        try {
            TestSupport.writeText(consoleLog, content);
        } catch (Exception ignored) {
            // summary still carries the tail
        }
        try {
            TestSupport.writeText(spec.serverDir.resolve("logs").resolve("harness-console.log"), content);
        } catch (Exception ignored) {
            // summary still carries the tail
        }
    }

    private static List<String> copyLines(List<String> source) {
        synchronized (source) {
            return new ArrayList<>(source);
        }
    }

    private static List<String> tail(List<String> lines, int n) {
        if (lines.size() <= n) {
            return new ArrayList<>(lines);
        }
        return new ArrayList<>(lines.subList(lines.size() - n, lines.size()));
    }

    private static List<String> capLines(List<String> lines, int max) {
        List<String> out = new ArrayList<>();
        for (String l : lines) {
            if (out.size() >= max) {
                break;
            }
            out.add(TestSupport.truncate(l, 400));
        }
        return out;
    }

    private static int safeExit(Process process) {
        try {
            return process.exitValue();
        } catch (IllegalThreadStateException e) {
            return -1;
        }
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    // ------------------------------------------------------------------
    // Plugin selection / file copying
    // ------------------------------------------------------------------

    static List<Path> selectPluginJars(Path projectRoot, ServerSpec spec) {
        Path dir = projectRoot.resolve("test-fixtures/plugins-built");
        List<Path> all = new ArrayList<>();
        if (Files.isDirectory(dir)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.jar")) {
                for (Path p : ds) {
                    if (Files.isRegularFile(p)) {
                        all.add(p);
                    }
                }
            } catch (IOException ignored) {
                // treated as empty
            }
        }
        all.sort((a, b) -> a.getFileName().toString().compareToIgnoreCase(b.getFileName().toString()));
        if (all.isEmpty()) {
            return all;
        }

        // Optional explicit override: test-fixtures/plugins-built/deploy-<GROUP>.txt
        Path override = dir.resolve("deploy-" + spec.group + ".txt");
        if (Files.isRegularFile(override)) {
            List<Path> selected = new ArrayList<>();
            try {
                for (String raw : Files.readAllLines(override, StandardCharsets.UTF_8)) {
                    String line = raw.trim();
                    if (line.isEmpty() || line.startsWith("#")) {
                        continue;
                    }
                    Path candidate = dir.resolve(line).normalize();
                    if (candidate.getParent() != null && candidate.getParent().equals(dir.normalize())
                            && Files.isRegularFile(candidate) && !selected.contains(candidate)) {
                        selected.add(candidate);
                    }
                }
            } catch (IOException ignored) {
                // fall through to heuristics below
            }
            if (!selected.isEmpty()) {
                return selected;
            }
        }

        List<Path> selected = new ArrayList<>();
        for (Path p : all) {
            String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
            if (name.contains("sources") || name.contains("-javadoc")) {
                continue;
            }
            boolean old1218 = name.contains("1.21.8") || name.contains("1218");
            boolean modern = name.contains("26.1.2") || name.contains("2612") || name.contains("modern");
            if ("A".equals(spec.group)) {
                // Fallback when no deploy-A.txt exists (fixture-smith writes explicit deploy-*.txt files):
                // old Paper 1.21.11 baseline gets everything except 1.21.8-mapped and modern 26.1.2 fixtures.
                // This includes legacy-1.21.11-nms, legacy-reflection, incompatible-missing and legacy-api.
                if (!old1218 && !modern) {
                    selected.add(p);
                }
            } else {
                // Paper 26.1.2 groups: deploy every fixture jar (legacy 1.21.11/1.21.8, reflection,
                // modern, incompatible-missing, legacy-api) unless deploy-<GROUP>.txt overrides.
                selected.add(p);
            }
        }
        return selected;
    }

    private static void copyIfNeeded(Path src, Path dst) throws IOException {
        if (!Files.isRegularFile(src)) {
            return;
        }
        if (Files.isRegularFile(dst) && Files.size(dst) == Files.size(src)) {
            return;
        }
        if (dst.getParent() != null) {
            Files.createDirectories(dst.getParent());
        }
        Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void copyTreeIfNeeded(Path srcDir, Path dstDir) throws IOException {
        Files.createDirectories(dstDir);
        try (Stream<Path> stream = Files.walk(srcDir)) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                Path target = dstDir.resolve(srcDir.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else if (Files.isRegularFile(p)) {
                    copyIfNeeded(p, target);
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Server specifications
    // ------------------------------------------------------------------

    static final class ServerSpec {
        final String group;
        final String name;
        final String minecraftVersion;
        final String bootstrapRel;
        final int port;
        final boolean useViaPlugin;
        final String label;
        final Path serverDir;
        boolean consent;

        ServerSpec(String group, String name, String minecraftVersion, String bootstrapRel, int port,
                   boolean useViaPlugin, String label, Path serverDir) {
            this.group = group;
            this.name = name;
            this.minecraftVersion = minecraftVersion;
            this.bootstrapRel = bootstrapRel;
            this.port = port;
            this.useViaPlugin = useViaPlugin;
            this.label = label;
            this.serverDir = serverDir;
        }

        static ServerSpec forGroup(String group, Path projectRoot) {
            Path serversRoot = projectRoot.resolve("test-fixtures/servers").normalize();
            switch (group) {
                case "B":
                    return new ServerSpec("B", "paper-26.1.2-b", "26.1.2", ".cache/paper-bootstrap-26.1.2", 25575,
                            false, "Paper 26.1.2 WITHOUT ViaPlugin + legacy plugins (baseline: expected failures)",
                            serversRoot.resolve("paper-26.1.2-b"));
                case "C":
                    return new ServerSpec("C", "paper-26.1.2-c", "26.1.2", ".cache/paper-bootstrap-26.1.2", 25576,
                            true, "Paper 26.1.2 WITH ViaPlugin (javaagent + plugin) + legacy plugins",
                            serversRoot.resolve("paper-26.1.2-c"));
                case "A":
                    return new ServerSpec("A", "paper-1.21.11-a", "1.21.11", ".cache/paper-bootstrap-1.21.11", 25574,
                            false, "Paper 1.21.11 baseline + legacy 1.21.11 plugins (no ViaPlugin)",
                            serversRoot.resolve("paper-1.21.11-a"));
                default:
                    throw new IllegalArgumentException("Unknown group: " + group);
            }
        }
    }
}
