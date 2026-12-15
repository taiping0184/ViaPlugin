package viaprobe.legacy12110;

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
 * Legacy fixture compiled against the real Paper 1.21.11 development jar (Mojang names,
 * unversioned CraftBukkit) and reobfuscated with Paper's 1.21.11 {@code reobf.tiny} to the
 * Spigot runtime names a 1.21.11 plugin build would contain (CraftBukkit {@code v1_21_R7}).
 *
 * <p>On enable it exercises, without needing an online player:
 * <ol>
 *   <li>CraftBukkit class relocation ({@code CraftServer}) and the NMS server access
 *       ({@code CraftServer.getServer()});</li>
 *   <li>NBT class/method mappings ({@code CompoundTag} -&gt; {@code NBTTagCompound},
 *       {@code putString} -&gt; {@code a}, {@code getInt} -&gt; {@code e}, ...);</li>
 *   <li>{@code ItemStack} constructor descriptor, static field and method mappings
 *       ({@code Items.STONE} -&gt; {@code Items.b}, {@code getCount} -&gt; {@code N},
 *       {@code isEmpty} -&gt; {@code f});</li>
 *   <li>Spigot-renamed methods on the live {@code MinecraftServer} instance
 *       ({@code getTickCount} -&gt; {@code am}, {@code getPlayerCount} -&gt; {@code R}).</li>
 * </ol>
 *
 * <p>{@link ServerPlayer} is only referenced as a class literal. Calling
 * {@code ServerPlayer.getStats()} (Spigot name {@code K}) needs a real
 * {@code ServerPlayer} instance, which cannot be constructed without a running server
 * world/online player, so renamed-method invocation is covered by
 * {@code MinecraftServer}, {@code CompoundTag} and {@code ItemStack} instead.
 */
public final class Legacy12110NmsPlugin extends JavaPlugin {

    @Override
    public void onEnable() {
        try {
            // 1) CraftBukkit relocation: CraftServer -> v1_21_R7/CraftServer.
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
            tag.putString("probe", "legacy-1.21.10-nms");
            tag.putInt("count", 7);
            Optional<String> stringValue = tag.getString("probe");
            Optional<Integer> intValue = tag.getInt("count");
            if (!stringValue.isPresent() || !"legacy-1.21.10-nms".equals(stringValue.get())) {
                throw new IllegalStateException("Unexpected NBT string value: " + stringValue);
            }
            if (!intValue.isPresent() || intValue.get() != 7) {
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
            stack.setCount(5);
            if (stack.getCount() != 5) {
                throw new IllegalStateException("ItemStack.setCount did not take effect: " + stack.getCount());
            }

            getLogger().info("[ViaProbeLegacy12110] craftServer=" + craftServer.getClass().getName()
                    + " nmsServer=" + nmsServer.getClass().getName()
                    + " tickCount=" + tickCount + " players=" + playerCount
                    + " nbt=" + tag + " itemStackCount=" + stack.getCount()
                    + " serverPlayerClass=" + ServerPlayer.class.getName());
            // Only reached when every probe step returned the expected value.
            getLogger().info("[VIAPLUGIN-PROBE] legacy-1.21.10-nms=ok");
        } catch (Throwable t) {
            getLogger().severe("[VIAPLUGIN-PROBE] legacy-1.21.10-nms=fail " + t);
            throw new IllegalStateException("legacy-1.21.10-nms probe failed", t);
        }
    }
}
