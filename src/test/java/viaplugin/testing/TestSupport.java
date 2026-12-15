package viaplugin.testing;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Small, dependency-free helpers shared by the ViaPlugin test harness main classes.
 *
 * <p>This class intentionally uses only the JDK. It never touches {@code eula.txt} for
 * writing: {@link #eulaAccepted(Path)} only reads an existing file.</p>
 */
final class TestSupport {
    static final String ENV_EULA_CONSENT = "VIAPLUGIN_EULA_CONSENT";
    static final String PROP_EULA_CONSENT = "viaplugin.eulaConsent";

    private TestSupport() {
    }

    // ------------------------------------------------------------------
    // Command line
    // ------------------------------------------------------------------

    static final class CliArgs {
        final Map<String, String> values = new LinkedHashMap<>();
        final Set<String> flags = new LinkedHashSet<>();

        static CliArgs parse(String[] args) {
            CliArgs out = new CliArgs();
            if (args == null) {
                return out;
            }
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if (arg == null) {
                    continue;
                }
                if (!arg.startsWith("--")) {
                    continue;
                }
                String body = arg.substring(2);
                int eq = body.indexOf('=');
                if (eq >= 0) {
                    out.values.put(body.substring(0, eq), body.substring(eq + 1));
                    continue;
                }
                if (i + 1 < args.length && args[i + 1] != null && !args[i + 1].startsWith("--")) {
                    out.values.put(body, args[++i]);
                } else {
                    out.flags.add(body);
                }
            }
            return out;
        }

        String get(String key, String defaultValue) {
            String v = values.get(key);
            return v == null ? defaultValue : v;
        }

        int getInt(String key, int defaultValue) {
            String v = values.get(key);
            if (v == null) {
                return defaultValue;
            }
            try {
                return Integer.parseInt(v.trim());
            } catch (NumberFormatException e) {
                return defaultValue;
            }
        }

        boolean flag(String key) {
            return flags.contains(key);
        }
    }

    static Path resolveProjectRoot(CliArgs cli) {
        String raw = cli.get("project-root", null);
        if (raw == null || raw.isBlank()) {
            raw = System.getProperty("viaplugin.projectRoot", null);
        }
        Path root;
        if (raw == null || raw.isBlank()) {
            root = Paths.get("").toAbsolutePath();
        } else {
            root = Paths.get(raw).toAbsolutePath();
        }
        try {
            return root.normalize().toRealPath();
        } catch (IOException e) {
            return root.normalize();
        }
    }

    // ------------------------------------------------------------------
    // EULA gate (read-only)
    // ------------------------------------------------------------------

    /**
     * Explicit consent through the command line flag, the system property
     * {@code -Dviaplugin.eulaConsent=true}, or the environment variable
     * {@code VIAPLUGIN_EULA_CONSENT=true}.
     */
    static boolean explicitEulaConsent(CliArgs cli) {
        if (cli.flag("eula-consent") || "true".equalsIgnoreCase(cli.get("eula-consent", "false").trim())) {
            return true;
        }
        if (Boolean.parseBoolean(System.getProperty(PROP_EULA_CONSENT, "false"))) {
            return true;
        }
        return "true".equalsIgnoreCase(String.valueOf(System.getenv(ENV_EULA_CONSENT)).trim());
    }

    /**
     * Reads an existing {@code eula.txt} in {@code serverDir} and returns whether it declares
     * {@code eula=true}. This method NEVER creates, modifies, or deletes the file, and never
     * creates the directory.
     */
    static boolean eulaAccepted(Path serverDir) {
        if (serverDir == null) {
            return false;
        }
        Path file = serverDir.resolve("eula.txt");
        if (!Files.isRegularFile(file)) {
            return false;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String s = line.trim();
                if (s.isEmpty() || s.startsWith("#") || s.startsWith("!")) {
                    continue;
                }
                int eq = s.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = s.substring(0, eq).trim();
                String value = s.substring(eq + 1).trim();
                if ("eula".equalsIgnoreCase(key) && "true".equalsIgnoreCase(value)) {
                    return true;
                }
            }
        } catch (IOException e) {
            return false;
        }
        return false;
    }

    static String eulaReason() {
        return "EULA consent not granted: no --eula-consent flag, no -Dviaplugin.eulaConsent=true / "
                + "VIAPLUGIN_EULA_CONSENT=true, and no existing eula.txt with eula=true in the target "
                + "server directory. The harness never creates or modifies eula.txt and did not create "
                + "server directories or start Paper.";
    }

    // ------------------------------------------------------------------
    // Time, hashing, text
    // ------------------------------------------------------------------

    static String timestamp() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS).toString();
    }

    static long agentLogSize(Path dir) {
        return dir.resolve("plugins/ViaPlugin/logs/agent.log").toFile().length();
    }

    static String newPackDigest(Path dir, long offset) {
        try (var in = Files.newInputStream(dir.resolve("plugins/ViaPlugin/logs/agent.log"))) {
            in.skipNBytes(offset);
            var match = java.util.regex.Pattern.compile("Loaded mapping engine: .* sha256=([a-f0-9]{64})")
                    .matcher(new String(in.readNBytes(1048576), java.nio.charset.StandardCharsets.UTF_8));
            return match.find() ? match.group(1) : "";
        } catch (java.io.IOException e) {
            return "UNVERIFIED " + e;
        }
    }

    static String sha256(Path file) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            try (java.io.InputStream in = Files.newInputStream(file)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                }
            }
            return hex(md.digest());
        } catch (IOException | NoSuchAlgorithmException e) {
            return "ERROR:" + e.getClass().getSimpleName();
        }
    }

    static String sha256(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return hex(md.digest(data));
        } catch (NoSuchAlgorithmException e) {
            return "ERROR:" + e.getClass().getSimpleName();
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max) + "...(truncated, " + s.length() + " chars)";
    }

    static void writeText(Path file, String content) {
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.writeString(file, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to write " + file + ": " + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------------
    // JSON writer (no external dependency)
    // ------------------------------------------------------------------

    static String toJson(Object value) {
        StringBuilder sb = new StringBuilder(1024);
        writeJson(sb, value, 0);
        sb.append('\n');
        return sb.toString();
    }

    private static void writeJson(StringBuilder sb, Object value, int indent) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String s) {
            writeString(sb, s);
        } else if (value instanceof Boolean b) {
            sb.append(b ? "true" : "false");
        } else if (value instanceof Number n) {
            if (n instanceof Double d && (d.isNaN() || d.isInfinite())) {
                sb.append("null");
            } else if (n instanceof Float f && (f.isNaN() || f.isInfinite())) {
                sb.append("null");
            } else {
                sb.append(n.toString());
            }
        } else if (value instanceof Map<?, ?> map) {
            if (map.isEmpty()) {
                sb.append("{}");
                return;
            }
            sb.append("{\n");
            int i = 0;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                indent(sb, indent + 1);
                writeString(sb, String.valueOf(e.getKey()));
                sb.append(": ");
                writeJson(sb, e.getValue(), indent + 1);
                if (++i < map.size()) {
                    sb.append(',');
                }
                sb.append('\n');
            }
            indent(sb, indent);
            sb.append('}');
        } else if (value instanceof Iterable<?> it) {
            List<Object> items = new ArrayList<>();
            for (Object o : it) {
                items.add(o);
            }
            if (items.isEmpty()) {
                sb.append("[]");
                return;
            }
            sb.append("[\n");
            for (int i = 0; i < items.size(); i++) {
                indent(sb, indent + 1);
                writeJson(sb, items.get(i), indent + 1);
                if (i + 1 < items.size()) {
                    sb.append(',');
                }
                sb.append('\n');
            }
            indent(sb, indent);
            sb.append(']');
        } else if (value.getClass().isArray()) {
            List<Object> items = new ArrayList<>();
            int len = java.lang.reflect.Array.getLength(value);
            for (int i = 0; i < len; i++) {
                items.add(java.lang.reflect.Array.get(value, i));
            }
            writeJson(sb, items, indent);
        } else {
            writeString(sb, String.valueOf(value));
        }
    }

    private static void indent(StringBuilder sb, int level) {
        for (int i = 0; i < level; i++) {
            sb.append("  ");
        }
    }

    private static void writeString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    // ------------------------------------------------------------------
    // Map/list builders and environment description
    // ------------------------------------------------------------------

    static Map<String, Object> map() {
        return new LinkedHashMap<>();
    }

    static Map<String, Object> map(Object... keyValues) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (keyValues.length % 2 != 0) {
            throw new IllegalArgumentException("Expected key/value pairs");
        }
        for (int i = 0; i < keyValues.length; i += 2) {
            m.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return m;
    }

    static List<Object> list(Object... items) {
        List<Object> l = new ArrayList<>();
        for (Object o : items) {
            l.add(o);
        }
        return l;
    }

    static Map<String, Object> environment() {
        Runtime rt = Runtime.getRuntime();
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("javaVersion", System.getProperty("java.version", "unknown"));
        env.put("javaVendor", System.getProperty("java.vendor", "unknown"));
        env.put("javaVm", System.getProperty("java.vm.name", "unknown"));
        env.put("osName", System.getProperty("os.name", "unknown"));
        env.put("osVersion", System.getProperty("os.version", "unknown"));
        env.put("osArch", System.getProperty("os.arch", "unknown"));
        env.put("availableProcessors", rt.availableProcessors());
        env.put("maxHeapBytes", rt.maxMemory());
        env.put("timestamp", timestamp());
        return env;
    }

    static long safeSize(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return -1;
        }
    }

    static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String stackTrace(Throwable t) {
        StringBuilder sb = new StringBuilder();
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth < 4) {
            if (depth > 0) {
                sb.append(" <- ");
            }
            sb.append(cur.getClass().getName());
            if (cur.getMessage() != null) {
                sb.append(": ").append(cur.getMessage());
            }
            cur = cur.getCause();
            depth++;
        }
        return sb.toString();
    }
}
