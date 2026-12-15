package viaprobe.worldedit;

import com.sk89q.worldedit.EditSession;
import com.sk89q.worldedit.WorldEdit;
import com.sk89q.worldedit.bukkit.BukkitWorld;
import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.world.block.BlockState;
import com.sk89q.worldedit.world.block.BlockTypes;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Functional WorldEdit probe, deployed alongside WorldEdit 7.4.2 in the third-party
 * integration test. It performs a real WorldEdit block edit through the WorldEdit API
 * (which exercises WorldEdit's version adapter / NMS bridge) instead of only checking that
 * the plugin loads. It works on Paper 1.21.11 natively and is used to check whether
 * ViaPlugin makes the 1.21.11 adapter work on Paper 26.1.2.
 */
public final class WorldEditProbePlugin extends JavaPlugin {

    @Override
    public void onEnable() {
        try {
            World world = Bukkit.getWorlds().get(0);
            BukkitWorld weWorld = new BukkitWorld(world);
            BlockVector3 pos = BlockVector3.at(8, 70, 8);
            EditSession session = WorldEdit.getInstance().newEditSessionBuilder().world(weWorld).build();
            boolean changed = session.setBlock(pos, BlockTypes.STONE.getDefaultState());
            session.close();
            BlockState state = weWorld.getBlock(pos);
            getLogger().info("[WorldEditProbe] world=" + world.getName() + " changed=" + changed
                    + " block=" + state.getBlockType());
            if (state.getBlockType() != BlockTypes.STONE) {
                throw new IllegalStateException("block did not change to STONE, got " + state.getBlockType());
            }
            getLogger().info("[VIAPLUGIN-PROBE] worldedit-probe=ok");
        } catch (Throwable t) {
            getLogger().severe("[VIAPLUGIN-PROBE] worldedit-probe=fail " + t);
            throw new IllegalStateException("worldedit-probe failed", t);
        }
    }
}
