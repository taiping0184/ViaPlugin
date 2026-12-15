package viaprobe.legacyapi;

import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * API-only legacy fixture: compiled against Paper 1.21.11 with {@code api-version: 1.21}
 * but using only public Bukkit API (no NMS, no CraftBukkit). It contains no legacy
 * references at all, so ViaPlugin must leave its bytecode unchanged while the plugin
 * itself still enables and logs its probe marker. It also exercises generic parsing of
 * both old-style ("1.21.11-R0.1-SNAPSHOT") and new-style ("26.1.2-...") Bukkit version
 * strings without hard-coding either server version.
 */
public final class LegacyApiPlugin extends JavaPlugin {

    @Override
    public void onEnable() {
        try {
            String bukkitVersion = Bukkit.getBukkitVersion();
            if (bukkitVersion == null || bukkitVersion.isEmpty()) {
                throw new IllegalStateException("Bukkit.getBukkitVersion() returned no value");
            }
            String numeric = bukkitVersion.split("-", 2)[0];
            String[] parts = numeric.split("\\.");
            if (parts.length < 2) {
                throw new IllegalStateException("Unrecognized Bukkit version format: " + bukkitVersion);
            }
            getLogger().info("[ViaProbeLegacyApi] bukkit=" + bukkitVersion
                    + " parsedMajorMinor=" + parts[0] + "." + parts[1]);
            getLogger().info("[VIAPLUGIN-PROBE] legacy-api=ok");
        } catch (Throwable t) {
            getLogger().severe("[VIAPLUGIN-PROBE] legacy-api=fail " + t);
            throw new IllegalStateException("legacy-api probe failed", t);
        }
    }
}
