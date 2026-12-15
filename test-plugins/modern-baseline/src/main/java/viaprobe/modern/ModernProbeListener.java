package viaprobe.modern;

import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;

/** Trivial Bukkit listener registered by the modern baseline fixture. */
public final class ModernProbeListener implements Listener {

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Bukkit.getLogger().info("[ViaProbeModernBaseline] PlayerJoinEvent observed for "
                + event.getPlayer().getName());
    }
}
