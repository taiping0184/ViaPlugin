package viaplugin.paper;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import viaplugin.core.PluginFiles;
import viaplugin.core.TransformState;
import viaplugin.core.ViaConstants;
import viaplugin.scan.Finding;
import viaplugin.scan.FindingCategory;
import viaplugin.scan.PluginMetadata;
import viaplugin.scan.ScanReport;
import viaplugin.scan.ViaScanner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/** /viaplugin management command with Chinese/English feedback and tab completion. */
final class ViaCommand implements CommandExecutor, TabCompleter {
    private static final List<String> SUBCOMMANDS = List.of("help", "scan", "list", "info", "diagnose",
            "report", "enable", "disable", "restore", "cache");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC);

    private final ViaPluginPlugin plugin;
    private final Messages msg;
    private final AgentBridge bridge;
    private final Path pluginsDir;
    private final Path dataDir;
    private final ViaScanner scanner;
    private final Map<String, ScanReport> scanCache = new LinkedHashMap<>();

    ViaCommand(ViaPluginPlugin plugin, Messages msg, AgentBridge bridge, Path pluginsDir, Path dataDir) {
        this.plugin = plugin;
        this.msg = msg;
        this.bridge = bridge;
        this.pluginsDir = pluginsDir.toAbsolutePath().normalize();
        this.dataDir = dataDir.toAbsolutePath().normalize();
        this.scanner = new ViaScanner();
    }

    private Path cacheDir() {
        return dataDir.resolve("cache");
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("viaplugin.command")) {
            sender.sendMessage(msg.prefixed("no-permission"));
            return true;
        }
        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        try {
            switch (sub) {
                case "help" -> help(sender);
                case "scan" -> scan(sender, args);
                case "list" -> list(sender);
                case "info" -> info(sender, args);
                case "diagnose" -> diagnose(sender, args);
                case "report" -> report(sender);
                case "enable" -> setHandling(sender, args, true);
                case "disable" -> setHandling(sender, args, false);
                case "restore" -> restore(sender, args);
                case "cache" -> cache(sender, args);
                default -> sender.sendMessage(msg.prefixed("unknown-subcommand", sub));
            }
        } catch (Exception e) {
            sender.sendMessage(msg.raw("prefix") + "Internal error: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            plugin.getLogger().warning("Command failed: " + e);
        }
        return true;
    }

    private void help(CommandSender sender) {
        sender.sendMessage(msg.raw("prefix") + msg.raw("help-header"));
        for (String line : msg.list("help")) {
            sender.sendMessage(line);
        }
    }

    private List<Path> pluginJars() {
        return PluginFiles.listPluginJars(pluginsDir);
    }

    private Path resolveJar(String query) {
        if (query == null || query.isBlank()) {
            return null;
        }
        String wanted = query.trim().toLowerCase(Locale.ROOT);
        String wantedJar = wanted.endsWith(".jar") ? wanted : wanted + ".jar";
        List<Path> jars = pluginJars();
        for (Path jar : jars) {
            if (jar.getFileName().toString().toLowerCase(Locale.ROOT).equals(wantedJar)) {
                return jar;
            }
        }
        // Compare plugin metadata names (scans are cached).
        for (Path jar : jars) {
            ScanReport report = ensureScan(jar, false);
            if (report != null && report.metadata().name().equalsIgnoreCase(wanted)) {
                return jar;
            }
        }
        for (Path jar : jars) {
            if (PluginFiles.baseName(jar).equalsIgnoreCase(wanted)) {
                return jar;
            }
        }
        return null;
    }

    private ScanReport ensureScan(Path jar, boolean refresh) {
        String key = jar.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!refresh && scanCache.containsKey(key)) {
            return scanCache.get(key);
        }
        try {
            ScanReport report = scanner.scan(jar);
            if (report != null) {
                scanCache.put(key, report);
            }
            return report;
        } catch (Exception e) {
            plugin.getLogger().warning("Scan failed for " + jar.getFileName() + ": " + e);
            return null;
        }
    }

    private JsonObject snapshot() {
        String json = bridge.snapshotJson();
        if (json == null) {
            return null;
        }
        try {
            JsonElement el = JsonParser.parseString(json);
            return el.isJsonObject() ? el.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private JsonObject agentPluginStats(String jarName) {
        String json = bridge.pluginJson(jarName);
        if (json == null) {
            return null;
        }
        try {
            JsonElement el = JsonParser.parseString(json);
            return el.isJsonObject() ? el.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static long longValue(JsonObject obj, String key) {
        if (obj == null) {
            return 0;
        }
        JsonElement el = obj.get(key);
        try {
            return el == null ? 0 : el.getAsLong();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static String stringValue(JsonObject obj, String key, String fallback) {
        if (obj == null) {
            return fallback;
        }
        JsonElement el = obj.get(key);
        return el != null && el.isJsonPrimitive() ? el.getAsString() : fallback;
    }

    private void scan(CommandSender sender, String[] args) {
        if (!sender.hasPermission("viaplugin.scan") && !sender.hasPermission("viaplugin.admin")) {
            sender.sendMessage(msg.prefixed("no-permission"));
            return;
        }
        if (args.length >= 2) {
            Path jar = resolveJar(args[1]);
            if (jar == null) {
                sender.sendMessage(msg.prefixed("plugin-not-found", args[1]));
                return;
            }
            ScanReport report = ensureScan(jar, true);
            if (report == null) {
                sender.sendMessage(msg.raw("prefix") + "Scan failed for " + jar.getFileName());
                return;
            }
            sender.sendMessage(msg.raw("prefix") + msg.get("scan-one-header", jar.getFileName()));
            for (String line : report.summary().split("\\R")) {
                sender.sendMessage(line);
            }
            return;
        }
        List<Path> jars = pluginJars();
        sender.sendMessage(msg.prefixed("scan-start", jars.size()));
        Map<FindingCategory, Integer> totals = new java.util.EnumMap<>(FindingCategory.class);
        int pluginCount = 0;
        for (Path jar : jars) {
            ScanReport report = ensureScan(jar, true);
            if (report == null) {
                sender.sendMessage("  " + jar.getFileName() + " - scan failed");
                continue;
            }
            pluginCount++;
            for (Map.Entry<FindingCategory, Integer> e : report.countsByCategory().entrySet()) {
                totals.merge(e.getKey(), e.getValue(), Integer::sum);
            }
            sender.sendMessage(msg.get("scan-line", jar.getFileName(), report.findings().size())
                    + " [" + report.compatibilityStatus() + "]");
        }
        JsonObject snap = snapshot();
        JsonObject counters = snap != null && snap.has("counters") && snap.get("counters").isJsonObject()
                ? snap.getAsJsonObject("counters") : null;
        sender.sendMessage(msg.prefixed("scan-summary", pluginCount,
                longValue(counters, "classesTransformed"),
                totals.getOrDefault(FindingCategory.AUTO_TRANSFORMABLE, 0),
                totals.getOrDefault(FindingCategory.CONFIRMED_INCOMPATIBLE, 0),
                totals.getOrDefault(FindingCategory.NEEDS_DEDICATED_PATCH, 0),
                totals.getOrDefault(FindingCategory.POTENTIAL_RISK, 0),
                totals.getOrDefault(FindingCategory.UNSAFE_UNFIXABLE, 0)));
        if (!bridge.available()) {
            sender.sendMessage(msg.prefixed("agent-unavailable"));
        }
    }

    private String pluginState(Path jar, ScanReport report, JsonObject stats) {
        String jarName = jar.getFileName().toString().toLowerCase(Locale.ROOT);
        TransformState state = TransformState.load(dataDir);
        if (state.isDisabled(jarName)) {
            return msg.raw("status-disabled");
        }
        if (stats != null) {
            if (longValue(stats, "classesUnsupported") > 0) {
                return msg.raw("status-unsupported");
            }
            if (longValue(stats, "classesTransformed") > 0) {
                return msg.raw("status-transformed");
            }
            if (longValue(stats, "classesUnchanged") > 0) {
                return msg.raw("status-unchanged");
            }
            if (!bridge.available()) {
                return msg.raw("status-no-agent");
            }
            return msg.raw("status-no-scan");
        }
        if (!bridge.available()) {
            return msg.raw("status-no-agent");
        }
        if (report != null) {
            return report.compatibilityStatus();
        }
        return msg.raw("status-no-scan");
    }

    private void list(CommandSender sender) {
        List<Path> jars = pluginJars();
        sender.sendMessage(msg.prefixed("list-header", jars.size()));
        for (Path jar : jars) {
            ScanReport report = ensureScan(jar, false);
            JsonObject stats = agentPluginStats(jar.getFileName().toString());
            String state = pluginState(jar, report, stats);
            sender.sendMessage(msg.get("list-line", jar.getFileName(), state,
                    longValue(stats, "classesTransformed"), longValue(stats, "classesUnsupported")));
        }
        if (!bridge.available()) {
            sender.sendMessage(msg.prefixed("agent-unavailable"));
        }
    }

    private void info(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage(msg.prefixed("unknown-subcommand", "info"));
            return;
        }
        Path jar = resolveJar(args[1]);
        if (jar == null) {
            sender.sendMessage(msg.prefixed("plugin-not-found", args[1]));
            return;
        }
        ScanReport report = ensureScan(jar, false);
        JsonObject stats = agentPluginStats(jar.getFileName().toString());
        sender.sendMessage(msg.raw("prefix") + msg.get("plugin-info-header", jar.getFileName()));
        if (report != null) {
            PluginMetadata meta = report.metadata();
            line(sender, msg.raw("info-jar"), jar.getFileName().toString());
            line(sender, "Name", meta.name());
            line(sender, "Version", meta.version());
            line(sender, msg.raw("info-main"), meta.main());
            line(sender, msg.raw("info-api-version"), meta.apiVersion().isEmpty() ? "<none>" : meta.apiVersion());
            line(sender, msg.raw("info-sha256"), report.sha256() == null ? "<unavailable>" : report.sha256());
            line(sender, msg.raw("info-classes"), String.valueOf(report.totalClassCount()));
            line(sender, msg.raw("info-embedded"), String.valueOf(report.nestedJars().size()));
            line(sender, msg.raw("info-scan-status"), report.compatibilityStatus());
            line(sender, msg.raw("info-findings"), String.valueOf(report.findings().size()));
        } else {
            line(sender, msg.raw("info-jar"), jar.getFileName().toString());
            line(sender, msg.raw("info-scan-status"), "SCAN_FAILED");
        }
        line(sender, msg.raw("info-agent-status"), pluginState(jar, report, stats));
        if (stats != null) {
            line(sender, "Agent transformed classes", String.valueOf(longValue(stats, "classesTransformed")));
            line(sender, "Agent unsupported classes", String.valueOf(longValue(stats, "classesUnsupported")));
        }
    }

    private void line(CommandSender sender, String key, String value) {
        sender.sendMessage(msg.get("plugin-info-line", key, value));
    }

    private void diagnose(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage(msg.prefixed("unknown-subcommand", "diagnose"));
            return;
        }
        Path jar = resolveJar(args[1]);
        if (jar == null) {
            sender.sendMessage(msg.prefixed("plugin-not-found", args[1]));
            return;
        }
        ScanReport report = ensureScan(jar, false);
        sender.sendMessage(msg.raw("prefix") + msg.get("diagnose-header", jar.getFileName()));
        boolean any = false;
        if (report != null && !report.findings().isEmpty()) {
            any = true;
            int printed = 0;
            for (Finding f : report.findings()) {
                if (printed++ >= 60) {
                    sender.sendMessage("  ... (" + (report.findings().size() - printed + 1) + " more; see /viaplugin report)");
                    break;
                }
                sender.sendMessage(msg.get("diagnose-finding", f.category(), f.kind(),
                        f.location().isEmpty() ? "-" : f.location(), f.detail()));
            }
        }
        JsonObject stats = agentPluginStats(jar.getFileName().toString());
        JsonArray issues = stats != null && stats.has("issues") && stats.get("issues").isJsonArray()
                ? stats.getAsJsonArray("issues") : null;
        if (issues != null && !issues.isEmpty()) {
            any = true;
            sender.sendMessage(msg.raw("prefix") + msg.get("diagnose-agent-issues", issues.size()));
            int printed = 0;
            for (JsonElement el : issues) {
                if (printed++ >= 40) {
                    break;
                }
                if (el.isJsonObject()) {
                    JsonObject issue = el.getAsJsonObject();
                    sender.sendMessage("  - [" + stringValue(issue, "kind", "?") + "] "
                            + stringValue(issue, "class", "?") + " :: " + stringValue(issue, "message", ""));
                }
            }
        } else if (bridge.available()) {
            sender.sendMessage(msg.raw("prefix") + msg.raw("diagnose-agent-none"));
        }
        if (!any) {
            sender.sendMessage(msg.raw("prefix") + msg.raw("diagnose-no-findings"));
        }
        if (!bridge.available()) {
            sender.sendMessage(msg.prefixed("agent-unavailable"));
        }
    }

    private void report(CommandSender sender) {
        Instant now = Instant.now();
        JsonObject root = new JsonObject();
        root.addProperty("reportVersion", "viaplugin-report/1");
        root.addProperty("generatedAt", now.toString());
        root.addProperty("viapluginVersion", ViaConstants.VERSION);
        root.addProperty("targetServer", ViaConstants.TARGET_SERVER);
        root.addProperty("agentLoaded", bridge.available());
        root.addProperty("note", "Static scan and agent counters only. No real-server runtime verification is implied.");
        JsonObject snap = snapshot();
        if (snap != null) {
            root.add("agent", snap);
        }
        JsonArray plugins = new JsonArray();
        int pluginCount = 0;
        for (Path jar : pluginJars()) {
            ScanReport report = ensureScan(jar, false);
            if (report == null) {
                continue;
            }
            pluginCount++;
            JsonObject entry = new JsonObject();
            entry.addProperty("jar", jar.getFileName().toString());
            entry.addProperty("sha256", report.sha256());
            entry.addProperty("runtimeVerification", "UNTESTED");
            JsonObject scan = JsonParser.parseString(report.toJson()).getAsJsonObject();
            entry.add("scan", scan);
            JsonObject stats = agentPluginStats(jar.getFileName().toString());
            if (stats != null) {
                entry.add("agent", stats);
            }
            plugins.add(entry);
        }
        root.add("plugins", plugins);
        Path dir = dataDir.resolve("reports");
        Path file = dir.resolve("report-" + FILE_TIME.format(now) + ".json");
        try {
            Files.createDirectories(dir);
            Path normalized = file.toAbsolutePath().normalize();
            if (!normalized.startsWith(dataDir)) {
                sender.sendMessage(msg.raw("prefix") + "Refusing to write report outside the ViaPlugin data directory.");
                return;
            }
            Files.writeString(normalized, GSON.toJson(root), StandardCharsets.UTF_8);
            sender.sendMessage(msg.prefixed("report-header", normalized.toString()));
            sender.sendMessage(msg.prefixed("report-saved", normalized.toString()));
            JsonObject counters = snap != null && snap.has("counters") && snap.get("counters").isJsonObject()
                    ? snap.getAsJsonObject("counters") : null;
            sender.sendMessage(msg.prefixed("report-summary", pluginCount,
                    longValue(counters, "classesTransformed"), longValue(counters, "classesUnsupported"),
                    longValue(counters, "transformFailures")));
        } catch (IOException e) {
            sender.sendMessage(msg.raw("prefix") + "Failed to write report: " + e.getMessage());
        }
    }

    private boolean isDisabledAnywhere(String jarName) {
        boolean stateDisabled = TransformState.load(dataDir).isDisabled(jarName);
        boolean configDisabled = plugin.getConfig().getStringList("plugins.disabled").stream()
                .anyMatch(n -> TransformState.normalize(n).equals(jarName));
        return stateDisabled || configDisabled;
    }

    private void updateDisabledState(String jarName, boolean disabled) {
        TransformState state = TransformState.load(dataDir);
        Set<String> names = new TreeSet<>(state.disabled());
        if (disabled) {
            names.add(jarName);
        } else {
            names.removeIf(n -> TransformState.normalize(n).equals(jarName));
        }
        if (!state.saveDisabled(names)) {
            plugin.getLogger().warning("Failed to persist state.json for " + jarName);
        }
        plugin.reloadConfig();
        List<String> configList = new ArrayList<>(plugin.getConfig().getStringList("plugins.disabled"));
        configList.removeIf(n -> TransformState.normalize(n).equals(jarName));
        if (disabled) {
            configList.add(jarName);
        }
        plugin.getConfig().set("plugins.disabled", configList);
        plugin.saveConfig();
    }

    private void setHandling(CommandSender sender, String[] args, boolean enable) {
        if (!sender.hasPermission("viaplugin.admin")) {
            sender.sendMessage(msg.prefixed("no-permission"));
            return;
        }
        if (args.length < 2) {
            sender.sendMessage(msg.prefixed("unknown-subcommand", enable ? "enable" : "disable"));
            return;
        }
        Path jar = resolveJar(args[1]);
        if (jar == null) {
            sender.sendMessage(msg.prefixed("plugin-not-found", args[1]));
            return;
        }
        String jarName = jar.getFileName().toString().toLowerCase(Locale.ROOT);
        boolean disabled = isDisabledAnywhere(jarName);
        if (enable) {
            if (!disabled) {
                sender.sendMessage(msg.prefixed("enable-noop", jar.getFileName()));
                return;
            }
            updateDisabledState(jarName, false);
            sender.sendMessage(msg.prefixed("enable-done", jar.getFileName()));
        } else {
            if (disabled) {
                sender.sendMessage(msg.prefixed("disable-noop", jar.getFileName()));
                return;
            }
            updateDisabledState(jarName, true);
            sender.sendMessage(msg.prefixed("disable-done", jar.getFileName()));
        }
        sender.sendMessage(msg.raw("prefix") + msg.raw("restart-required"));
        sender.sendMessage(msg.raw("prefix") + msg.raw("safe-no-hot-unload"));
    }

    private void restore(CommandSender sender, String[] args) {
        if (!sender.hasPermission("viaplugin.admin")) {
            sender.sendMessage(msg.prefixed("no-permission"));
            return;
        }
        if (args.length < 2) {
            sender.sendMessage(msg.prefixed("unknown-subcommand", "restore"));
            return;
        }
        Path jar = resolveJar(args[1]);
        if (jar == null) {
            sender.sendMessage(msg.prefixed("plugin-not-found", args[1]));
            return;
        }
        String jarName = jar.getFileName().toString().toLowerCase(Locale.ROOT);
        String sha = CacheFiles.digestOf(jar);
        boolean removedAny = false;
        if (sha != null) {
            if (bridge.available()) {
                removedAny = bridge.clearPluginCache(sha);
            }
            int fallback = CacheFiles.deleteByPluginSha(dataDir, cacheDir(), sha);
            removedAny = removedAny || fallback > 0;
        }
        updateDisabledState(jarName, false);
        if (removedAny) {
            sender.sendMessage(msg.prefixed("restore-done", jar.getFileName()));
        } else {
            sender.sendMessage(msg.prefixed("restore-no-cache", jar.getFileName()));
        }
        sender.sendMessage(msg.raw("prefix") + msg.raw("restart-required"));
    }

    private void cache(CommandSender sender, String[] args) {
        Path cacheDir = cacheDir();
        Path normalizedData = dataDir.toAbsolutePath().normalize();
        Path normalizedCache = cacheDir.toAbsolutePath().normalize();
        if (!normalizedCache.startsWith(normalizedData) || normalizedCache.equals(normalizedData)) {
            sender.sendMessage(msg.prefixed("cache-clear-denied"));
            return;
        }
        if (args.length >= 2 && args[1].equalsIgnoreCase("clear")) {
            if (!sender.hasPermission("viaplugin.admin")) {
                sender.sendMessage(msg.prefixed("no-permission"));
                return;
            }
            boolean ok;
            if (bridge.available()) {
                ok = bridge.clearCache();
                if (!ok) {
                    ok = CacheFiles.clear(normalizedData, normalizedCache);
                }
            } else {
                ok = CacheFiles.clear(normalizedData, normalizedCache);
            }
            sender.sendMessage(msg.prefixed(ok ? "cache-cleared" : "cache-clear-failed"));
            return;
        }
        CacheFiles.Stats stats = CacheFiles.stats(normalizedCache);
        sender.sendMessage(msg.prefixed("cache-header", stats.files(), (stats.bytes() + 1023) / 1024));
        JsonObject snap = snapshot();
        if (snap != null) {
            JsonObject counters = snap.has("counters") && snap.get("counters").isJsonObject()
                    ? snap.getAsJsonObject("counters") : null;
            sender.sendMessage("  Agent cache hits: " + longValue(counters, "cacheHits")
                    + ", misses: " + longValue(counters, "cacheMisses")
                    + ", cache enabled: " + (snap.has("cacheEnabled") && snap.get("cacheEnabled").getAsBoolean()));
        } else {
            sender.sendMessage(msg.prefixed("agent-unavailable"));
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 0) {
            return SUBCOMMANDS;
        }
        if (args.length == 1) {
            return filter(SUBCOMMANDS, args[0]);
        }
        if (args.length == 2) {
            String sub = args[0].toLowerCase(Locale.ROOT);
            if (sub.equals("cache")) {
                return filter(List.of("clear"), args[1]);
            }
            if (List.of("scan", "info", "diagnose", "enable", "disable", "restore").contains(sub)) {
                List<String> names = new ArrayList<>();
                for (Path jar : pluginJars()) {
                    names.add(jar.getFileName().toString());
                }
                return filter(names, args[1]);
            }
        }
        return List.of();
    }

    private static List<String> filter(List<String> options, String prefix) {
        String p = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        List<String> result = new ArrayList<>();
        for (String option : options) {
            if (option.toLowerCase(Locale.ROOT).startsWith(p)) {
                result.add(option);
            }
        }
        return result;
    }
}
