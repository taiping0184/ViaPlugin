package viaplugin.agent;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.util.CheckClassAdapter;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import viaplugin.patch.PatchRule;
import viaplugin.patch.PluginIdentity;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Applies local declarative ViaPatch rules to a plugin class before the generic mapping
 * engine runs. Rules are local JSON data, never code; unsupported rule shapes cause the
 * patch to be skipped (the base engine still applies, nothing is forced).
 *
 * <p>Supported rule shapes: class rename, and method/field rename where the target owner
 * equals the (possibly class-remapped) source owner. Descriptor changes ({@code toDesc})
 * and owner-changing member rules are rejected by the runtime applier as not yet safe.</p>
 */
final class PatchSupport {
    private PatchSupport() {
    }

    static final class Patched {
        final byte[] bytes;
        final int changes;
        final String skippedReason;

        private Patched(byte[] bytes, int changes, String skippedReason) {
            this.bytes = bytes;
            this.changes = changes;
            this.skippedReason = skippedReason;
        }

        boolean applied() {
            return changes > 0;
        }
    }

    static Patched unchanged(byte[] original) {
        return new Patched(original, 0, null);
    }

    static Patched skipped(byte[] original, String reason) {
        return new Patched(original, 0, reason);
    }

    static PluginIdentity identity(Path jar, String sha256) {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry("plugin.yml");
            if (entry == null) {
                entry = zip.getEntry("paper-plugin.yml");
            }
            if (entry == null || entry.getSize() > 256 * 1024) {
                return null;
            }
            String yamlText;
            try (InputStream in = zip.getInputStream(entry)) {
                yamlText = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            LoaderOptions options = new LoaderOptions();
            options.setAllowDuplicateKeys(false);
            options.setMaxAliasesForCollections(20);
            options.setCodePointLimit(256 * 1024);
            Object root = new Yaml(new SafeConstructor(options)).load(yamlText);
            if (!(root instanceof Map<?, ?> map)) {
                return null;
            }
            Object name = map.get("name");
            Object version = map.get("version");
            if (name == null || version == null) {
                return null;
            }
            return new PluginIdentity(String.valueOf(name), String.valueOf(version), sha256);
        } catch (Exception e) {
            return null;
        }
    }

    static Patched apply(byte[] original, List<PatchRule> rules) {
        if (rules == null || rules.isEmpty()) {
            return unchanged(original);
        }
        for (PatchRule rule : rules) {
            if (!rule.toDesc().isEmpty()) {
                return skipped(original, "rule " + rule.sourceSummary() + " uses toDesc, which the runtime patch applier does not support");
            }
            if (!rule.isClassRule()) {
                boolean explicitTargetOwner = !rule.toOwner().isEmpty() || !rule.to().isEmpty();
                if (explicitTargetOwner) {
                    String mappedOwner = classMapped(rule.owner(), rules);
                    if (!rule.targetOwner().equals(mappedOwner)) {
                        return skipped(original, "rule " + rule.sourceSummary() + " changes owner; the runtime patch applier does not support owner-changing member rules");
                    }
                }
            }
        }
        try {
            ClassReader reader = new ClassReader(original);
            ClassWriter writer = new ClassWriter(0);
            Remapper remapper = new Remapper() {
                @Override
                public String map(String internalName) {
                    return classMapped(internalName, rules);
                }

                @Override
                public String mapMethodName(String owner, String name, String descriptor) {
                    for (PatchRule rule : rules) {
                        if (rule.isMethodRule() && rule.owner().equals(owner) && rule.name().equals(name)
                                && (rule.desc().isEmpty() || rule.desc().equals(descriptor))) {
                            return rule.targetName();
                        }
                    }
                    return name;
                }

                @Override
                public String mapFieldName(String owner, String name, String descriptor) {
                    for (PatchRule rule : rules) {
                        if (rule.isFieldRule() && rule.owner().equals(owner) && rule.name().equals(name)
                                && (rule.desc().isEmpty() || rule.desc().equals(descriptor))) {
                            return rule.targetName();
                        }
                    }
                    return name;
                }
            };
            reader.accept(new ClassRemapper(writer, remapper), 0);
            byte[] out = writer.toByteArray();
            if (java.util.Arrays.equals(out, original)) {
                return unchanged(original);
            }
            // Structural verification only (no class loading, no plugin code execution).
            try {
                ClassReader verifyReader = new ClassReader(out);
                verifyReader.accept(new CheckClassAdapter(new ClassWriter(0), false), 0);
            } catch (RuntimeException e) {
                return skipped(original, "patch output failed structural verification: " + e.getMessage());
            }
            int changes = 0;
            for (PatchRule rule : rules) {
                changes++;
            }
            return new Patched(out, changes, null);
        } catch (RuntimeException e) {
            return skipped(original, "patch application failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private static String classMapped(String internalName, List<PatchRule> rules) {
        for (PatchRule rule : rules) {
            if (rule.isClassRule() && rule.owner().equals(internalName)) {
                return rule.to();
            }
        }
        return internalName;
    }
}
