package viaplugin.viamapping;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Resource manager for Paper artifacts: verified version catalog, local cache inspection,
 * resumable HTTP download with SHA-256 verification, offline-only behavior, and isolated
 * Paperclip bootstrap (which stops at the EULA check; this class never sets eula=true).
 */
public final class PaperResources {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final String CATALOG = "/viamapping/versions.json";

    public record VersionEntry(String version, int latestBuild, String channel, String sha256, String downloadUrl,
                               int javaRequirement) {
    }

    public record LocalResource(String version, boolean bootstrapped, boolean paperJar, boolean serverJar,
                                boolean apiJar, boolean reobfTiny, String serverJarPath, String apiJarPath,
                                String reobfPath, String serverJarSha256, String apiJarSha256, String reobfSha256,
                                String paperJarSha256, long paperJarSize, String status) {
    }

    private PaperResources() {
    }

    public static List<VersionEntry> catalog() throws IOException {
        try (InputStream in = PaperResources.class.getResourceAsStream(CATALOG)) {
            if (in == null) {
                throw new IOException("Embedded version catalog missing: " + CATALOG);
            }
            JsonObject root = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            List<VersionEntry> out = new ArrayList<>();
            for (JsonElement e : root.getAsJsonArray("versions")) {
                JsonObject o = e.getAsJsonObject();
                out.add(new VersionEntry(o.get("version").getAsString(), o.get("latestBuild").getAsInt(),
                        o.get("channel").getAsString(), o.get("sha256").getAsString(),
                        o.get("downloadUrl").getAsString(), o.get("javaRequirement").getAsInt()));
            }
            out.sort(Comparator.comparing(VersionEntry::version, MappingGenerator::compareVersions));
            return out;
        }
    }

    public static List<String> absentCatalogVersions() throws IOException {
        try (InputStream in = PaperResources.class.getResourceAsStream(CATALOG)) {
            if (in == null) return List.of();
            JsonObject root = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            List<String> out = new ArrayList<>();
            if (root.has("absent")) {
                for (JsonElement e : root.getAsJsonArray("absent")) out.add(e.getAsString());
            }
            return out;
        }
    }

    public static VersionEntry catalogEntry(String version) throws IOException {
        for (VersionEntry e : catalog()) {
            if (e.version().equals(version)) return e;
        }
        return null;
    }

    public static Path bootstrapDir(Path workspace, String version) {
        return workspace.resolve(".cache").resolve("paper-bootstrap-" + version);
    }

