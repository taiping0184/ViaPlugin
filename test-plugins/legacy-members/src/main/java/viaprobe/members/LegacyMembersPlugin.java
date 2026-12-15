package viaprobe.members;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import org.bukkit.plugin.java.JavaPlugin;

/** The owner name is unchanged. Each test must resolve the legacy member name independently. */
public final class LegacyMembersPlugin extends JavaPlugin {
    @FunctionalInterface
    interface Probe {
        boolean run() throws Throwable;
    }

    private void check(String name, Probe probe) {
        String marker = "[VIAPLUGIN-PROBE] " + name + "=";
        try {
            if (!probe.run()) throw new AssertionError("unexpected value");
            getLogger().info(marker + "ok");
        } catch (Throwable failure) {
            getLogger().severe(marker + "fail " + failure);
        }
    }

    // Both adapters contain the same legacy method name and descriptor. Use an unspawned
    // empty frame so its comparator output (0) is distinct from its rotation (3).
    private static Object frame() throws Exception {
        Object world = org.bukkit.Bukkit.getWorlds().getFirst();
        Object level = world.getClass().getMethod("getHandle").invoke(world);
        Class<?> type = Class.forName("net.minecraft.world.entity.EntityType");
        Class<?> frame = Class.forName("net.minecraft.world.entity.decoration.ItemFrame");
        Object entity = frame.getConstructor(type, Class.forName("net.minecraft.world.level.Level"))
                .newInstance(type.getField("ITEM_FRAME").get(null), level);
        frame.getMethod("setRotation", int.class).invoke(entity, 3);
        return entity;
    }

    static final class Adapter9 {
        static boolean probe() throws Exception {
            Class<?> type = Class.forName("net.minecraft.world.entity.decoration.EntityItemFrame");
            return (int) type.getMethod("y").invoke(frame()) == 0;
        }
    }

    static final class Adapter10 {
        static boolean probe() throws Exception {
            Class<?> type = Class.forName("net.minecraft.world.entity.decoration.EntityItemFrame");
            return (int) type.getMethod("y").invoke(frame()) == 3;
        }
    }

    static final class Adapter11 {
        static boolean probe() throws Exception {
            Class<?> type = Class.forName("net.minecraft.world.entity.decoration.EntityItemFrame");
            Object detached = frame();
            var inherited = type.getField("at");
            var handle = MethodHandles.publicLookup().findVarHandle(type, "at", int.class);
            int initial = inherited.getInt(detached);
            try {
                inherited.setInt(detached, 17);
                if ((int) handle.get(detached) != 17) return false;
                handle.set(detached, 23);
                return inherited.getInt(detached) == 23 && inherited.getName().equals("tickCount");
            } finally {
                inherited.setInt(detached, initial);
            }
        }
    }

    @Override
    public void onEnable() {
        if (!"A".equals(System.getProperty("viaplugin.test.group"))) {
            check("r6-9", () -> Adapter9.probe());
            check("r6-10", () -> Adapter10.probe());
            check("inherited-write", () -> Adapter11.probe());
            check("var-field", () -> {
                Class<?> stack = Class.forName("net.minecraft.world.item.ItemStack");
                var field = MethodHandles.publicLookup().findStaticVarHandle(stack, "l", stack);
                return field.get() == stack.getField("l").get(null)
                        && !field.isAccessModeSupported(java.lang.invoke.VarHandle.AccessMode.SET);
            });
        }
        check("member-field", () -> {
            Class<?> stack = Class.forName("net.minecraft.world.item.ItemStack");
            Object empty = stack.getField("l").get(null);
            return stack.isInstance(empty) && stack.getDeclaredField("l").get(null) == empty;
        });
        check("member-method", () -> {
            Class<?> stack = Class.forName("net.minecraft.world.item.ItemStack");
            var method = stack.getMethod("f");
            Object empty = stack.getField("l").get(null);
            return Boolean.TRUE.equals(method.invoke(empty))
                    && Boolean.TRUE.equals(stack.getDeclaredMethod("f").invoke(empty));
        });
        check("handle-field", () -> {
            Class<?> stack = Class.forName("net.minecraft.world.item.ItemStack");
            var getter = MethodHandles.publicLookup().findStaticGetter(stack, "l", stack);
            return stack.isInstance(getter.invoke()) && getter.invoke() == stack.getField("l").get(null);
        });
        check("handle-virtual", () -> {
            Class<?> stack = Class.forName("net.minecraft.world.item.ItemStack");
            var test = MethodHandles.publicLookup().findVirtual(stack, "f", MethodType.methodType(boolean.class));
            return (boolean) test.invoke(stack.getField("l").get(null));
        });
        check("handle-static", () -> {
            Class<?> stack = Class.forName("net.minecraft.world.item.ItemStack");
            var matches = MethodHandles.publicLookup().findStatic(stack, "a",
                    MethodType.methodType(boolean.class, stack, stack));
            Object empty = stack.getField("l").get(null);
            return (boolean) matches.invoke(empty, empty);
        });
    }
}
