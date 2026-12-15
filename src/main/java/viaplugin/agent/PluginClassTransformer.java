package viaplugin.agent;

import viaplugin.core.Hashing;
import viaplugin.core.ViaConfig;
import viaplugin.core.ViaConstants;
import viaplugin.mapping.MappingEngine;
import viaplugin.mapping.RemapChange;
import viaplugin.mapping.RemapIssue;
import viaplugin.mapping.RemapResult;
import viaplugin.patch.PatchManager;
import viaplugin.patch.PatchRule;
import viaplugin.patch.PatchValidationError;
import viaplugin.patch.PluginIdentity;

import java.io.IOException;
import java.lang.instrument.ClassFileTransformer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * The single ClassFileTransformer installed by ViaAgent.
 *
 * <p>Scope is intentionally narrow: only classes defined by Paper's plugin class loaders
 * whose code source is a JAR inside the server's plugins directory (and never ViaPlugin's
 * own classes) are considered. Cache and mapping failures leave the class untouched and
 * are reported; they never crash class loading.</p>
 */
final class PluginClassTransformer implements ClassFileTransformer {
    private static final String PAPER_PLUGIN_LOADER_PREFIX = "io.papermc.paper.plugin.entrypoint.classloader.";

    private final AgentRuntime runtime;
    private final Path pluginsDir;
    private final Path dataDir;
    private final ViaConfig config;
    private final AgentBytecodeCache cache;
    private final String serverBuild;
    private final String patchConfigDigest;
    private final String testLoaderName;
    private static final boolean DEBUG_SCOPE = Boolean.getBoolean("viaplugin.agent.debugScope");
    private final java.util.concurrent.atomic.AtomicInteger debugScopeLogged = new java.util.concurrent.atomic.AtomicInteger();
    private final Map<Path, String> jarHashes = new ConcurrentHashMap<>();
    private final Map<Path, List<PatchRule>> patchRules = new ConcurrentHashMap<>();
    private final java.util.Set<Path> patchWarningsLogged = ConcurrentHashMap.newKeySet();
    private final PatchManager patchManager;
    private volatile MappingEngine engine;
    private final AtomicBoolean engineFailureLogged = new AtomicBoolean(false);

    PluginClassTransformer(AgentRuntime runtime) {
        this.runtime = runtime;
        this.pluginsDir = runtime.pluginsDir().toAbsolutePath().normalize();
        this.dataDir = runtime.dataDir().toAbsolutePath().normalize();
        this.config = runtime.config();
        this.cache = new AgentBytecodeCache(runtime.cacheDir(), config.cacheMaxMb() * 1024L * 1024L);
        this.serverBuild = System.getProperty("viaplugin.serverBuild", "74");
        this.patchConfigDigest = computePatchConfigDigest(dataDir);
        this.testLoaderName = System.getProperty("viaplugin.agent.testLoader", "");
        this.patchManager = PatchManager.load(dataDir.resolve("patches"));
        for (PatchValidationError error : patchManager.validationErrors()) {
            runtime.log("Patch validation error: " + error);
        }
    }

    private List<PatchRule> rulesFor(Path jar, String pluginSha) {
        return patchRules.computeIfAbsent(jar, p -> {
            try {
                PluginIdentity identity = PatchSupport.identity(p, pluginSha);
                if (identity == null) {
                    return List.of();
                }
                List<PatchRule> rules = patchManager.rulesFor(identity, ViaConstants.TARGET_SERVER);
                if (!rules.isEmpty()) {
                    runtime.log("Matched " + rules.size() + " local ViaPatch rule(s) for " + p.getFileName()
                            + " (" + identity.name() + " " + identity.version() + ")");
                }
                return rules;
            } catch (Throwable t) {
                runtime.log("Cannot evaluate patches for " + p.getFileName() + ": " + t.getClass().getSimpleName()
                        + ": " + t.getMessage());
                return List.of();
            }
        });
    }

