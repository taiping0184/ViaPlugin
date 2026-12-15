package viaprobe.modern;

import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Control fixture: an already-compatible plugin compiled against Paper 26.1.2 using only
 * the public Bukkit API (no NMS, no CraftBukkit). ViaPlugin must leave this plugin's
 * bytecode untouched and the plugin must enable normally on Paper 26.1.2.
 */
public final class ModernBaselinePlugin extends JavaPlugin {

    @Override
    public void onEnable() {
        try {
            getServer().getPluginManager().registerEvents(new ModernProbeListener(), this);
            String bukkitVersion = Bukkit.getBukkitVersion();
            if (bukkitVersion == null || bukkitVersion.isEmpty()) {
                throw new IllegalStateException("Bukkit.getBukkitVersion() returned no value");
            }
            getLogger().info("[ViaProbeModernBaseline] bukkit=" + bukkitVersion + " server=" + Bukkit.getVersion());
            // Only reached when every probe step succeeded.
            getLogger().info("[VIAPLUGIN-PROBE] modern-baseline=ok");
        } catch (Throwable t) {
            getLogger().severe("[VIAPLUGIN-PROBE] modern-baseline=fail " + t);
            throw new IllegalStateException("modern-baseline probe failed", t);
        }
    }
}
