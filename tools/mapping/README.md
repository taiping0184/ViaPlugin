# Mapping Data Generator (ViaMapping / vpm-3)

The current mapping generator is [`src/main/java/viaplugin/viamapping/MappingGenerator.java`](../../src/main/java/viaplugin/viamapping/MappingGenerator.java), driven by the ViaMapping CLI (`build/libs/ViaMapping.jar generate`) and wrapped by [`regenerate.ps1`](regenerate.ps1). It builds the vpm-3 package in `src/main/resources/mappings/` from the real Paper jars/mapping files cached under `.cache/`; generation itself needs **no network** and **does not launch Minecraft/Paper**.

`GenerateMappings.java` in this directory is the **legacy vpm-2 reference implementation** (fixed target 26.1.2 and only 1.21.8/1.21.11 sources). It is not used by the current pipeline and must not be used to regenerate the bundled data.

## Requirements

- JDK 25 (`../tools/jdk-25.0.5+8` or `java` on PATH).
- Cached bootstrap directories under `.cache/`:
  - target: `.cache/paper-bootstrap-26.1.2` (patched server jar, `paper-api-*.jar`, target libraries, `eula=false`);
  - sources: `.cache/paper-bootstrap-1.21.8`, `paper-bootstrap-1.21.9`, `paper-bootstrap-1.21.10`, `paper-bootstrap-1.21.11` (patched server jar, API, and `META-INF/mappings/reobf.tiny`).
- Online fetch of missing resources is separate and opt-in: `java -jar build/libs/ViaMapping.jar fetch --version <v>`; use `tools/mapping/regenerate.ps1 -Offline` (or `generate --offline`) for deterministic offline regeneration. Paperclip bootstrap never sets `eula=true`.

## Regenerate (offline)

From `ViaPlugin/`:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools\mapping\regenerate.ps1 -Offline
# equivalent:
java -Xmx2G -jar build\libs\ViaMapping.jar generate `
  --from 1.21.8,1.21.9,1.21.10,1.21.11 --to 26.1.2 --offline `
  --workspace . --output src\main\resources\mappings
```

`regenerate.ps1` defaults to `-From "1.21.8,1.21.9,1.21.10,1.21.11" -To "26.1.2" -Output "src/main/resources/mappings"` and also writes analysis to `build/viamapping/analysis/<to>/` and the installer manifest. If `build/libs/ViaMapping.jar` is missing it first runs `gradlew --offline --no-daemon viaMappingJar`.

## What the vpm-3 generator does

1. Builds the target index from the cached 26.1.2 server jar and Paper API jar, closing the supertype hierarchy from cached 26.1.2 libraries (12,729 classes / 116,066 methods / 61,108 fields).
2. Parses each requested source version's Tiny v2 `reobf.tiny` (`mojang -> spigot`), reverses it, and writes `source-<version>.bin.gz` with class/member/access/hierarchy mappings and the detected CraftBukkit token (`v1_21_R5`, `v1_21_R6`, `v1_21_R7`).
3. Compares mapped targets across source versions and writes `conflicts.json` (currently 8,980 conflicts; `EntityItemFrame#m:y ()I` is the only member where 1.21.9/1.21.10 disagree).
4. Writes deterministic `metadata.json` (no timestamps; includes `target`, `sources[]`, `counts`, `conflicts`, legacy-compatible `inputs[]`, and `provenance.resources[]`) and binary files with format header 3 (record layout unchanged from vpm-2).
5. Reports coverage gaps using the documented split: renamed classes missing target vs all missing mapped classes, target-member missing where owner exists, and owner-class-missing members separately.

See [`docs/VIAMAPPING.md`](../../docs/VIAMAPPING.md) and [`docs/MAPPING_PROVENANCE.md`](../../docs/MAPPING_PROVENANCE.md) for format, coverage definitions, provenance hashes and limits. Legacy vpm-2 binary layout notes in `src/main/resources/mappings/README.md` remain useful for record layout only; data version/format are now `vpm-3`/`3`.