    @Override
    public byte[] transform(Module module, ClassLoader loader, String className, Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        try {
            if (className == null || classfileBuffer == null) {
                return null;
            }
            if (DEBUG_SCOPE && loader != null && looksLikeProbeClass(className) && debugScopeLogged.incrementAndGet() <= 60) {
                String loc = "?";
                try {
                    if (protectionDomain != null && protectionDomain.getCodeSource() != null
                            && protectionDomain.getCodeSource().getLocation() != null) {
                        loc = protectionDomain.getCodeSource().getLocation().toExternalForm();
                    }
                } catch (Throwable ignored) {
                    // diagnostic only
                }
                runtime.log("Scope probe: class=" + className + " loader=" + loader.getClass().getName()
                        + " loaderParent=" + (loader.getParent() == null ? "null" : loader.getParent().getClass().getName())
                        + " codeSource=" + loc);
            }
            if (!isPluginLoader(loader) || !isTransformableClassName(className)) {
                if (DEBUG_SCOPE && loader != null && looksLikeProbeClass(className) && debugScopeLogged.get() <= 60) {
                    runtime.log("Scope rejected (loader/name): class=" + className + " loader=" + loader.getClass().getName());
                }
                return null;
            }
            Path jar = resolvePluginJar(className, loader, protectionDomain);
            if (jar == null || !runtime.shouldTransform(jar)) {
                if (DEBUG_SCOPE && loader != null && looksLikeProbeClass(className) && debugScopeLogged.get() <= 60) {
                    runtime.log("Scope rejected (jar): class=" + className + " resolvedJar=" + jar);
                }
                return null;
            }
            String jarName = jar.getFileName().toString();
            String pluginSha = jarHashes.computeIfAbsent(jar, p -> {
                try {
                    return Hashing.sha256(p);
                } catch (IOException e) {
                    return null;
                }
            });
            if (pluginSha == null) {
                runtime.log("Cannot hash plugin jar " + jarName + "; class " + className + " left unchanged");
                return null;
            }
            AgentRuntime.PluginStats stats = runtime.statsFor(jarName, pluginSha);
            stats.setPluginSha256(pluginSha);
            stats.classesExamined.incrementAndGet();

            MappingEngine mapping = mappingEngine();
            if (mapping == null) {
                stats.transformFailures.incrementAndGet();
                return null;
            }
            String sourceHint = mapping.sourcePin(pluginSha, className);
            byte[] original = classfileBuffer;
            String classSha = Hashing.sha256(original);
            AgentBytecodeCache.Key key = new AgentBytecodeCache.Key(pluginSha, ViaConstants.TARGET_SERVER,
                    serverBuild, ViaConstants.VERSION,
                    ViaConstants.RULESET_VERSION + ".tx" + ViaConstants.TRANSFORMER_REVISION + "." + mapping.packDigest() + "." + sourceHint,
                    patchConfigDigest, className, classSha);

            if (config.cacheEnabled()) {
                byte[] cached = cache.get(key);
                if (cached != null) {
                    runtime.recordCache(true);
                    stats.cacheHits.incrementAndGet();
                    stats.classesTransformed.incrementAndGet();
                    stats.bytesWritten.addAndGet(cached.length);
                    return cached;
                }
                runtime.recordCache(false);
                stats.cacheMisses.incrementAndGet();
            }

            // Local declarative patches are applied first (to the in-memory bytes only), then the
            // generic mapping engine validates/remaps the result against the 26.1.2 target index.
            PatchSupport.Patched patched = PatchSupport.apply(original, rulesFor(jar, pluginSha));
            if (patched.skippedReason != null && patchWarningsLogged.add(jar)) {
                runtime.log("Patch rules skipped for " + jarName + ": " + patched.skippedReason);
            }
            byte[] candidate = patched.bytes;
            RemapResult result = mapping.remapClass(candidate, sourceHint, config.rewriteReflectiveClassNames());
            if (result.status() == RemapResult.Status.UNSUPPORTED) {
                stats.classesUnsupported.incrementAndGet();
                recordIssues(stats, className, result);
                if (config.logChanges()) {
                    runtime.log("UNSUPPORTED " + jarName + " " + className + " (" + result.issues().size()
                            + " issue(s)); original bytes kept");
                }
                return null;
            }
            boolean remapped = result.status() == RemapResult.Status.TRANSFORMED || patched.applied();
            byte[] transformed = result.status() == RemapResult.Status.TRANSFORMED ? result.bytes() : candidate;
            int reflectiveRewrites = result.reflectionChanges();
            if (!remapped) {
                stats.classesUnchanged.incrementAndGet();
                return null;
            }
            if (reflectiveRewrites > 0) {
                stats.reflectiveRewrites.addAndGet(reflectiveRewrites);
            }
            if (config.cacheEnabled()) {
                cache.put(key, transformed);
            }
            stats.classesTransformed.incrementAndGet();
            stats.bytesWritten.addAndGet(transformed.length);
            if (config.logChanges()) {
                runtime.log("TRANSFORMED " + jarName + " " + className + " (" + result.changes().size()
                        + " distinct symbol change(s), " + reflectiveRewrites + " reflective string rewrite(s))");
            }
            return transformed;
        } catch (Throwable t) {
            // Fail-safe: never break plugin loading because of a transform error. Record it for diagnostics.
            try {
                runtime.log("Transform failure for " + className + ": " + t.getClass().getSimpleName() + ": " + t.getMessage());
            } catch (Throwable ignored) {
                // ignore
            }
            return null;
        }
    }

