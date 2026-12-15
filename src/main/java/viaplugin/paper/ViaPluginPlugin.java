package viaplugin.paper;

import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;
import viaplugin.core.ViaConstants;

import java.nio.file.Files;
import java.nio.file.Path;

/** Paper plugin entry point. The same JAR is also the Java agent. */
public final class ViaPluginPlugin extends JavaPlugin {
    private static ViaPluginPlugin instance;
    private Messages messages;
    private AgentBridge bridge;
    private Path pluginsDir;
    private Path dataDir;
    private ViaCommand command;

    public static ViaPluginPlugin instance() {
        return instance;
    }

    @Override
    public void onEnable() {
        instance = this;
        // Creates plugins/ViaPlugin/config.yml from the bundled default on first run.
        saveDefaultConfig();
        dataDir = getDataFolder().toPath().toAbsolutePath().normalize();
        pluginsDir = dataDir.getParent();
        if (pluginsDir == null) {
            pluginsDir = Path.of(System.getProperty("user.dir", "."), "plugins").toAbsolutePath().normalize();
        }
        try {
            Files.createDirectories(dataDir);
        } catch (Exception e) {
            getLogger().warning("Cannot create data directory " + dataDir + ": " + e.getMessage());
        }
        String language = getConfig().getString("language", "zh");
        messages = Messages.load(language);
        bridge = AgentBridge.connect();
        configureScanTarget();
        command = new ViaCommand(this, messages, bridge, pluginsDir, dataDir);
        PluginCommand pluginCommand = getCommand("viaplugin");
        if (pluginCommand != null) {
            pluginCommand.setExecutor(command);
            pluginCommand.setTabCompleter(command);
        } else {
            getLogger().severe("Command 'viaplugin' is missing from plugin.yml; management commands are unavailable.");
        }
        getLogger().info("ViaPlugin " + ViaConstants.VERSION + " plugin enabled. Target server: Paper "
                + ViaConstants.TARGET_SERVER + ", language: " + messages.language());
        if (bridge.available()) {
            String snapshot = bridge.snapshotJson();
            if (snapshot != null) {
                getLogger().info("Java agent connected through the system class loader bridge.");
                if (snapshot.contains("\"transformEnabled\": false")) {
                    getLogger().warning(messages.raw("agent-disabled"));
                }
            } else {
                getLogger().warning("Java agent runtime was found but returned no snapshot.");
            }
        } else {
            getLogger().warning(messages.raw("agent-unavailable"));
            getLogger().warning("Agent bridge diagnostic: " + bridge.error());
            getLogger().warning("Start with: java -javaagent:plugins/ViaPlugin.jar -jar paper-26.1.2.jar nogui");
        }
        getLogger().info("Original plugin JARs are never modified; transformed classes are cached under "
                + dataDir.resolve("cache"));
    }

    /**
     * Points ViaScanner at the real running Paper jar so static scans can verify API/NMS
     * targets against the actual 26.1.2 server classes on a production server, not only in
     * the development checkout. Read-only; never modifies the server jar.
     */
    private void configureScanTarget() {
        try {
            java.security.CodeSource source = getServer().getClass().getProtectionDomain().getCodeSource();
            if (source != null && source.getLocation() != null && "file".equalsIgnoreCase(source.getLocation().getProtocol())) {
                Path jar = Path.of(source.getLocation().toURI()).toAbsolutePath().normalize();
                if (Files.isRegularFile(jar) && jar.getFileName().toString().endsWith(".jar")) {
                    System.setProperty("viaplugin.scan.targetJar", jar.toString());
                }
            }
        } catch (Throwable ignored) {
            // Scanner falls back to its bundled heuristic/mapping probe when the target jar is unknown.
        }
    }

    @Override
    public void onDisable() {
        getLogger().info("ViaPlugin disabled. No plugins were hot-unloaded; agent transformations remain active until JVM exit.");
    }

    public Messages messages() {
        return messages;
    }

    public AgentBridge bridge() {
        return bridge;
    }

    public Path pluginsDir() {
        return pluginsDir;
    }

    public Path dataDir() {
        return dataDir;
    }
}
