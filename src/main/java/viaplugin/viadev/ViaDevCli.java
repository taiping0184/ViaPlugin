package viaplugin.viadev;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Standalone ViaDev CLI. All version inputs are explicit arguments; no Minecraft/Paper version is
 * hardcoded. Also runnable from ViaPlugin.jar or the standalone ViaDev.jar (Main-Class).
 */
public final class ViaDevCli {
    private ViaDevCli() {
    }

    public static void main(String[] args) {
        int code = run(args);
        if (code != 0) {
            System.exit(code);
        }
    }

    static int run(String[] args) {
        Map<String, String> single = new LinkedHashMap<>();
        List<String> pluginJars = new ArrayList<>();
        List<String> sourceRoots = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--help", "-h" -> {
                    printHelp();
                    return 0;
                }
                case "--version" -> {
                    System.out.println("ViaDev " + viaplugin.core.ViaConstants.VERSION);
                    return 0;
                }
                case "--jar", "--jars" -> {
                    if (i + 1 >= args.length) {
                        return usage("Missing value for " + a);
                    }
                    for (String v : args[++i].split(",")) {
                        if (!v.isBlank()) {
                            pluginJars.add(v.trim());
                        }
                    }
                }
                case "--source", "--sources" -> {
                    if (i + 1 >= args.length) {
                        return usage("Missing value for " + a);
                    }
                    for (String v : args[++i].split(",")) {
                        if (!v.isBlank()) {
                            sourceRoots.add(v.trim());
                        }
                    }
                }
                default -> {
                    if (!a.startsWith("--") || i + 1 >= args.length) {
                        return usage("Unknown or incomplete argument: " + a);
                    }
                    single.put(a, args[++i]);
                }
            }
        }
        String fromArg = single.get("--from");
        String toArg = single.get("--to");
        if (fromArg == null || toArg == null) {
            return usage("Both --from <paperBootstrapDirOrJar> and --to <paperBootstrapDirOrJar> are required.");
        }
        try {
            Path fromApi = optionalPath(single.get("--from-api"));
            Path toApi = optionalPath(single.get("--to-api"));
            ViaDevEngine.PaperInput from = ViaDevEngine.resolvePaperInput(Path.of(fromArg), fromApi);
            ViaDevEngine.PaperInput to = ViaDevEngine.resolvePaperInput(Path.of(toArg), toApi);
            List<Path> jars = pluginJars.stream().map(Path::of).toList();
            List<Path> sources = sourceRoots.stream().map(Path::of).toList();
            for (Path p : jars) {
                if (!java.nio.file.Files.isRegularFile(p)) {
                    return usage("Plugin JAR input does not exist: " + p);
                }
            }
            for (Path p : sources) {
                if (!java.nio.file.Files.exists(p)) {
                    return usage("Source input does not exist: " + p);
                }
            }
            ViaDevEngine.Report report = ViaDevEngine.analyze(from, to, jars, sources);
            String formatArg = single.getOrDefault("--format", "all").toLowerCase(Locale.ROOT);
            List<String> formats = Arrays.asList(formatArg.split(","));
            Path outDir = Path.of(single.getOrDefault("--output", "build/viadev"));
            String baseName = single.getOrDefault("--base-name", safeName(from.label()) + "-to-" + safeName(to.label()));
            List<Path> written = ViaDevEngine.writeOutputs(report, outDir, baseName, formats);
            System.out.println("ViaDev: " + from.label() + " -> " + to.label()
                    + " jars=" + from.jars().size() + "->" + to.jars().size()
                    + " changes=" + report.diff.changes.size()
                    + " removedClasses=" + report.diff.removedClasses.size()
                    + " affectedRefs=" + report.affectedCount()
                    + " sourceFindings=" + report.sourceFindings.size());
            System.out.println("  byCategory=" + report.diff.countsByCategory);
            System.out.println("  byType=" + report.diff.countsByType);
            for (Path p : written) {
                System.out.println("  wrote " + p.toAbsolutePath().normalize());
            }
            return 0;
        } catch (Exception e) {
            System.err.println("ViaDev failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return 1;
        }
    }

    private static Path optionalPath(String value) {
        return value == null || value.isBlank() ? null : Path.of(value);
    }

    private static String safeName(String s) {
        return s.replaceAll("[^A-Za-z0-9._+-]", "_");
    }

    private static int usage(String message) {
        System.err.println("ViaDev: " + message);
        System.err.println("Run with --help for usage.");
        return 2;
    }

    private static void printHelp() {
        System.out.println("ViaDev " + viaplugin.core.ViaConstants.VERSION + " - developer migration assistant");
        System.out.println();
        System.out.println("Usage: ViaDev --from <paperBootstrapDir|serverJar> --to <paperBootstrapDir|serverJar> [options]");
        System.out.println("       java -cp build/libs/ViaPlugin.jar viaplugin.viadev.ViaDevCli ...");
        System.out.println("       java -jar build/libs/ViaDev.jar ...");
        System.out.println();
        System.out.println("Options:");
        System.out.println("  --from <path>          Source Paper bootstrap dir (with versions/ and libraries/) or server jar");
        System.out.println("  --to <path>            Target Paper bootstrap dir or server jar");
        System.out.println("  --from-api <jar>       Optional explicit paper-api jar for the source side");
        System.out.println("  --to-api <jar>         Optional explicit paper-api jar for the target side");
        System.out.println("  --jar <jar[,jar...]>   Plugin JAR(s) to analyze (repeatable)");
        System.out.println("  --source <dir[,dir]>   Java source root(s) for heuristic source locations (repeatable)");
        System.out.println("  --format <list>        json,md,sarif,diff or all (default all)");
        System.out.println("  --output <dir>         Output directory (default build/viadev)");
        System.out.println("  --base-name <name>     Output file base name (default <from>-to-<to>)");
        System.out.println("  --version              Print tool version");
        System.out.println("  --help                 Print this help");
        System.out.println();
        System.out.println("Outputs: JSON, Markdown, SARIF 2.1.0, and a migration patch preview (string diff, never applied).");
        System.out.println("Version labels and file names are derived from the supplied inputs; no game version is hardcoded.");
    }
}
