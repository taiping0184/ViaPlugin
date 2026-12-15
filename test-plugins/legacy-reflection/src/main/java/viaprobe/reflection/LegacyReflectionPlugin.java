package viaprobe.reflection;

import java.lang.reflect.Method;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Reflection fixture: the plugin has NO compile-time NMS references. It only contains a
 * legacy Spigot-mapped NMS class-name string, {@code "net.minecraft.nbt.NBTTagCompound"},
 * which a ViaReflection implementation must rewrite to
 * {@code "net.minecraft.nbt.CompoundTag"}.
 *
 * <p>Deliberately designed so that no legacy method/field name string needs rewriting:
 * the only reflective method invoked is {@code toString()} (identity-mapped and present
 * on both 1.21.11 Spigot {@code NBTTagCompound} and 26.1.2 Mojang {@code CompoundTag}),
 * plus the public no-arg constructor. Arbitrary reflective method/field name strings are
 * outside the statically supported scope.
 *
 * <p>Expected behavior: native Paper 1.21.11 (which ships its own plugin/reflection
 * remapper) logs the ok marker; unremapped Paper 26.1.2 throws
 * {@code ClassNotFoundException: net.minecraft.nbt.NBTTagCompound}; Paper 26.1.2 with
 * ViaPlugin logs the ok marker only when class-name string rewriting is active.
 */
public final class LegacyReflectionPlugin extends JavaPlugin {

    @Override
    public void onEnable() {
        try {
            Class<?> nbtClass = Class.forName("net.minecraft.nbt.NBTTagCompound");
            Object tag = nbtClass.getConstructor().newInstance();
            Method toString = nbtClass.getMethod("toString");
            String text = (String) toString.invoke(tag);
            if (text == null || text.isEmpty()) {
                throw new IllegalStateException("Unexpected empty NBTTagCompound.toString() result");
            }
            getLogger().info("[ViaProbeLegacyReflection] loadedClass=" + nbtClass.getName()
                    + " toString=" + text);
            // Only reached after Class.forName, constructor lookup/invocation and toString succeeded.
            getLogger().info("[VIAPLUGIN-PROBE] legacy-reflection=ok");
        } catch (Throwable t) {
            getLogger().severe("[VIAPLUGIN-PROBE] legacy-reflection=fail " + t);
            throw new IllegalStateException("legacy-reflection probe failed", t);
        }
    }
}
