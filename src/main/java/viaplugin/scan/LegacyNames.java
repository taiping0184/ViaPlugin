package viaplugin.scan;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Heuristics for recognizing legacy Spigot/CraftBukkit names and old-version strings.
 * Structural legacy names (versioned CraftBukkit/NMS packages) are always recognized;
 * plain Spigot-mapped NMS names can only be confirmed against the target server class
 * index or the mapping engine.
 */
final class LegacyNames {
    private static final Pattern VERSIONED_CRAFTBUKKIT =
            Pattern.compile("^org\\.bukkit\\.craftbukkit\\.v\\d+_\\d+_R\\d+(?:\\..*)?$");
    private static final Pattern VERSIONED_NMS =
            Pattern.compile("^net\\.minecraft\\.(?:server\\.)?v\\d+_\\d+_R\\d+(?:\\..*)?$");
    private static final Pattern VERSIONED_SEGMENT =
            Pattern.compile("(?:^|[./])v\\d+_\\d+_R\\d+(?:[./]|$)");
    private static final Pattern DOTTED_CLASS_NAME =
            Pattern.compile("^[A-Za-z_$][A-Za-z0-9_$]*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*)+$");
    private static final Set<String> LEGACY_NMS_BASENAMES = Set.of(
            "EntityPlayer", "EntityHuman", "EntityLiving", "EntityInsentient", "EntityMonster",
            "WorldServer", "World", "PlayerConnection", "ServerConnection", "NetworkManager",
            "Packet", "PacketDataSerializer", "MinecraftKey", "IChatBaseComponent",
            "ChatComponentText", "NBTTagCompound", "NBTTagList", "EnumProtocol",
            "EntityTypes", "IBlockAccess", "ChunkCoordIntPair", "BlockPosition");

    private LegacyNames() {
    }

    static boolean isVersionedCraftBukkit(String dotted) {
        return dotted != null && VERSIONED_CRAFTBUKKIT.matcher(dotted).matches();
    }

    static boolean isVersionedNms(String dotted) {
        return dotted != null && VERSIONED_NMS.matcher(dotted).matches();
    }

    static boolean isNms(String dotted) {
        return dotted != null && dotted.startsWith("net.minecraft.");
    }

    static boolean isBukkitApi(String dotted) {
        if (dotted == null) {
            return false;
        }
        return dotted.startsWith("org.bukkit.")
                || dotted.startsWith("org.spigotmc.")
                || dotted.startsWith("io.papermc.paper.")
                || dotted.startsWith("com.destroystokyo.paper.");
    }

    /**
     * Legacy check for an NMS reference. With a loaded target index, anything absent from
     * the target server is legacy/missing; without the index only well-known Spigot-mapped
     * names are treated as legacy (everything else is reported as unverified).
     */
    static boolean looksLegacyNmsDotted(String dotted, TargetClassIndex targetIndex) {
        if (dotted == null) {
            return false;
        }
        if (isVersionedNms(dotted)) {
            return true;
        }
        if (targetIndex != null && targetIndex.available()) {
            return !targetIndex.contains(dotted);
        }
        return LEGACY_NMS_BASENAMES.contains(simpleName(dotted));
    }

    /** Exact legacy class name check used for Class.forName/loadClass string constants. */
    static boolean looksLikeLegacyClassName(String dotted, TargetClassIndex targetIndex) {
        if (dotted == null || dotted.isEmpty()) {
            return false;
        }
        if (isVersionedCraftBukkit(dotted) || isVersionedNms(dotted)) {
            return true;
        }
        if (isNms(dotted)) {
            if (targetIndex != null && targetIndex.available()) {
                return !targetIndex.contains(dotted);
            }
            return LEGACY_NMS_BASENAMES.contains(simpleName(dotted));
        }
        return false;
    }

    static boolean looksLikeLegacyInternalName(String internalName, TargetClassIndex targetIndex) {
        if (internalName == null || internalName.isEmpty()) {
            return false;
        }
        return looksLikeLegacyClassName(internalName.replace('/', '.'), targetIndex);
    }

    /** Whether any substring of a string constant points at a legacy versioned/Spigot-mapped name. */
    static boolean looksLikeLegacyString(String s, TargetClassIndex targetIndex) {
        if (s == null || s.isEmpty() || s.length() > 300) {
            return false;
        }
        if (s.contains("org.bukkit.craftbukkit.v") && VERSIONED_CRAFTBUKKIT.matcher(s).find()) {
            return true;
        }
        if (VERSIONED_SEGMENT.matcher(s).find()) {
            return true;
        }
        if (s.startsWith("net.minecraft.") && DOTTED_CLASS_NAME.matcher(s).matches()) {
            return looksLikeLegacyClassName(s, targetIndex);
        }
        return false;
    }

    static String simpleName(String dotted) {
        int idx = dotted.lastIndexOf('.');
        String simple = idx >= 0 ? dotted.substring(idx + 1) : dotted;
        int dollar = simple.lastIndexOf('$');
        return dollar >= 0 ? simple.substring(dollar + 1) : simple;
    }

    /** Truncate text for evidence fields without throwing. */
    static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        String clean = s.replace('\n', ' ').replace('\r', ' ').toLowerCase(Locale.ROOT).isEmpty() ? s : s;
        if (clean.length() <= max) {
            return clean;
        }
        return clean.substring(0, Math.max(0, max - 3)) + "...";
    }
}
