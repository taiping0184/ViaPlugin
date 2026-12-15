package viaplugin.testing;

import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Deterministic micro-benchmark of in-memory class remapping through
 * {@code viaplugin.mapping.MappingEngine.remapClass(byte[])} over real fixture plugin classes.
 *
 * <p>Measured: remap throughput (classes/sec), per-round and per-class latency (median/p95), heap
 * used after GC. NOT measured: Minecraft server MSPT/TPS/world tick times, server startup, javaagent
 * transform time in a live JVM, or cache hit/miss ratios (the mapping engine exposes no counters).
 * A separate JVM startup measurement is not part of this benchmark.</p>
 */
public final class BenchmarkMain {
    static final int MAX_CLASS_BYTES = 1024 * 1024;
    static final int MAX_POOL_CLASSES = 5000;

    private BenchmarkMain() {
    }

    public static void main(String[] args) {
        int exit;
        try {
            exit = run(args);
        } catch (Throwable t) {
            System.err.println("benchmark: harness error: " + TestSupport.stackTrace(t));
            t.printStackTrace(System.err);
            exit = 1;
        }
        System.out.flush();
        System.err.flush();
        System.exit(exit);
    }

    static int run(String[] args) {
        TestSupport.CliArgs cli = TestSupport.CliArgs.parse(args);
        Path projectRoot = TestSupport.resolveProjectRoot(cli);
        int warmupRounds = clamp(cli.getInt("warmup", 5), 0, 100);
        int measuredRounds = clamp(cli.getInt("iterations", 15), 1, 500);
        int maxClasses = clamp(cli.getInt("max-classes", 200), 1, 5000);
        ViaBridge.Engine engine = ViaBridge.Engine.load();

        Workload workload = collectWorkload(projectRoot, maxClasses);
        List<BenchClass> selected = selectDeterministic(workload.pool, maxClasses);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("level", "benchmark");
        summary.put("harness", "viaplugin.testing.BenchmarkMain");
        summary.put("timestamp", TestSupport.timestamp());
        summary.put("projectRoot", projectRoot.toString());

        Map<String, Object> env = TestSupport.environment();
        env.put("cpuCount", Runtime.getRuntime().availableProcessors());
        summary.put("environment", env);
        summary.put("mappingEngine", TestSupport.map(
                "available", engine.available,
                "api", engine.describe(),
                "error", engine.error));
        summary.put("parameters", TestSupport.map(
                "warmupRounds", warmupRounds,
                "measuredRounds", measuredRounds,
                "maxClasses", maxClasses));
        summary.put("workload", TestSupport.map(
                "sourceDir", workload.sourceDir,
                "jars", workload.jarNames,
                "classesAvailable", workload.pool.size(),
                "classesSelected", selected.size(),
                "selection", "deterministic: sorted jar#entry, evenly strided when capped"));
        summary.put("notMeasured", TestSupport.list(
                "Minecraft server MSPT/TPS/tick time (no server launched)",
                "Minecraft/Paper server startup time",
                "javaagent transform time in a live Paper server",
                "mapping cache hit/miss counters (MappingEngine exposes no such counters to this harness)",
                "separate JVM startup benchmark"));
        summary.put("notes", TestSupport.list(
                "Micro-benchmark only: values reflect in-memory remapClass throughput on fixture classes in this JVM.",
                "JIT/GC noise is inherent; warmup rounds are excluded from the reported statistics.",
                "Heap used is sampled after System.gc() at the end; it is not peak heap."));

        if (selected.isEmpty()) {
            summary.put("status", "SKIPPED");
            summary.put("reason", "No fixture plugin classes found in test-fixtures/plugins-built/*.jar or "
                    + "test-fixtures/plugins-thirdparty/*.jar; nothing was benchmarked. SKIPPED is NOT a pass.");
            writeReports(projectRoot, summary);
            System.out.println("benchmark: SKIPPED (NOT A PASS): no fixture plugin classes to benchmark");
            return 0;
        }
        if (!engine.available) {
            summary.put("status", "SKIPPED");
            summary.put("reason", "MappingEngine unavailable (" + engine.error + "); no remap benchmark was run. "
                    + "SKIPPED is NOT a pass.");
            writeReports(projectRoot, summary);
            System.out.println("benchmark: SKIPPED (NOT A PASS): MappingEngine unavailable: " + engine.error);
            return 0;
        }

        int totalRemaps = 0;
        long unchanged = 0;
        long transformed = 0;
        long unsupported = 0;
        long errors = 0;
        String firstError = null;

        // ---- warmup (excluded from statistics) ----
        for (int w = 0; w < warmupRounds && errors == 0; w++) {
            for (BenchClass c : selected) {
                ViaBridge.RemapOutcome o = engine.remap(c.bytes);
                if (o.failed()) {
                    errors++;
                    firstError = c.id + ": " + o.error;
                    break;
                }
            }
        }

        // ---- measured rounds ----
        long[] roundNanos = new long[measuredRounds];
        long[][] roundOutcomeCounts = new long[measuredRounds][3]; // unchanged, transformed, unsupported
        List<Long> latencyNanos = new ArrayList<>();
        int latencyCap = 200_000;
        for (int r = 0; r < measuredRounds && errors == 0; r++) {
            long roundStart = System.nanoTime();
            for (BenchClass c : selected) {
                long t0 = System.nanoTime();
                ViaBridge.RemapOutcome o = engine.remap(c.bytes);
                long t1 = System.nanoTime();
                if (o.failed()) {
                    errors++;
                    firstError = c.id + ": " + o.error;
                    break;
                }
                totalRemaps++;
                if (latencyNanos.size() < latencyCap) {
                    latencyNanos.add(t1 - t0);
                }
                if (o.isUnchanged()) {
                    unchanged++;
                    roundOutcomeCounts[r][0]++;
                } else if (o.isTransformed()) {
                    transformed++;
                    roundOutcomeCounts[r][1]++;
                } else if (o.isUnsupported()) {
                    unsupported++;
                    roundOutcomeCounts[r][2]++;
                } else {
                    // unknown status: count as unsupported-ish but do not hide it
                    unsupported++;
                    roundOutcomeCounts[r][2]++;
                }
            }
            roundNanos[r] = System.nanoTime() - roundStart;
        }

        // ---- heap after GC ----
        long heapUsedAfterGc = -1;
        long heapCommitted = -1;
        long heapMax = -1;
        try {
            for (int i = 0; i < 3; i++) {
                System.gc();
                Thread.sleep(40);
            }
            MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
            heapUsedAfterGc = heap.getUsed();
            heapCommitted = heap.getCommitted();
            heapMax = heap.getMax();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        Runtime rt = Runtime.getRuntime();
        if (heapUsedAfterGc < 0) {
            heapUsedAfterGc = rt.totalMemory() - rt.freeMemory();
        }

        if (errors > 0) {
            summary.put("status", "FAIL");
            summary.put("reason", "MappingEngine.remapClass failed during the benchmark: " + firstError);
            summary.put("failure", TestSupport.map(
                    "classId", firstError,
                    "remapsBeforeFailure", totalRemaps));
            writeReports(projectRoot, summary);
            System.out.println("benchmark: FAIL: remapClass error: " + firstError);
            return 1;
        }

        double[] throughputs = new double[measuredRounds];
        double[] roundMs = new double[measuredRounds];
        int usedRounds = 0;
        for (int r = 0; r < measuredRounds; r++) {
            if (roundNanos[r] <= 0) {
                continue;
            }
            double seconds = roundNanos[r] / 1_000_000_000.0;
            throughputs[usedRounds] = selected.size() / seconds;
            roundMs[usedRounds] = roundNanos[r] / 1_000_000.0;
            usedRounds++;
        }
        throughputs = Arrays.copyOf(throughputs, usedRounds);
        roundMs = Arrays.copyOf(roundMs, usedRounds);
        double[] latencyMicros = new double[latencyNanos.size()];
        for (int i = 0; i < latencyMicros.length; i++) {
            latencyMicros[i] = latencyNanos.get(i) / 1000.0;
        }

        Map<String, Object> outcomes = new LinkedHashMap<>();
        outcomes.put("unchanged", unchanged);
        outcomes.put("transformed", transformed);
        outcomes.put("unsupported", unsupported);
        outcomes.put("errors", errors);
        long outcomeTotal = unchanged + transformed + unsupported;
        outcomes.put("unchangedShare", outcomeTotal == 0 ? 0.0 : round(unchanged / (double) outcomeTotal, 4));
        outcomes.put("transformedShare", outcomeTotal == 0 ? 0.0 : round(transformed / (double) outcomeTotal, 4));
        outcomes.put("unsupportedShare", outcomeTotal == 0 ? 0.0 : round(unsupported / (double) outcomeTotal, 4));

        Map<String, Object> results = new LinkedHashMap<>();
        results.put("measuredRoundsCompleted", usedRounds);
        results.put("classesPerRound", selected.size());
        results.put("classesRemappedTotal", totalRemaps);
        results.put("throughputClassesPerSec", stats(throughputs));
        results.put("roundDurationMs", stats(roundMs));
        results.put("perClassLatencyMicros", stats(latencyMicros));
        results.put("latencySamplesCollected", latencyMicros.length);
        results.put("latencySamplesCapped", latencyNanos.size() >= latencyCap);
        results.put("outcomes", outcomes);
        results.put("heapUsedAfterGcBytes", heapUsedAfterGc);
        results.put("heapCommittedBytes", heapCommitted);
        results.put("heapMaxBytes", heapMax);
        results.put("cacheHitMiss", TestSupport.map(
                "measured", false,
                "note", "NOT MEASURED: MappingEngine exposes no cache hit/miss counters via the public API used here."));
        Map<String, Object> engineStats = engine.stats();
        results.put("engineStatsAfterRun", engineStats);
        summary.put("results", results);
        summary.put("status", "PASS");
        summary.put("reason", "Micro-benchmark completed. Remap throughput only; not gameplay MSPT/TPS or startup.");

        writeReports(projectRoot, summary);
        Number median = (Number) ((Map<?, ?>) results.get("throughputClassesPerSec")).get("median");
        Number p95 = (Number) ((Map<?, ?>) results.get("throughputClassesPerSec")).get("p95");
        System.out.println("benchmark: PASS (micro-benchmark only) over " + selected.size() + " classes x "
                + usedRounds + " measured rounds (" + warmupRounds + " warmup): median "
                + String.format(Locale.ROOT, "%.1f", median.doubleValue()) + " classes/sec, p95 "
                + String.format(Locale.ROOT, "%.1f", p95.doubleValue()) + " classes/sec");
        System.out.println("benchmark: note - NOT gameplay MSPT/TPS/startup; heapAfterGc=" + heapUsedAfterGc
                + " bytes; summary -> " + projectRoot.resolve("build/test-results/benchmark/summary.json"));
        return 0;
    }

    // ------------------------------------------------------------------
    // Workload collection
    // ------------------------------------------------------------------

    static final class BenchClass {
        final String id;
        final byte[] bytes;

        BenchClass(String id, byte[] bytes) {
            this.id = id;
            this.bytes = bytes;
        }
    }

    static final class Workload {
        String sourceDir = "";
        List<String> jarNames = new ArrayList<>();
        List<BenchClass> pool = new ArrayList<>();
    }

    static Workload collectWorkload(Path projectRoot, int maxClasses) {
        Workload w = new Workload();
        Path chosenDir = null;
        List<Path> chosenJars = new ArrayList<>();
        for (String rel : new String[] {"test-fixtures/plugins-built", "test-fixtures/plugins-thirdparty"}) {
            Path dir = projectRoot.resolve(rel);
            List<Path> jars = listJars(dir);
            if (!jars.isEmpty()) {
                chosenDir = dir;
                chosenJars = jars;
                w.sourceDir = rel;
                break;
            }
        }
        if (chosenDir == null) {
            return w;
        }
        List<String> ids = new ArrayList<>();
        List<byte[]> blob = new ArrayList<>();
        for (Path jar : chosenJars) {
            w.jarNames.add(jar.getFileName().toString());
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                List<ZipEntry> entries = new ArrayList<>();
                Enumeration<? extends ZipEntry> en = zip.entries();
                while (en.hasMoreElements()) {
                    ZipEntry e = en.nextElement();
                    String name = e.getName();
                    if (e.isDirectory() || !name.endsWith(".class") || name.equals("module-info.class")
                            || name.startsWith("META-INF/versions/") || name.endsWith("package-info.class")) {
                        continue;
                    }
                    entries.add(e);
                }
                entries.sort((a, b) -> a.getName().compareTo(b.getName()));
                for (ZipEntry e : entries) {
                    if (blob.size() >= MAX_POOL_CLASSES) {
                        break;
                    }
                    if (e.getSize() > MAX_CLASS_BYTES) {
                        continue;
                    }
                    try (InputStream in = zip.getInputStream(e)) {
                        byte[] bytes = in.readAllBytes();
                        if (bytes.length > MAX_CLASS_BYTES) {
                            continue;
                        }
                        ids.add(jar.getFileName().toString() + "#" + e.getName());
                        blob.add(bytes);
                    }
                }
            } catch (IOException ignored) {
                // unreadable jar is reported through the empty/partial workload
            }
        }
        // Deterministic order: jar filename (case-insensitive), then entry name.
        Integer[] order = new Integer[ids.size()];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> ids.get(a).compareToIgnoreCase(ids.get(b)));
        List<String> sortedIds = new ArrayList<>();
        List<byte[]> sortedBlob = new ArrayList<>();
        for (int idx : order) {
            sortedIds.add(ids.get(idx));
            sortedBlob.add(blob.get(idx));
        }
        w.pool = new ArrayList<>();
        for (int i = 0; i < sortedIds.size(); i++) {
            w.pool.add(new BenchClass(sortedIds.get(i), sortedBlob.get(i)));
        }
        return w;
    }

    static List<BenchClass> selectDeterministic(List<BenchClass> pool, int maxClasses) {
        List<BenchClass> selected = new ArrayList<>();
        if (pool.isEmpty()) {
            return selected;
        }
        if (pool.size() <= maxClasses) {
            selected.addAll(pool);
            return selected;
        }
        for (int i = 0; i < maxClasses; i++) {
            int idx = (int) Math.floor((double) i * pool.size() / maxClasses);
            if (idx >= pool.size()) {
                idx = pool.size() - 1;
            }
            selected.add(pool.get(idx));
        }
        return selected;
    }

    static List<Path> listJars(Path dir) {
        List<Path> jars = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return jars;
        }
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.jar")) {
            for (Path p : ds) {
                String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                if (Files.isRegularFile(p) && !n.endsWith("-sources.jar") && !n.endsWith("-javadoc.jar")) {
                    jars.add(p);
                }
            }
        } catch (IOException ignored) {
            // treated as empty
        }
        jars.sort((a, b) -> a.getFileName().toString().compareToIgnoreCase(b.getFileName().toString()));
        return jars;
    }

    // ------------------------------------------------------------------
    // Statistics
    // ------------------------------------------------------------------

    static Map<String, Object> stats(double[] values) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (values == null || values.length == 0) {
            out.put("samples", 0);
            out.put("median", null);
            out.put("p95", null);
            out.put("min", null);
            out.put("max", null);
            out.put("mean", null);
            return out;
        }
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        double sum = 0;
        for (double v : sorted) {
            sum += v;
        }
        out.put("samples", sorted.length);
        out.put("median", round(median(sorted), 3));
        out.put("p95", round(percentile(sorted, 0.95), 3));
        out.put("min", round(sorted[0], 3));
        out.put("max", round(sorted[sorted.length - 1], 3));
        out.put("mean", round(sum / sorted.length, 3));
        return out;
    }

    static double median(double[] sorted) {
        int n = sorted.length;
        if (n == 0) {
            return Double.NaN;
        }
        if (n % 2 == 1) {
            return sorted[n / 2];
        }
        return (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0;
    }

    /** Nearest-rank percentile: index = ceil(p * n) - 1. */
    static double percentile(double[] sorted, double p) {
        if (sorted.length == 0) {
            return Double.NaN;
        }
        int idx = (int) Math.ceil(p * sorted.length) - 1;
        if (idx < 0) {
            idx = 0;
        }
        if (idx >= sorted.length) {
            idx = sorted.length - 1;
        }
        return sorted[idx];
    }

    static double round(double value, int digits) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return value;
        }
        double factor = Math.pow(10, digits);
        return Math.round(value * factor) / factor;
    }

    static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    // ------------------------------------------------------------------
    // Output
    // ------------------------------------------------------------------

    static void writeReports(Path projectRoot, Map<String, Object> summary) {
        Path dir = projectRoot.resolve("build/test-results/benchmark");
        TestSupport.writeText(dir.resolve("summary.json"), TestSupport.toJson(summary));
        TestSupport.writeText(dir.resolve("summary.md"), markdown(summary));
    }

    static String markdown(Map<String, Object> summary) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ViaPlugin Micro-Benchmark Summary\n\n");
        sb.append("- Status: **").append(summary.get("status")).append("**\n");
        sb.append("- Timestamp: ").append(summary.get("timestamp")).append("\n");
        sb.append("- Reason: ").append(summary.get("reason")).append("\n");
        Map<?, ?> engine = summary.get("mappingEngine") instanceof Map<?, ?> m ? m : Map.of();
        sb.append("- Mapping engine: ").append(engine.get("available")).append(" — ")
                .append(engine.get("available") instanceof Boolean b && b ? engine.get("api") : engine.get("error"))
                .append("\n");
        Map<?, ?> env = summary.get("environment") instanceof Map<?, ?> m ? m : Map.of();
        sb.append("\n## Environment\n\n");
        sb.append("- JDK: ").append(env.get("javaVersion")).append(" (").append(env.get("javaVendor")).append(")\n");
        sb.append("- OS: ").append(env.get("osName")).append(" ").append(env.get("osVersion")).append(" (")
                .append(env.get("osArch")).append(")\n");
        sb.append("- CPU count: ").append(env.get("availableProcessors")).append("\n");
        sb.append("- Max heap: ").append(env.get("maxHeapBytes")).append(" bytes\n");
        Map<?, ?> params = summary.get("parameters") instanceof Map<?, ?> m ? m : Map.of();
        Map<?, ?> workload = summary.get("workload") instanceof Map<?, ?> m ? m : Map.of();
        sb.append("\n## Workload\n\n");
        sb.append("- Source: ").append(workload.get("sourceDir")).append("\n");
        sb.append("- Jars: ").append(workload.get("jars")).append("\n");
        sb.append("- Classes available: ").append(workload.get("classesAvailable"))
                .append(", selected: ").append(workload.get("classesSelected")).append("\n");
        sb.append("- Warmup rounds: ").append(params.get("warmupRounds"))
                .append(", measured rounds: ").append(params.get("measuredRounds")).append("\n");
        if (summary.get("results") instanceof Map<?, ?> results) {
            Map<?, ?> tp = results.get("throughputClassesPerSec") instanceof Map<?, ?> m ? m : Map.of();
            Map<?, ?> rd = results.get("roundDurationMs") instanceof Map<?, ?> m ? m : Map.of();
            Map<?, ?> pc = results.get("perClassLatencyMicros") instanceof Map<?, ?> m ? m : Map.of();
            sb.append("\n## Results (in-memory remap only)\n\n");
            sb.append("| Metric | Median | p95 | Min | Max | Mean | Samples |\n|---|---|---|---|---|---|---|\n");
            sb.append("| Throughput (classes/sec) | ").append(tp.get("median")).append(" | ").append(tp.get("p95"))
                    .append(" | ").append(tp.get("min")).append(" | ").append(tp.get("max"))
                    .append(" | ").append(tp.get("mean")).append(" | ").append(tp.get("samples")).append(" |\n");
            sb.append("| Round duration (ms) | ").append(rd.get("median")).append(" | ").append(rd.get("p95"))
                    .append(" | ").append(rd.get("min")).append(" | ").append(rd.get("max"))
                    .append(" | ").append(rd.get("mean")).append(" | ").append(rd.get("samples")).append(" |\n");
            sb.append("| Per-class latency (µs) | ").append(pc.get("median")).append(" | ").append(pc.get("p95"))
                    .append(" | ").append(pc.get("min")).append(" | ").append(pc.get("max"))
                    .append(" | ").append(pc.get("mean")).append(" | ").append(pc.get("samples")).append(" |\n");
            sb.append("\n- Classes remapped total: ").append(results.get("classesRemappedTotal")).append("\n");
            sb.append("- Outcomes: ").append(results.get("outcomes")).append("\n");
            sb.append("- Heap used after GC: ").append(results.get("heapUsedAfterGcBytes")).append(" bytes")
                    .append(" (committed ").append(results.get("heapCommittedBytes")).append(", max ")
                    .append(results.get("heapMaxBytes")).append(")\n");
            Map<?, ?> cache = results.get("cacheHitMiss") instanceof Map<?, ?> m ? m : Map.of();
            sb.append("- Cache hit/miss: ").append(cache.get("note")).append("\n");
        }
        Object notMeasured = summary.get("notMeasured");
        if (notMeasured instanceof List<?> list && !list.isEmpty()) {
            sb.append("\n## Not Measured\n\n");
            for (Object n : list) {
                sb.append("- ").append(n).append("\n");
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
}
