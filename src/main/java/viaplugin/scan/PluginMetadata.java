package viaplugin.scan;

import java.util.List;

/**
 * Metadata parsed from {@code plugin.yml} and/or {@code paper-plugin.yml}.
 *
 * <p>Values missing from the descriptor are represented as empty strings or empty lists,
 * never {@code null}. Unknown or unsafe YAML tags are rejected by the safe SnakeYAML
 * constructor and surface as a finding instead of an exception.</p>
 *
 * @param name                       plugin name
 * @param version                    plugin version string
 * @param main                       main class name
 * @param apiVersion                 Bukkit/Paper API version declared by the plugin, or {@code ""}
 * @param depend                     hard plugin dependencies ({@code depend})
 * @param softdepend                 optional plugin dependencies ({@code softdepend})
 * @param loadbefore                 plugins this plugin should load before ({@code loadbefore})
 * @param authors                    authors
 * @param description                description
 * @param website                    website
 * @param paperPlugin                {@code true} if {@code paper-plugin.yml} was present
 * @param sourceFiles                descriptor files that were present and parsed, e.g. {@code plugin.yml}
 * @param paperServerDependencies    {@code dependencies.server} entries from {@code paper-plugin.yml}
 * @param paperBootstrapDependencies {@code dependencies.bootstrap} entries from {@code paper-plugin.yml}
 * @param paperPluginDependencies    {@code dependencies.plugins} entries from {@code paper-plugin.yml}
 */
public record PluginMetadata(
        String name,
        String version,
        String main,
        String apiVersion,
        List<String> depend,
        List<String> softdepend,
        List<String> loadbefore,
        List<String> authors,
        String description,
        String website,
        boolean paperPlugin,
        List<String> sourceFiles,
        List<String> paperServerDependencies,
        List<String> paperBootstrapDependencies,
        List<String> paperPluginDependencies) {

    public PluginMetadata {
        name = name == null ? "" : name;
        version = version == null ? "" : version;
        main = main == null ? "" : main;
        apiVersion = apiVersion == null ? "" : apiVersion;
        depend = depend == null ? List.of() : List.copyOf(depend);
        softdepend = softdepend == null ? List.of() : List.copyOf(softdepend);
        loadbefore = loadbefore == null ? List.of() : List.copyOf(loadbefore);
        authors = authors == null ? List.of() : List.copyOf(authors);
        description = description == null ? "" : description;
        website = website == null ? "" : website;
        sourceFiles = sourceFiles == null ? List.of() : List.copyOf(sourceFiles);
        paperServerDependencies = paperServerDependencies == null ? List.of() : List.copyOf(paperServerDependencies);
        paperBootstrapDependencies = paperBootstrapDependencies == null ? List.of() : List.copyOf(paperBootstrapDependencies);
        paperPluginDependencies = paperPluginDependencies == null ? List.of() : List.copyOf(paperPluginDependencies);
    }

    /** Empty metadata used when no descriptor could be read. */
    public static PluginMetadata empty() {
        return new PluginMetadata("", "", "", "", List.of(), List.of(), List.of(), List.of(), "", "", false,
                List.of(), List.of(), List.of(), List.of());
    }
}
