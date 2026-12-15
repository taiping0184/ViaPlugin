package viaplugin.mapping;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the GPL-3.0-compliant release layout: mapping data can be loaded from an external
 * data directory instead of being embedded in the code JAR.
 */
class MappingExternalDataTest {
    @TempDir
    Path temp;

    @Test
    void loadsMappingDataFromExternalDirectoryWhenConfigured() throws Exception {
        Path sourceDir = Path.of("src/main/resources/mappings");
        assertTrue(Files.isDirectory(sourceDir), "mapping resources directory missing: " + sourceDir);
        Path external = temp.resolve("mapping-data");
        Files.createDirectories(external);
        try (var stream = Files.list(sourceDir)) {
            for (Path file : (Iterable<Path>) stream::iterator) {
                if (Files.isRegularFile(file) && !file.getFileName().toString().equals("README.md")) {
                    Files.copy(file, external.resolve(file.getFileName()));
                }
            }
        }
        String old = System.getProperty("viaplugin.mappingsDir");
        try {
            System.setProperty("viaplugin.mappingsDir", external.toString());
            MappingData data = MappingData.load();
            assertNotNull(data.metadata);
            assertEquals(MappingEngine.DATA_VERSION, data.metadata.dataVersion());
            assertEquals(3, data.metadata.formatVersion());
            assertTrue(data.target.classes.size() > 1000, "target index should be loaded from external files");
            assertTrue(data.target.hasClass("net/minecraft/world/item/ItemStack"));
            assertTrue(data.source1111.classes.size() > 1000);
            assertTrue(data.source112.classes.size() > 1000);
            assertEquals(4, data.sources.size());
            assertNotNull(data.source("1.21.9"));
            assertNotNull(data.source("1.21.10"));
            Path metadata = external.resolve("metadata.json");
            Path conflict = metadata.resolveSibling("conflicts.json");
            Files.writeString(conflict, "[]");
            assertThrows(IllegalStateException.class, MappingData::load);
            Files.writeString(metadata, Files.readString(metadata).replace("\"formatVersion\": 3", "\"formatVersion\": 1"));
            var failure = assertThrows(IllegalStateException.class, MappingData::load);
            assertTrue(failure.getMessage().contains("Untrusted mapping metadata"));
        } finally {
            if (old == null) {
                System.clearProperty("viaplugin.mappingsDir");
            } else {
                System.setProperty("viaplugin.mappingsDir", old);
            }
        }
    }

    @Test
    void explicitExternalDirectoryWithoutMetadataFailsClosed() {
        String old = System.getProperty("viaplugin.mappingsDir");
        try {
            System.setProperty("viaplugin.mappingsDir", temp.toString());
            IllegalStateException e = assertThrows(IllegalStateException.class, MappingData::load);
            assertTrue(e.getMessage().contains("metadata.json"), e.getMessage());
        } finally {
            if (old == null) {
                System.clearProperty("viaplugin.mappingsDir");
            } else {
                System.setProperty("viaplugin.mappingsDir", old);
            }
        }
    }
}
