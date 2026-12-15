package viaplugin.mapping;

import java.util.Map;

/**
 * Provenance metadata bundled with the mapping resources ({@code mappings/metadata.json}).
 *
 * @param dataVersion mapping data version identifier ({@code vpm-3}; legacy {@code vpm-2} is also readable)
 * @param formatVersion package format version (3; legacy 2 readable)
 * @param rulesetVersion ruleset version aligned with {@code viaplugin.core.ViaConstants#RULESET_VERSION}
 * @param targetServer target server version the data was generated for
 * @param inputSha256 SHA-256 digest of every input jar/mapping file, keyed by role
 * @param counts data set counts written by the generator
 * @param targetResource target index resource path (classpath-relative)
 * @param sourceResources source version -> resource path, in version order
 * @param sourceTokens source version -> CraftBukkit token (when known); legacy data derives fixed tokens
 * @param sourceSha256 source version -> source mapping binary SHA-256 (may be empty for legacy data)
 */
public record MappingMetadata(String dataVersion, int formatVersion, String rulesetVersion, String targetServer,
        Map<String, String> inputSha256, Map<String, Long> counts,
        String targetResource, Map<String, String> sourceResources, Map<String, String> sourceTokens,
        Map<String, String> sourceSha256) {
}