    public static LocalResource inspect(Path workspace, String version) {
        Path dir = bootstrapDir(workspace, version);
        Path server = dir.resolve("versions").resolve(version).resolve("paper-" + version + ".jar");
        Path tiny = dir.resolve("META-INF").resolve("mappings").resolve("reobf.tiny");
        Path paper = dir.resolve("paper.jar");
        Path api = null;
        Path libs = dir.resolve("libraries");
        if (Files.isDirectory(libs)) {
            try (Stream<Path> s = Files.walk(libs, 8)) {
                api = s.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().matches("paper-api-.+\\.jar"))
                        .max(Comparator.comparing(p -> p.getFileName().toString())).orElse(null);
            } catch (IOException ignored) {
                // missing
            }
        }
        boolean hasPaper = Files.isRegularFile(paper);
        boolean hasServer = Files.isRegularFile(server);
        boolean hasApi = api != null && Files.isRegularFile(api);
        boolean hasTiny = Files.isRegularFile(tiny);
        boolean bootstrapped = hasServer && hasApi;
        String status;
        if (bootstrapped) {
            status = "available";
        } else if (hasPaper) {
            status = "paperclip-cached-not-bootstrapped";
        } else {
            status = "missing";
        }
        try {
            return new LocalResource(version, bootstrapped, hasPaper, hasServer, hasApi, hasTiny,
                    hasServer ? server.toString() : null, hasApi ? api.toString() : null,
                    hasTiny ? tiny.toString() : null, hasServer ? sha(server) : null,
                    hasApi ? sha(api) : null, hasTiny ? sha(tiny) : null,
                    hasPaper ? sha(paper) : null, hasPaper ? Files.size(paper) : 0, status);
        } catch (IOException e) {
            return new LocalResource(version, bootstrapped, hasPaper, hasServer, hasApi, hasTiny,
                    hasServer ? server.toString() : null, hasApi ? api.toString() : null,
                    hasTiny ? tiny.toString() : null, null, null, null, null, hasPaper ? 1 : 0,
                    "error: " + e.getMessage());
        }
    }

    /**
     * Ensures a version is materialized in the local bootstrap cache. In offline mode only existing
     * complete resources are accepted; in online mode a missing/invalid Paperclip jar is downloaded
     * with resume/retry/checksum verification and bootstrapped in isolation (eula=false, never starts
     * the game server). Existing complete resources are never re-downloaded.
     */
    public static LocalResource fetch(Path workspace, String version, boolean offline) throws Exception {
        LocalResource local = inspect(workspace, version);
        if (local.bootstrapped()) {
            writeResourceManifest(workspace, version, local, "cache-hit");
            return local;
        }
        VersionEntry entry = catalogEntry(version);
        if (entry == null) {
            throw new IOException("Version " + version + " is not in the verified Paper catalog (see versions.json). "
                    + "Absent official versions: " + absentCatalogVersions());
        }
        if (offline) {
            throw new IOException("Offline mode: " + version + " resources are not complete in " + bootstrapDir(workspace, version)
                    + " (status=" + local.status() + ")");
        }
        Path dir = bootstrapDir(workspace, version);
        Files.createDirectories(dir);
        Path paper = dir.resolve("paper.jar");
        if (!Files.isRegularFile(paper) || !entry.sha256().equalsIgnoreCase(sha(paper))) {
            download(entry.downloadUrl(), paper, entry.sha256(), 4);
        }
        // Bootstrap uses the cached Paperclip jar; eula.txt remains/becomes false and Paper stops at
        // the EULA check after patching server + downloading libraries (no world/server start).
        Path eula = dir.resolve("eula.txt");
        if (!Files.exists(eula)) {
            Files.writeString(eula, "eula=false\n", StandardCharsets.UTF_8);
        }
        Path log = workspace.resolve(".cache").resolve("tmp").resolve("bootstrap-" + version + ".log");
        Files.createDirectories(log.getParent());
        if (!local.serverJar() || !local.apiJar()) {
            runBootstrap(dir, log, 600);
        }
        LocalResource after = inspect(workspace, version);
        if (!after.bootstrapped()) {
            throw new IOException("Bootstrap for " + version + " did not produce patched server/API jars; see " + log);
        }
        // Extract reobf.tiny if embedded (source versions); target versions (26.x) may have none.
        if (!after.reobfTiny()) {
            extractReobfTiny(dir, version);
            after = inspect(workspace, version);
        }
        writeResourceManifest(workspace, version, after, "fetched");
        return after;
    }

    private static void runBootstrap(Path dir, Path log, int timeoutSeconds) throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java");
        List<String> cmd = List.of(java.toString(), "-Xms256M", "-Xmx1G", "-jar", dir.resolve("paper.jar").toString(), "nogui");
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true)
                .redirectOutput(log.toFile());
        Path props = dir.resolve("server.properties");
        if (!Files.exists(props)) {
            Files.writeString(props, "online-mode=false\nserver-port=25599\nlevel-type=minecraft\\:flat\n", StandardCharsets.UTF_8);
        }
        Process p = pb.start();
        boolean finished = p.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        if (!finished) {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
            throw new IOException("Paperclip bootstrap timed out after " + timeoutSeconds + "s; see " + log);
        }
        if (p.exitValue() != 0) {
            String tail = "";
            try {
                List<String> lines = Files.readAllLines(log, StandardCharsets.UTF_8);
                tail = String.join(" | ", lines.subList(Math.max(0, lines.size() - 5), lines.size()));
            } catch (IOException ignored) {
                // optional
            }
            throw new IOException("Paperclip bootstrap exited " + p.exitValue() + "; see " + log + " (" + tail + ")");
        }
    }

    private static void extractReobfTiny(Path dir, String version) throws IOException {
        Path server = dir.resolve("versions").resolve(version).resolve("paper-" + version + ".jar");
        if (!Files.isRegularFile(server)) return;
        try (ZipFile zip = new ZipFile(server.toFile())) {
            ZipEntry entry = zip.getEntry("META-INF/mappings/reobf.tiny");
            if (entry == null) return;
            Path out = dir.resolve("META-INF").resolve("mappings").resolve("reobf.tiny");
            Files.createDirectories(out.getParent());
            try (InputStream in = zip.getInputStream(entry)) {
                Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private static void download(String url, Path dest, String expectedSha, int maxAttempts) throws Exception {
        Files.createDirectories(dest.getParent());
        Path part = dest.resolveSibling(dest.getFileName() + ".part");
        HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(20)).build();
        String last = "unknown";
        for (int attempt = 0; attempt < Math.min(maxAttempts, 2); attempt++) {
            try {
                long existing = Files.isRegularFile(part) ? Files.size(part) : 0;
                HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(90))
                        .header("User-Agent", "ViaMapping/0.1 (resource fetch; local test)");
                if (existing > 0) rb.header("Range", "bytes=" + existing + "-");
                HttpResponse<InputStream> response = client.send(rb.GET().build(), HttpResponse.BodyHandlers.ofInputStream());
                int status = response.statusCode();
                if (status != 200 && status != 206) {
                    try (InputStream ignored = response.body()) {
                        // drain
                    }
                    last = "HTTP " + status;
                    Thread.sleep(1500);
                    continue;
                }
                boolean append = status == 206 && existing > 0;
                try (InputStream in = response.body();
                     OutputStream out = append ? Files.newOutputStream(part, java.nio.file.StandardOpenOption.APPEND)
                             : Files.newOutputStream(part)) {
                    in.transferTo(out);
                }
                if (expectedSha != null && !expectedSha.equalsIgnoreCase(sha(part))) {
                    last = "sha256 mismatch (size=" + Files.size(part) + ")";
                    // A completed-but-corrupt file or a stale partial: retry from scratch after removing.
                    if (status == 200 || Files.size(part) < (1L << 20)) Files.deleteIfExists(part);
                    Thread.sleep(1500);
                    continue;
                }
                Files.move(part, dest, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (Exception e) {
                last = e.getClass().getSimpleName() + ": " + e.getMessage();
                Thread.sleep(1500);
            }
        }
        // Some networks stall Java's HttpClient streaming downloads (observed on 26.2 with 0 bytes
        // received). Fall back to the system curl with IPv4 + resume; still checksum-verified.
        String curlError = downloadWithCurl(url, dest, part, expectedSha);
        if (curlError == null) {
            return;
        }
        throw new IOException("Failed to download " + url + " (Java HttpClient: " + last
                + "; curl fallback: " + curlError + ")");
    }

    private static String downloadWithCurl(String url, Path dest, Path part, String expectedSha) {
        try {
            ProcessBuilder pb = new ProcessBuilder("curl", "-4", "-L", "--fail", "-C", "-",
                    "--connect-timeout", "20", "--max-time", "900", "--retry", "3", "--retry-delay", "3",
                    "-o", part.toString(), url);
            pb.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
            Process p = pb.start();
            boolean done = p.waitFor(920, TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                return "timeout";
            }
            if (p.exitValue() != 0) {
                return "exit " + p.exitValue();
            }
            if (!Files.isRegularFile(part)) {
                return "no output part file";
            }
            if (expectedSha != null && !expectedSha.equalsIgnoreCase(sha(part))) {
                return "sha256 mismatch after curl (size=" + Files.size(part) + ")";
            }
            Files.move(part, dest, StandardCopyOption.REPLACE_EXISTING);
            return null;
        } catch (Exception e) {
            return e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    public static void writeResourceManifest(Path workspace, String version, LocalResource r, String action) throws IOException {
        Path dir = workspace.resolve(".cache").resolve("viamapping").resolve("resources");
        Files.createDirectories(dir);
        Path file = dir.resolve(version + ".json");
        String fetchedAt = Instant.now().toString();
        try {
            if (Files.isRegularFile(file)) {
                JsonObject old = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
                if (old.has("fetchedAt") && old.get("fetchedAt").isJsonPrimitive()
                        && old.get("serverJarSha256") != null && r.serverJarSha256() != null
                        && old.get("serverJarSha256").getAsString().equalsIgnoreCase(r.serverJarSha256())) {
                    fetchedAt = old.get("fetchedAt").getAsString();
                }
            }
        } catch (RuntimeException ignored) {
            // rewrite
        }
        VersionEntry entry = catalogEntry(version);
        JsonObject root = new JsonObject();
        root.addProperty("version", version);
        root.addProperty("build", entry == null ? -1 : entry.latestBuild());
        root.addProperty("channel", entry == null ? "" : entry.channel());
        root.addProperty("source", entry == null ? "" : "PaperMC Fill API v3");
        root.addProperty("downloadUrl", entry == null ? "" : entry.downloadUrl());
        root.addProperty("paperJarSize", r.paperJarSize());
        root.addProperty("paperJarSha256", r.paperJarSha256());
        root.addProperty("serverJarPath", r.serverJarPath());
        root.addProperty("serverJarSha256", r.serverJarSha256());
        root.addProperty("apiJarPath", r.apiJarPath());
        root.addProperty("apiJarSha256", r.apiJarSha256());
        root.addProperty("reobfPath", r.reobfPath());
        root.addProperty("reobfSha256", r.reobfSha256());
        root.addProperty("fetchedAt", fetchedAt);
        root.addProperty("lastAction", action);
        root.addProperty("license", "Paper server/API jars are not redistributed; reobf.tiny is GPL-3.0-provenance mapping data");
        root.addProperty("eula", "isolated eula.txt kept false; Paperclip stops at EULA check during bootstrap");
        Files.writeString(file, GSON.toJson(root) + "\n", StandardCharsets.UTF_8);
    }

    public static String sha(Path file) throws IOException {
        return MappingGenerator.sha256(file);
    }

    public static Map<String, Object> localStatusMap(Path workspace) throws IOException {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("catalog", catalog());
        root.put("absentVersions", absentCatalogVersions());
        List<Map<String, Object>> locals = new ArrayList<>();
        for (VersionEntry e : catalog()) {
            LocalResource r = inspect(workspace, e.version());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("version", e.version());
            m.put("build", e.latestBuild());
            m.put("channel", e.channel());
            m.put("javaRequirement", e.javaRequirement());
            m.put("catalogSha256", e.sha256());
            m.put("local", r);
            locals.add(m);
        }
        root.put("local", locals);
        return root;
    }
}