    private boolean isPluginLoader(ClassLoader loader) {
        if (loader == null) {
            return false;
        }
        String name = loader.getClass().getName();
        if (name.startsWith(PAPER_PLUGIN_LOADER_PREFIX)) {
            return true;
        }
        // Real Paper 26.1.2 loads traditional plugin.yml (Spigot/Bukkit) plugins through
        // org.bukkit.plugin.java.PluginClassLoader. Verified on a real Paper 26.1.2 server;
        // code source scope (plugins/*.jar) is still enforced separately.
        if (name.equals("org.bukkit.plugin.java.PluginClassLoader")) {
            return true;
        }
        // Test-only hook used by the isolated javaagent test harness. Production Paper loaders
        // are matched by the names above; no other class loader is accepted by default.
        return !testLoaderName.isEmpty() && testLoaderName.equals(name);
    }

    private static boolean isTransformableClassName(String className) {
        if (className.equals("module-info") || className.endsWith("package-info")) {
            return false;
        }
        // Never let the engine transform its own classes, or JDK internals.
        if (className.startsWith("java/") || className.startsWith("javax/") || className.startsWith("jdk/")
                || className.startsWith("sun/") || className.startsWith("com/sun/")
                || className.equals("viaplugin") || className.startsWith("viaplugin/")) {
            return false;
        }
        return true;
    }

    private static boolean looksLikeProbeClass(String className) {
        return className.startsWith("viaprobe/") || className.startsWith("testplugin/")
                || className.startsWith("com/sk89q/") || className.startsWith("net/skinsrestorer/")
                || className.startsWith("org/skriptlang/") || className.startsWith("me/neznamy/")
                || className.startsWith("org/pop4959/");
    }

    private Path resolvePluginJar(String className, ClassLoader loader, ProtectionDomain protectionDomain) {
        ProtectionDomain pd = protectionDomain;
        if (pd == null) {
            try {
                // For test loaders without a protection domain, only allow classes defined from a URL
                // whose classloader exposes getURLs(). Never invoke plugin code.
                if (loader instanceof java.net.URLClassLoader urlLoader) {
                    java.net.URL[] urls = urlLoader.getURLs();
                    if (urls.length == 1) {
                        Path p = resolveCodeSourceUrl(urls[0]);
                        if (p != null && p.startsWith(pluginsDir)) {
                            return p;
                        }
                    }
                }
            } catch (Throwable ignored) {
                return null;
            }
            return null;
        }
        if (pd.getCodeSource() == null || pd.getCodeSource().getLocation() == null) {
            return null;
        }
        Path jar = resolveCodeSourceUrl(pd.getCodeSource().getLocation());
        if (jar == null) {
            return null;
        }
        Path normalized = jar.toAbsolutePath().normalize();
        if (!normalized.startsWith(pluginsDir)) {
            return null;
        }
        if (runtime.agentJar() != null && normalized.equals(runtime.agentJar().toAbsolutePath().normalize())) {
            return null;
        }
        if (viaplugin.core.PluginFiles.isViaPluginJar(normalized)) {
            return null;
        }
        return normalized;
    }

