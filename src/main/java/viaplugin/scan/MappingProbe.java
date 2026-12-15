package viaplugin.scan;

import java.util.Optional;

/**
 * Optional bridge to the mapping engine ({@code viaplugin.mapping.MappingEngine}).
 *
 * <p>The scanner never links against the mapping package at compile time; the default
 * implementation uses reflection so scanning still compiles and works when the mapping
 * module is absent or still being built. Tests may inject a deterministic probe.</p>
 */
@FunctionalInterface
public interface MappingProbe {
    /**
     * Ask the mapper to remap one class file. Implementations must not throw for valid
     * class bytes; the scanner also catches exceptions defensively.
     */
    MappingProbeResult probeClass(byte[] classBytes);

    /**
     * Whether {@link #mapClassName(String)} can authoritatively answer whether an
     * internal class name is a legacy name that the mapper knows how to remap.
     */
    default boolean supportsClassNameMapping() {
        return false;
    }

    /**
     * Map a legacy class name (internal form, e.g. {@code net/minecraft/server/level/EntityPlayer})
     * to its target name. An empty result means "not a mapped legacy name" when
     * {@link #supportsClassNameMapping()} is {@code true}.
     */
    default Optional<String> mapClassName(String internalName) {
        return Optional.empty();
    }

    /** A probe that reports the mapper as unavailable. */
    static MappingProbe unavailable() {
        return bytes -> MappingProbeResult.notAvailable("no mapping probe configured");
    }
}
