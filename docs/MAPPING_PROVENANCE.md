# Mapping Data Provenance and Licensing (vpm-3)

## 第三阶段校验补充

2026-12-15 两次独立离线生成并对照七个运行时文件，内容相同。vpm-3 的 metadata.json SHA-256 为 `88e0bb66be75a03581eedcee075a611342d2ccf4e045032d9e56f506d2e7d56a`。包含目标索引、四份源索引和 conflicts.json 的摘要。受信任入口在 MappingData，受信任的 Paperclip 摘要在 ViaConstants。未把分析候选写入运行包。冲突与命名空间校验证据见 [第三阶段实测](STAGE3.md)。Apache-2.0 代码和 GPL 来源数据分开交付，正式分发前仍需人工复核。

This document describes where ViaPlugin's bundled mapping data comes from, how it is generated, its
licensing position, and known limitations. Authoritative hashes/counts are in
[`src/main/resources/mappings/metadata.json`](../src/main/resources/mappings/metadata.json); the
current generator is [`src/main/java/viaplugin/viamapping/MappingGenerator.java`](../src/main/java/viaplugin/viamapping/MappingGenerator.java).
The older [`tools/mapping/GenerateMappings.java`](../tools/mapping/GenerateMappings.java) is kept
only as a historical vpm-2 reference implementation and is not used by the current pipeline.

## Summary (2026-12-15)

- **License/distribution**: the mapping data is GPL-3.0-provenance and is **not** Apache-2.0.
  Development builds embed it for local tests; `gradlew release` produces Apache-2.0 code JARs
  without `mappings/**` plus a separately licensed GPL-3.0 data pack (`mapping-data/`,
  `ViaPlugin-mapping-data-0.1.0-alpha.1-gpl3.zip`, GPL-3.0 text). At runtime the data is read from
  `plugins/ViaPlugin/mappings/` or `-Dviaplugin.mappingsDir`; missing data fails closed. See
  [RELEASE.md](RELEASE.md).
- **Data version**: `vpm-3`; **binary format version**: `3`; **ruleset version**: `1`; **target**:
  Paper `26.1.2` (build 74, Java 25), 12,729 classes / 116,066 methods / 61,108 fields.
- **Source versions**: 1.21.8, 1.21.9, 1.21.10, 1.21.11 (four independent source sets; 1.21.9 and
  1.21.10 share CraftBukkit token `v1_21_R6` and differ in exactly one mapped member).
- **Target index**: cached Paper 26.1.2 server + API jar plus 32 cached libraries for hierarchy
  closure (same method as before; 12,729 classes).
- **Offline**: generation and runtime loading perform no network access. Importing/building the
  project resolves normal Gradle dependencies; mapping regeneration uses only `.cache/` files.
  Resource fetching (`ViaMapping fetch` / `generate` without `--offline`) is a separate, opt-in
  online step and never runs during tests or mapping generation with `--offline`.
- Generation never launches a game server. Paperclip bootstrap uses isolated `eula.txt` with
  `eula=false` (stops at the EULA check after patching/downloading libraries). Real server
  integration tests use only the pre-authorized isolated `test-fixtures/servers/` directories.

## Inputs

All inputs live under `.cache/` (ignored by git) and are not downloaded by the generator. For source
versions, `reobf.tiny` is extracted from the cached patched server jar (located at
`META-INF/mappings/reobf.tiny`), and the bootstraps in this workspace have the extracted copies
under `.cache/paper-bootstrap-<v>/META-INF/mappings/reobf.tiny`. The generator hashes every input
and records `inputs[]` and `provenance.resources[]` in `metadata.json`.

| Role | Cached path | SHA-256 |
|---|---|---|
| target-server | `.cache/paper-bootstrap-26.1.2/versions/26.1.2/paper-26.1.2.jar` | `bfdb3db598e2d9b066f65e7e1a3be1acc8b11b3fa38360593375e8dd1d060dac` |
| target-api | `.cache/paper-bootstrap-26.1.2/libraries/io/papermc/paper/paper-api/26.1.2.build.74-stable/paper-api-26.1.2.build.74-stable.jar` | `66d38ebfcc4fde9241d925f5cf78b68cf39d93ecb9c99c263961ba7485a3c3bf` |
| source-1.21.8-server | `.cache/paper-bootstrap-1.21.8/versions/1.21.8/paper-1.21.8.jar` | `c64fb7dbc95cd15aa0b7460a5b1e117eef5ee91c4e6fa7a8f1fe6487b6c31507` |
| source-1.21.8-reobf | `.cache/paper-bootstrap-1.21.8/META-INF/mappings/reobf.tiny` | `1c1c48c2f6e8e7ab9b8ca0bc4e4644a76a1fe48ec57629e2bbd57f8eb38760f1` |
| source-1.21.9-server | `.cache/paper-bootstrap-1.21.9/versions/1.21.9/paper-1.21.9.jar` | `6c78b633ba0bed3bac5504c41f50aeb1a78ee138f2e5e9b5985b08eda0cbeeff` |
| source-1.21.9-reobf | `.cache/paper-bootstrap-1.21.9/META-INF/mappings/reobf.tiny` | `b356c8e85db159185ef9d3b05267c4ed45278b3e77f2c9625b34a734e7b3a004` |
| source-1.21.10-server | `.cache/paper-bootstrap-1.21.10/versions/1.21.10/paper-1.21.10.jar` | `8163aae3da901af7c4bf910cd8f27f5b28f02f2a7a572122f70f34c941f09cea` |
| source-1.21.10-reobf | `.cache/paper-bootstrap-1.21.10/META-INF/mappings/reobf.tiny` | `dd77cbbc155d5abe33b4ad3af9dbe78d093fe3bf3c7e034bcecc4719f2a133b4` |
| source-1.21.11-server | `.cache/paper-bootstrap-1.21.11/versions/1.21.11/paper-1.21.11.jar` | `266aa45b40bb0d27f10d22a148f878bb0b6f3ed7789dbc1a55fb849abe41bd3a` |
| source-1.21.11-reobf | `.cache/paper-bootstrap-1.21.11/META-INF/mappings/reobf.tiny` | `5028247881868f33795961b8387bb1b13c018b83e4523a77c8a8d8efcd8f6fee` |
| target-library (32 jars) | `.cache/paper-bootstrap-26.1.2/libraries/**` | listed individually under roles `target-library:<relative path>` |

