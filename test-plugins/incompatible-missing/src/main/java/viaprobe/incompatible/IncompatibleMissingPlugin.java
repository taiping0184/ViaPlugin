package viaprobe.incompatible;

import net.minecraft.world.inventory.ClickType;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Incompatible fixture: compiled against Paper 1.21.11 and reobfuscated to Spigot names.
 * It references a REAL 1.21.11 NMS class, {@code net.minecraft.world.inventory.ClickType}
 * (Spigot runtime name {@code net.minecraft.world.inventory.InventoryClickType}), that is
 * genuinely absent from the Paper 26.1.2 server jar (neither name exists there).
 *
 * <p>Native 1.21.11: class links and the plugin enables (logging the "unexpectedly-ok"
 * marker, which shows the fixture is valid on the old server). Native 26.1.2: fails
 * linkage with {@code NoClassDefFoundError: net/minecraft/world/inventory/InventoryClickType}.
 * ViaPlugin must report this plugin as UNSUPPORTED instead of silently patching it; the
 * marker below must never be printed on 26.1.2.
 */
public final class IncompatibleMissingPlugin extends JavaPlugin {

    @Override
    public void onEnable() {
        // Linkage to InventoryClickType happens here, on first execution of onEnable.
        ClickType click = ClickType.PICKUP;
        int id = click.id();
        getLogger().info("[ViaProbeIncompatibleMissing] ClickType.PICKUP id=" + id);
        getLogger().info("[VIAPLUGIN-PROBE] incompatible-missing=unexpectedly-ok");
    }
}
