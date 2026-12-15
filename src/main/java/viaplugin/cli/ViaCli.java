package viaplugin.cli;

import viaplugin.core.Hashing;
import viaplugin.core.ViaConstants;
import viaplugin.mapping.MappingEngine;
import viaplugin.mapping.RemapIssue;
import viaplugin.mapping.RemapResult;
import viaplugin.scan.ScanReport;
import viaplugin.scan.ViaScanner;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Standalone command-line entry point ({@code java -jar ViaPlugin.jar ...}).
 *
 * <p>It performs static scans and optional OFFLINE pretraining of a plugin copy. It never
 * modifies the original plugin JAR and never starts or connects to a Minecraft server.</p>
 */
public final class ViaCli {
    private ViaCli() {
    }

    public static void main(String[] args) {
        int code = run(args);
        if (code != 0) {
            System.exit(code);
        }
    }

    /** Runs the CLI and returns the process exit code (0 success, 1 error, 2 unsupported references). */
    public static int run(String[] args) {
        if (args == null || args.length == 0 || args[0].equals("help") || args[0].equals("--help") || args[0].equals("-h")) {
            usage();
            return 0;
        }
        String command = args[0].toLowerCase(Locale.ROOT);
        try {
            return switch (command) {
                case "version", "--version" -> {
                    System.out.println(ViaConstants.PROJECT_NAME + " " + ViaConstants.VERSION + " (target Paper " + ViaConstants.TARGET_SERVER + ")");
                    yield 0;
                }
                case "scan" -> scan(args);
                case "remap-check" -> remapCheck(args);
                case "remap" -> remap(args);
                default -> {
                    System.err.println("Unknown command: " + args[0]);
                    usage();
                    yield 1;
                }
            };
        } catch (Throwable e) {
            Throwable cause = (e instanceof ExceptionInInitializerError || e instanceof NoClassDefFoundError)
                    && e.getCause() != null ? e.getCause() : e;
            String message = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
            System.err.println("Error: " + message);
            return 1;
        }
    }

    private static void usage() {
        System.out.println("""
                ViaPlugin CLI %s (offline; no Minecraft server required)
                Usage:
                  java -jar ViaPlugin.jar version
                  java -jar ViaPlugin.jar scan [--target-jar <paper-26.1.2.jar>] <plugin.jar>...
                  java -jar ViaPlugin.jar remap-check <plugin.jar>
                  java -jar ViaPlugin.jar remap <plugin.jar> <output.jar>
                Commands:
                  scan         Static scan only; never executes or modifies the plugin.
                  remap-check  Remap classes in memory and report counts/issues; writes nothing.
                  remap        Write a pre-transformed COPY of a plugin JAR (offline pretransform,
                               experimental; the original JAR is never modified; fails closed if any
                               class has unsupported references).
                """.formatted(ViaConstants.VERSION));
    }