Verified version catalog (`src/main/resources/viamapping/versions.json`) was produced from the
official PaperMC Fill API v3 (`projects/paper/versions/<v>/builds/latest`) on 2026-12-15. It records
20 existing Paper builds and the absent version identifiers `1.20.3`, `1.21.2`, `26.1`. Paper jars,
APIs and library jars are **not redistributed**; only derived mapping data and metadata are shipped.
1.21.9's latest Paper build was channel **ALPHA** (build 59) at verification time; 1.21.10 is STABLE
build 130. No claim is made that 1.21.9 is a stable Paper channel.

## How the data is produced

1. **Target index** (`target-index.bin.gz`): ASM reads every class (skipping `module-info.class` and
   `META-INF/versions/`) from the cached 26.1.2 server jar and Paper API jar; the transitive supertype
   closure outside index/JDK is resolved from the cached 26.1.2 libraries. Record layout is unchanged
   from vpm-2; the file header format is 3. The target has 12,729 classes / 116,066 methods /
   61,108 fields.
2. **Source mappings** (`source-<version>.bin.gz`): parse Tiny v2 `reobf.tiny`
   (`mojang -> spigot`), reverse class mapping to `spigot -> mojang`, remap member descriptors and
   owners to the Spigot namespace, and record access flags/hierarchy. Source counts:

   | Version | Token | Classes | Methods | Fields | Resource SHA-256 |
   |---|---|---:|---:|---:|---|
   | 1.21.8 | `v1_21_R5` | 7,332 | 46,221 | 30,182 | `79b695b4a677f1dd6b27b8625ad11e84f7f4d3ecf09c66c1d5e40126835286ed` |
   | 1.21.9 | `v1_21_R6` | 7,555 | 47,800 | 31,113 | `8eca92f96fcbec2ef2e67335c9df3a37a15bf9e03be123cbd6aa653cd7bb4bc8` |
   | 1.21.10 | `v1_21_R6` | 7,555 | 47,801 | 31,118 | `04639229196ae8f18b370606632ff6fad958bf67cbab4b1c2e9747e3efa817a6` |
   | 1.21.11 | `v1_21_R7` | 7,732 | 48,886 | 31,939 | `e3df22272fb700eb3446404572e39c08f5ab239236f8d06c1d308e98fe098107` |

3. **Conflicts** (`conflicts.json`): for every class/member key present in more than one source
   version, compare mapped target signatures. Current count: 8,980 (`CLASS_TARGET_CONFLICT` 70,
   `MEMBER_TARGET_CONFLICT` 8,910). Token aliases are handled at runtime with agreement checks; the
   only conflict where both `v1_21_R6` versions are present and disagree is
   `net/minecraft/world/entity/decoration/EntityItemFrame#m:y ()I` (1.21.9 → `ItemFrame.getAnalogOutput()I`,
   1.21.10 → `ItemFrame.getRotation()I`). `ItemStack#m:M ()I` → `getCount()I` for 1.21.8/1.21.9/1.21.10 but
   `getPopTime()I` for 1.21.11; a mixed-version or unversioned class referencing it fails closed.
4. **Coverage**: computed against the target index; renamed-class and total-class missing counts are
   reported separately (see `docs/VIAMAPPING.md` §6). Historical numbers match: 1.21.11 renamed
   missing classes 93, missing methods 5,733, missing fields 645; 1.21.8 538 / 6,648 / 1,264.
5. **Determinism**: no timestamps or generation-time host data are embedded; sorted inputs/keys are
   used. Two consecutive offline generations of the same four sources produced identical SHA-256 for
   all 7 package files. Fetch timestamps live only in `.cache/viamapping/resources/<v>.json`.

## Provenance/licensing notes

- `reobf.tiny` is Paper's obfuscation/mapping artifact and is treated as GPL-3.0-provenance mapping
  data. The generated source mapping resources are distributed as a separate GPL-3.0 data pack with
  the GPL-3.0 text, not inside the Apache-2.0 code JAR in `gradlew release`.
- Hashes are recorded for all inputs including target libraries, source server jars and extracted
  `reobf.tiny` files; see `metadata.json` `inputs[]` and `provenance.resources[]`.
- Formal public release still requires human legal review or replacing the data source; this
  document is not legal advice.
