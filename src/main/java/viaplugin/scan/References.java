package viaplugin.scan;

import java.util.List;

/**
 * Aggregated references and hints collected from all inspected classes (including
 * classes inside nested JARs). Class names are dotted Java names, sorted and unique;
 * hints preserve discovery order.
 */
public final class References {
    /** Referenced Bukkit/Spigot/Paper API classes ({@code org.bukkit.*}, {@code io.papermc.paper.*}, ...). */
    public final List<String> bukkitApi;
    /** Referenced {@code net.minecraft.*} classes that exist in the target 26.1.2 server jar. */
    public final List<String> nmsTarget;
    /** Referenced {@code net.minecraft.*} classes that are legacy-mapped or missing from the target server jar. */
    public final List<String> nmsLegacyOrMissing;
    /** Referenced NMS classes that could not be verified because the target server class index was unavailable. */
    public final List<String> nmsUnverified;
    /** Referenced versioned CraftBukkit classes, e.g. {@code org.bukkit.craftbukkit.v1_21_R5.CraftServer}. */
    public final List<String> craftBukkitVersioned;
    /** Reflection and internal-access hints. */
    public final List<Hint> reflectionHints;
    /** Version-check hints (old-version string constants and version API calls). */
    public final List<Hint> versionCheckHints;

    public References(
            List<String> bukkitApi,
            List<String> nmsTarget,
            List<String> nmsLegacyOrMissing,
            List<String> nmsUnverified,
            List<String> craftBukkitVersioned,
            List<Hint> reflectionHints,
            List<Hint> versionCheckHints) {
        this.bukkitApi = bukkitApi == null ? List.of() : List.copyOf(bukkitApi);
        this.nmsTarget = nmsTarget == null ? List.of() : List.copyOf(nmsTarget);
        this.nmsLegacyOrMissing = nmsLegacyOrMissing == null ? List.of() : List.copyOf(nmsLegacyOrMissing);
        this.nmsUnverified = nmsUnverified == null ? List.of() : List.copyOf(nmsUnverified);
        this.craftBukkitVersioned = craftBukkitVersioned == null ? List.of() : List.copyOf(craftBukkitVersioned);
        this.reflectionHints = reflectionHints == null ? List.of() : List.copyOf(reflectionHints);
        this.versionCheckHints = versionCheckHints == null ? List.of() : List.copyOf(versionCheckHints);
    }

    /** Empty reference set. */
    public static References empty() {
        return new References(List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
    }

    public List<String> bukkitApi() {
        return bukkitApi;
    }

    public List<String> nmsTarget() {
        return nmsTarget;
    }

    public List<String> nmsLegacyOrMissing() {
        return nmsLegacyOrMissing;
    }

    public List<String> nmsUnverified() {
        return nmsUnverified;
    }

    public List<String> craftBukkitVersioned() {
        return craftBukkitVersioned;
    }

    public List<Hint> reflectionHints() {
        return reflectionHints;
    }

    public List<Hint> versionCheckHints() {
        return versionCheckHints;
    }
}
