package viaplugin.core;

/**
 * Central constants shared by all ViaPlugin modules.
 *
 * <p>Version-specific compatibility rules live in the mapping resources and in ViaPatch,
 * not in scattered conditionals. Keeping the target server version here makes it explicit
 * that this build targets exactly Paper 26.1.2.</p>
 */
public final class ViaConstants {
    public static final String PROJECT_NAME = "ViaPlugin";
    public static final String VERSION = "0.1.0-alpha.1";
    public static final String TARGET_SERVER = "26.1.2";
    public static final String TARGET_FAMILY = "paper-26.1";
    public static final int RULESET_VERSION = 1;
    /**
     * Bytecode transformation semantics revision, independent of the mapping data ruleset.
     * MUST be incremented whenever remap/resolution behavior changes so that previously cached
     * transformed classes are not reused across incompatible engine logic.
     * Revision 2: per-class mapping generation lock from versioned CraftBukkit references.
     * Revision 3: plugin-wide mapping generation hint for classes without versioned tokens.
     * Revision 4: verified reflective member and MethodHandles lookups, vpm-2 access flags.
     * Revision 5: vpm-3 multi-source resolution (v1_21_R6 agreement/fail-closed), generalized token hints.
     * Revision 6: typed source evidence, verified pack and class pins in cache identity.
     */
    public static final int TRANSFORMER_REVISION = 6;
    public static final String PAPER_LAUNCHER_SHA256 = "1d70b1dab9cf4a6de615209a536f3a45a2186240253c428213ce2188ab95e5f7";
    public static final String TARGET_BUILD = "26.1.2-74-e4e17fc";

    public static final String AGENT_CLASS = "viaplugin.agent.ViaAgent";
    public static final String PLUGIN_CLASS = "viaplugin.paper.ViaPluginPlugin";

    /** Only classes loaded from these directories are considered plugin classes. */
    public static final String PLUGINS_DIR_NAME = "plugins";
    public static final String DATA_DIR_NAME = "ViaPlugin";

    /** Safety limits for untrusted input. */
    public static final long MAX_PLUGIN_JAR_BYTES = 256L * 1024 * 1024;
    public static final int MAX_ZIP_ENTRIES = 50_000;
    public static final long MAX_ZIP_UNCOMPRESSED_BYTES = 1024L * 1024 * 1024;
    public static final int MAX_CLASS_BYTES = 64 * 1024 * 1024;

    private ViaConstants() {
    }
}
