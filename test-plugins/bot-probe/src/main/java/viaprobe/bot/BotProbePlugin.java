package viaprobe.bot;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Robot E2E probe plugin. It observes real protocol-bot actions (join, chat, command,
 * movement, block place, block break, quit) and logs stable [VIAPLUGIN-PROBE] markers.
 * It also persists a small value to its data folder to verify restart persistence.
 */
public final class BotProbePlugin extends JavaPlugin implements Listener, CommandExecutor {
    private final Map<UUID, Location> joinLocations = new HashMap<>();
    private final Set<UUID> moved = new HashSet<>();
    private volatile String persisted = "";

    @Override
    public void onEnable() {
        getServer().getPluginManager().registerEvents(this, this);
        PluginCommand command = getCommand("botprobe");
        if (command != null) {
            command.setExecutor(this);
        } else {
            getLogger().severe("[VIAPLUGIN-PROBE] bot-plugin=fail command-missing");
        }
        loadState();
        getLogger().info("[VIAPLUGIN-PROBE] bot-plugin=ok");
        if (!persisted.isEmpty()) {
            getLogger().info("[VIAPLUGIN-PROBE] bot-persist=" + persisted);
        }
    }

    private File stateFile() {
        return new File(getDataFolder(), "state.yml");
    }

    private void loadState() {
        File file = stateFile();
        if (!file.isFile()) {
            return;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        persisted = yaml.getString("remember", "");
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        joinLocations.put(player.getUniqueId(), player.getLocation().clone());
        getLogger().info("[VIAPLUGIN-PROBE] bot-join=ok " + player.getName());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        getLogger().info("[VIAPLUGIN-PROBE] bot-quit=ok " + event.getPlayer().getName());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        String text = PlainTextComponentSerializer.plainText().serialize(event.message());
        getLogger().info("[VIAPLUGIN-PROBE] bot-chat=ok " + event.getPlayer().getName() + ":" + text);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        Location origin = joinLocations.get(id);
        if (origin == null || moved.contains(id)) {
            return;
        }
        if (event.getTo() != null && origin.getWorld() == event.getTo().getWorld()
                && origin.distanceSquared(event.getTo()) > 1.0D) {
            moved.add(id);
            getLogger().info("[VIAPLUGIN-PROBE] bot-move=ok " + event.getPlayer().getName()
                    + " from=" + fmt(origin) + " to=" + fmt(event.getTo()));
        }
    }

    private static String fmt(Location l) {
        return String.format(java.util.Locale.ROOT, "%.2f,%.2f,%.2f", l.getX(), l.getY(), l.getZ());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        getLogger().info("[VIAPLUGIN-PROBE] bot-place=ok " + event.getPlayer().getName() + " "
                + event.getBlockPlaced().getType());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        getLogger().info("[VIAPLUGIN-PROBE] bot-break=ok " + event.getPlayer().getName() + " "
                + event.getBlock().getType());
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "ping" : args[0].toLowerCase(java.util.Locale.ROOT);
        if (sub.equals("give") && sender instanceof Player player) {
            player.getInventory().addItem(new ItemStack(Material.DIRT, 16));
            getLogger().info("[VIAPLUGIN-PROBE] bot-command=ok give " + player.getName());
            player.sendMessage("botprobe-give=ok");
            return true;
        }
        if (sub.equals("remember") && args.length >= 2) {
            persisted = args[1];
            try {
                getDataFolder().mkdirs();
                YamlConfiguration yaml = new YamlConfiguration();
                yaml.set("remember", persisted);
                yaml.save(stateFile());
                getLogger().info("[VIAPLUGIN-PROBE] bot-remember=ok " + persisted);
                if (sender instanceof Player) {
                    sender.sendMessage("botprobe-remember=ok");
                }
                return true;
            } catch (IOException e) {
                getLogger().severe("[VIAPLUGIN-PROBE] bot-remember=fail " + e);
                return true;
            }
        }
        getLogger().info("[VIAPLUGIN-PROBE] bot-command=ok " + sub + " " + sender.getName());
        if (sender instanceof Player) {
            sender.sendMessage("botprobe-ok");
        }
        return true;
    }
}
