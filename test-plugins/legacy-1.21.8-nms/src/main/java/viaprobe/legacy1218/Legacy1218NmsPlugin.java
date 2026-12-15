package viaprobe.legacy1218;

import java.util.Optional;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Legacy fixture compiled against the real Paper 1.21.8 development jar (Mojang names,
 * unversioned CraftBukkit) and reobfuscated with Paper's 1.21.8 {@code reobf.tiny} to the
 * Spigot runtime names a 1.21.8 plugin build would contain (CraftBukkit {@code v1_21_R5}).
 * The 1.21.8 Spigot member names differ from 1.21.11 (for example
 * {@code MinecraftServer.getTickCount} is {@code ak} in 1.21.8 and {@code am} in 1.21.11;
 * {@code ItemStack.getCount} is {@code M} in 1.21.8 and {@code N} in 1.21.11), so this
 * fixture proves ViaPlugin selects the mapping version that matches the plugin, not just
 * the newest one.
 */
public final class Legacy1218NmsPlugin extends JavaPlugin {

    @Override
    public void onEnable() {
        try {
            // 1) CraftBukkit relocation: CraftServer -> v1_21_R5/CraftServer.
            Object bukkitServer = Bukkit.getServer();
            if (!(bukkitServer instanceof CraftServer)) {
                throw new IllegalStateException("Bukkit.getServer() is not a CraftServer: "
                        + bukkitServer.getClass().getName());
            }
            CraftServer craftServer = (CraftServer) bukkitServer;
            MinecraftServer nmsServer = craftServer.getServer();
            if (nmsServer == null) {
                throw new IllegalStateException("CraftServer.getServer() returned null");
            }
            int tickCount = nmsServer.getTickCount();
            int playerCount = nmsServer.getPlayerCount();
            if (tickCount < 0 || playerCount < 0) {
                throw new IllegalStateException("Unexpected server counters: tickCount=" + tickCount
                        + " playerCount=" + playerCount);
            }

            // 2) NBT class and method mappings.
            CompoundTag tag = new CompoundTag();
            tag.putString("probe", "legacy-1.21.8-nms");
            tag.putInt("count", 8);
            Optional<String> stringValue = tag.getString("probe");
            Optional<Integer> intValue = tag.getInt("count");
            if (!stringValue.isPresent() || !"legacy-1.21.8-nms".equals(stringValue.get())) {
                throw new IllegalStateException("Unexpected NBT string value: " + stringValue);
            }
            if (!intValue.isPresent() || intValue.get() != 8) {
                throw new IllegalStateException("Unexpected NBT int value: " + intValue);
            }
            if (tag.size() != 2) {
                throw new IllegalStateException("Unexpected NBT size: " + tag.size());
            }

            // 3) ItemStack constructor descriptor (ItemLike -> IMaterial), field and methods.
            ItemStack stack = new ItemStack(Items.STONE, 3);
            if (stack.getCount() != 3 || stack.isEmpty()) {
                throw new IllegalStateException("Unexpected ItemStack state: count=" + stack.getCount()
                        + " empty=" + stack.isEmpty());
            }
            stack.setCount(6);
            if (stack.getCount() != 6) {
                throw new IllegalStateException("ItemStack.setCount did not take effect: " + stack.getCount());
            }

            getLogger().info("[ViaProbeLegacy1218] craftServer=" + craftServer.getClass().getName()
                    + " nmsServer=" + nmsServer.getClass().getName()
                    + " tickCount=" + tickCount + " players=" + playerCount
                    + " nbt=" + tag + " itemStackCount=" + stack.getCount()
                    + " serverPlayerClass=" + ServerPlayer.class.getName());
            // Only reached when every probe step returned the expected value.
            getLogger().info("[VIAPLUGIN-PROBE] legacy-1.21.8-nms=ok");
        } catch (Throwable t) {
            getLogger().severe("[VIAPLUGIN-PROBE] legacy-1.21.8-nms=fail " + t);
            throw new IllegalStateException("legacy-1.21.8-nms probe failed", t);
        }
    }
}