    private static int scan(String[] args) {
        Path targetJar = null;
        List<Path> jars = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--target-jar") && i + 1 < args.length) {
                targetJar = Path.of(args[++i]).toAbsolutePath().normalize();
            } else {
                jars.add(Path.of(args[i]));
            }
        }
        if (jars.isEmpty()) {
            System.err.println("scan: at least one plugin JAR is required");
            return 1;
        }
        if (targetJar != null) {
            System.setProperty("viaplugin.scan.targetJar", targetJar.toString());
        }
        ViaScanner scanner = new ViaScanner();
        int code = 0;
        for (Path jar : jars) {
            ScanReport report = scanner.scan(jar);
            System.out.println(report.summary());
            if (!report.scanned()) {
                code = 1;
            }
        }
        return code;
    }

    private static int remapCheck(String[] args) throws IOException {
        if (args.length < 2) {
            System.err.println("remap-check: plugin JAR required");
            return 1;
        }
        Path jar = Path.of(args[1]);
        if (!Files.isRegularFile(jar)) {
            System.err.println("Plugin JAR not found: " + jar);
            return 1;
        }
        MappingEngine engine = MappingEngine.loadBundled();
        String digest = Hashing.sha256(jar);
        int unchanged = 0, transformed = 0, unsupported = 0;
        List<String> issues = new ArrayList<>();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory() || !entry.getName().endsWith(".class")) {
                    continue;
                }
                byte[] bytes;
                try (InputStream in = zip.getInputStream(entry)) {
                    bytes = in.readNBytes(viaplugin.core.ViaConstants.MAX_CLASS_BYTES + 1);
                    if (bytes.length > viaplugin.core.ViaConstants.MAX_CLASS_BYTES) throw new IOException("class size limit exceeded");
                }
                RemapResult result = engine.remapClass(bytes, engine.sourcePin(digest, new org.objectweb.asm.ClassReader(bytes).getClassName()));
                switch (result.status()) {
                    case UNCHANGED -> unchanged++;
                    case TRANSFORMED -> transformed++;
                    case UNSUPPORTED -> {
                        unsupported++;
                        for (RemapIssue issue : result.issues()) {
                            issues.add(entry.getName() + ": " + issue.kind() + " " + issue.owner() + " " + issue.name() + " " + issue.message());
                        }
                    }
                }
            }
        }
        System.out.println("remap-check " + jar.getFileName() + ": unchanged=" + unchanged + " transformed=" + transformed
                + " unsupported=" + unsupported + " sha256=" + Hashing.sha256(jar));
        for (String issue : issues) {
            System.out.println("  " + issue);
        }
        return unsupported > 0 ? 2 : 0;
    }

    private static int remap(String[] args) throws IOException {
        if (args.length < 3) {
            System.err.println("remap: usage remap <plugin.jar> <output.jar>");
            return 1;
        }
        Path input = Path.of(args[1]).toAbsolutePath().normalize();
        Path output = Path.of(args[2]).toAbsolutePath().normalize();
        if (!Files.isRegularFile(input)) {
            System.err.println("Plugin JAR not found: " + input);
            return 1;
        }
        if (input.equals(output)) {
            System.err.println("Refusing to overwrite the original plugin JAR: " + input);
            return 1;
        }
        if (Files.size(input) > ViaConstants.MAX_PLUGIN_JAR_BYTES) {
            System.err.println("Plugin JAR exceeds the configured size limit: " + input);
            return 1;
        }
        MappingEngine engine = MappingEngine.loadBundled();
        String digest = Hashing.sha256(input);
        Path parent = output.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = Files.createTempFile(parent == null ? Path.of(".") : parent, "viaplugin-remap-", ".tmp.jar");
        int unchanged = 0, transformed = 0, reflectionRewrites = 0;
        List<String> unsupported = new ArrayList<>();
        try {
            try (ZipFile zip = new ZipFile(input.toFile());
                 ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(temp))) {
                int entries = 0;
                long totalUncompressed = 0;
                Enumeration<? extends ZipEntry> enumeration = zip.entries();
                while (enumeration.hasMoreElements()) {
                    ZipEntry entry = enumeration.nextElement();
                    if (++entries > ViaConstants.MAX_ZIP_ENTRIES) {
                        throw new IOException("ZIP entry limit exceeded");
                    }
                    String name = entry.getName();
                    if (name.isEmpty() || name.startsWith("/") || name.startsWith("\\") || name.contains("..")
                            || name.contains(":")) {
                        throw new IOException("Unsafe ZIP entry name: " + name);
                    }
                    if (entry.isDirectory()) {
                        ZipEntry copy = new ZipEntry(name);
                        copy.setTime(entry.getTime());
                        out.putNextEntry(copy);
                        out.closeEntry();
                        continue;
                    }
                    if (!name.endsWith(".class")) {
                        ZipEntry copy = new ZipEntry(name);
                        copy.setTime(entry.getTime());
                        out.putNextEntry(copy);
                        try (InputStream in = zip.getInputStream(entry)) {
                            byte[] buffer = new byte[8192];
                            int read;
                            while ((read = in.read(buffer)) != -1) {
                                totalUncompressed += read;
                                if (totalUncompressed > ViaConstants.MAX_ZIP_UNCOMPRESSED_BYTES) {
                                    throw new IOException("ZIP uncompressed size limit exceeded");
                                }
                                out.write(buffer, 0, read);
                            }
                        }
                        out.closeEntry();
                        continue;
                    }
                    if (entry.getSize() > ViaConstants.MAX_CLASS_BYTES) {
                        throw new IOException("Class file too large: " + name);
                    }
                    byte[] bytes;
                    try (InputStream in = zip.getInputStream(entry)) {
                        bytes = in.readNBytes(ViaConstants.MAX_CLASS_BYTES + 1);
                    }
                    if (bytes.length > ViaConstants.MAX_CLASS_BYTES) {
                        throw new IOException("Class file too large: " + name);
                    }
                    totalUncompressed += bytes.length;
                    if (totalUncompressed > ViaConstants.MAX_ZIP_UNCOMPRESSED_BYTES) {
                        throw new IOException("ZIP uncompressed size limit exceeded");
                    }
                    byte[] outputBytes = bytes;
                    RemapResult result = engine.remapClass(bytes, engine.sourcePin(digest, new org.objectweb.asm.ClassReader(bytes).getClassName()));
                    switch (result.status()) {
                        case UNCHANGED -> unchanged++;
                        case TRANSFORMED -> {
                            transformed++;
                            outputBytes = result.bytes();
                            reflectionRewrites += result.reflectionChanges();
                        }
                        case UNSUPPORTED -> {
                            for (RemapIssue issue : result.issues()) {
                                unsupported.add(name + ": " + issue.kind() + " " + issue.message());
                            }
                        }
                    }
                    ZipEntry copy = new ZipEntry(name);
                    copy.setTime(entry.getTime());
                    out.putNextEntry(copy);
                    out.write(outputBytes);
                    out.closeEntry();
                }
            }
            if (!unsupported.isEmpty()) {
                System.err.println("Offline remap refused (fail-closed): " + unsupported.size() + " unsupported reference(s); no output written.");
                for (String issue : unsupported) {
                    System.err.println("  " + issue);
                }
                Files.deleteIfExists(temp);
                return 2;
            }
            try {
                Files.move(temp, output, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, output, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(temp);
            throw e;
        }
        System.out.println("Offline remap complete (experimental): output=" + output + " classes transformed=" + transformed
                + " unchanged=" + unchanged + " reflectionStringRewrites=" + reflectionRewrites
                + " originalUntouched=" + input);
        System.out.println("Note: offline pretransform is a compatibility aid, not runtime verification. Test the output on target Paper 26.1.2 before use.");
        return 0;
    }
}