    /**
     * Resolves a CodeSource URL to a plugin JAR. Real Paper (26.1.2) may hand the plugin class
     * loader a relative URL such as {@code file:legacy-plugin.jar}; resolving it against the
     * plugins directory (or the server root for {@code file:plugins/x.jar}) is required before
     * checking the path scope. Absolute file URLs are handled as-is.
     */
    private Path resolveCodeSourceUrl(java.net.URL url) {
        if (url == null) {
            return null;
        }
        try {
            URI uri = url.toURI();
            if ("file".equalsIgnoreCase(uri.getScheme()) && !uri.isOpaque()) {
                Path p = Path.of(uri).toAbsolutePath().normalize();
                if (isJarPath(p)) {
                    return p;
                }
            }
        } catch (Exception ignored) {
            // fall through to URL path handling for relative/opaque file URLs
        }
        try {
            if ("file".equalsIgnoreCase(url.getProtocol())) {
                String rawPath = url.getPath();
                if (rawPath == null || rawPath.isBlank()) {
                    return null;
                }
                rawPath = java.net.URLDecoder.decode(rawPath, StandardCharsets.UTF_8);
                Path p = Path.of(rawPath);
                if (!p.isAbsolute()) {
                    Path pluginsCandidate = pluginsDir.resolve(p).normalize();
                    if (Files.isRegularFile(pluginsCandidate) && isJarPath(pluginsCandidate)) {
                        return pluginsCandidate;
                    }
                    Path serverRoot = pluginsDir.getParent();
                    if (serverRoot != null) {
                        Path rootCandidate = serverRoot.resolve(p).normalize();
                        if (Files.isRegularFile(rootCandidate) && isJarPath(rootCandidate)) {
                            return rootCandidate;
                        }
                    }
                    return null;
                }
                Path normalized = p.toAbsolutePath().normalize();
                return isJarPath(normalized) ? normalized : null;
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    private static boolean isJarPath(Path path) {
        return path != null && path.getFileName() != null
                && path.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar");
    }

    private MappingEngine mappingEngine() {
        if (engineFailureLogged.get()) return null;
        MappingEngine local = engine;
        if (local != null) {
            return local;
        }
        synchronized (this) {
            if (engine == null) {
                try {
                    if (!"74".equals(serverBuild)) throw new IllegalStateException("Unsupported build " + serverBuild);
                    if (testLoaderName.isEmpty()) {
                        Path launcher = Path.of(System.getProperty("java.class.path"));
                        if (!Files.isRegularFile(launcher) || !Hashing.sha256(launcher).equalsIgnoreCase(
                                ViaConstants.PAPER_LAUNCHER_SHA256)) {
                            throw new IllegalStateException("Unverified Paper launcher for " + ViaConstants.TARGET_BUILD);
                        }
                    }
                    engine = MappingEngine.loadBundled();
                    runtime.log("Loaded mapping engine: " + engine.stats() + " sha256=" + engine.packDigest());
                } catch (Throwable t) {
                    if (engineFailureLogged.compareAndSet(false, true)) {
                        runtime.log("Cannot load bundled mappings; plugins are left unchanged: "
                                + t.getClass().getSimpleName() + ": " + t.getMessage());
                    }
                    return null;
                }
            }
            return engine;
        }
    }

    private void recordIssues(AgentRuntime.PluginStats stats, String className, RemapResult result) {
        List<Map<String, Object>> toAdd = new ArrayList<>();
        for (RemapIssue issue : result.issues()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("class", className);
            m.put("kind", issue.kind());
            m.put("owner", issue.owner());
            m.put("name", issue.name());
            m.put("descriptor", issue.descriptor());
            m.put("message", issue.message());
            toAdd.add(m);
        }
        if (toAdd.isEmpty()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("class", className);
            m.put("kind", "unsupported");
            m.put("message", "Legacy references could not be safely remapped");
            toAdd.add(m);
        }
        for (Map<String, Object> issue : toAdd) {
            stats.addIssue(issue, className);
        }
        if (!config.logChanges() && stats.classesUnsupported.get() <= 3) {
            runtime.log("UNSUPPORTED references in " + stats.jarName + ":" + className + " -> left unchanged; run /viaplugin diagnose");
        }
    }

    private static String computePatchConfigDigest(Path dataDir) {
        StringBuilder sb = new StringBuilder();
        sb.append("ruleset=").append(ViaConstants.RULESET_VERSION).append(".tx").append(ViaConstants.TRANSFORMER_REVISION).append('\n');
        appendFileDigest(sb, dataDir.resolve("config.yml"));
        appendFileDigest(sb, dataDir.resolve("state.json"));
        Path patches = dataDir.resolve("patches");
        sb.append("patches=");
        if (Files.isDirectory(patches)) {
            try (Stream<Path> stream = Files.list(patches)) {
                stream.filter(Files::isRegularFile).sorted().forEach(p -> {
                    sb.append(p.getFileName()).append(':');
                    appendFileDigest(sb, p);
                });
            } catch (IOException e) {
                sb.append("unreadable");
            }
        }
        return Hashing.sha256(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void appendFileDigest(StringBuilder sb, Path file) {
        sb.append(file.getFileName()).append('=');
        try {
            if (Files.isRegularFile(file) && Files.size(file) <= 1024 * 1024) {
                sb.append(Hashing.sha256(Files.readAllBytes(file)));
            } else {
                sb.append("absent");
            }
        } catch (IOException e) {
            sb.append("error");
        }
        sb.append('\n');
    }
}
