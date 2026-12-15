# Bundled mapping data (`vpm-2`)

**License: GPL-3.0-provenance data, not Apache-2.0.** These files are derived from Paper/Spigot
`reobf.tiny` and related inputs; the GPL-3.0 license text is included as `LICENSE-GPL-3.0.txt`. The
development/test build embeds them for convenience; the compliant release layout (`gradlew release`)
ships Apache-2.0 code JARs without `mappings/**` and a separate GPL-3.0 mapping data pack. At runtime
the data may also be loaded from `plugins/ViaPlugin/mappings/` or `-Dviaplugin.mappingsDir`.

These compressed resources are loaded from the classpath by
`viaplugin.mapping.MappingEngine.loadBundled()` (no network access, no runtime file extraction).
They were generated offline by `tools/mapping/GenerateMappings.java` from the cached Paper jars under
`.cache/`; **do not edit them by hand**. Regenerate them with `tools/mapping/regenerate.ps1`
(see `tools/mapping/README.md`).

## Files

| File | Size | Contents |
| --- | ---: | --- |
| `metadata.json` | 8,186 B | Data version `vpm-2`, format version `2`, ruleset version `1`, target server `26.1.2`, SHA-256 of every input jar/mapping file, and counts. |
| `target-index.bin.gz` | 1,622,997 B | Paper 26.1.2 target index: 12,729 classes, 116,066 declared methods, 61,108 declared fields, plus superclass/interface hierarchy. Sources: `paper-26.1.2.jar` (10,178 classes), `paper-api-26.1.2.build.74-stable.jar` (2,282 unique classes), and 269 external supertype classes read from 32 cached Paper 26.1.2 library jars (complete hierarchy closure; generator reported 0 unresolved ancestors). |
| `source-1.21.11.bin.gz` | 1,348,293 B | Reversed Paper 1.21.11 `reobf.tiny` (Spigot -> Mojang) with Spigot-domain member descriptors: 7,732 classes (5,165 renamed), 48,886 method mappings, 31,939 field mappings, plus 9,983 old-hierarchy nodes in the Spigot name space. |
| `source-1.21.8.bin.gz` | 1,273,075 B | Reversed Paper 1.21.8 `reobf.tiny` with Spigot-domain descriptors: 7,332 classes (5,044 renamed), 46,221 method mappings, 30,182 field mappings, plus 9,465 old-hierarchy nodes. |

Total: 4,252,551 bytes for the three compressed files and metadata.

## Binary formats

All multi-byte integers and `DataOutputStream.writeUTF` strings are big-endian. Both formats start
with a magic int, a format-version int (`2`), and are GZIP-compressed.

- **Target index (`VPMT` / `0x56504D54`)**: `int classCount`; for each class (sorted by name):
  `UTF name`, `UTF superName` (empty for none), `int interfaceCount`, `UTF[] interfaces`,
  `int methodCount`, `(UTF name, UTF descriptor, int access)[]`, `int fieldCount`, `(UTF name, UTF descriptor, int access)[]`.
- **Source mapping (`VPMS` / `0x56504D53`)**: `int classCount`; for each class (sorted by Spigot name):
  `UTF spigotName`, `UTF mojangName`, `int methodCount`,
  `(UTF spigotName, UTF spigotDescriptor, UTF targetName, UTF targetDescriptor, int sourceAccess)[]`, `int fieldCount`,
  same 5-tuple array for fields; then `int hierarchyCount`, and for each class
  `UTF spigotClass`, `UTF spigotSuper` (empty for none), `int interfaceCount`, `UTF[] interfaces`.

Access values are ASM flags from the declared server member. A missing source declaration
is encoded as -1 and cannot be used for reflective renaming. Version 1 packs lack these
flags and must be replaced together with the runtime.

Only entries whose Spigot name differs from the Mojang name are present in Paper's `reobf.tiny`
(e.g. `getStats` -> `K`); unchanged names are omitted and resolved at runtime by identity fallback
against the target hierarchy.

## Provenance and licensing

- Class/member mappings come from Paper's `META-INF/mappings/reobf.tiny` shipped in
  `paper-1.21.11.jar` and `paper-1.21.8.jar` (the generator verifies the cached extracted copies are
  byte-identical to the copies inside the jars).
- The target index comes from the Paper 26.1.2 server jar, Paper API jar, and cached Paper 26.1.2
  library jars.
- Paper is distributed under GPL-3.0. The mapping data is factual rename data derived from Paper's
  mapping files; it is **not** licensed as Apache-2.0-only. See `docs/MAPPING_PROVENANCE.md` for the
  full provenance, SHA-256 hashes, and known limitations.

Authoritative input hashes and counts are in `metadata.json`; selected hashes:

| Role | File | SHA-256 |
| --- | --- | --- |
| target-server | `paper-26.1.2.jar` | `bfdb3db598e2d9b066f65e7e1a3be1acc8b11b3fa38360593375e8dd1d060dac` |
| target-api | `paper-api-26.1.2.build.74-stable.jar` | `66d38ebfcc4fde9241d925f5cf78b68cf39d93ecb9c99c263961ba7485a3c3bf` |
| source-1.21.11-server | `paper-1.21.11.jar` | `266aa45b40bb0d27f10d22a148f878bb0b6f3ed7789dbc1a55fb849abe41bd3a` |
| source-1.21.11-reobf | `reobf.tiny` | `5028247881868f33795961b8387bb1b13c018b83e4523a77c8a8d8efcd8f6fee` |
| source-1.21.8-server | `paper-1.21.8.jar` | `c64fb7dbc95cd15aa0b7460a5b1e117eef5ee91c4e6fa7a8f1fe6487b6c31507` |
| source-1.21.8-reobf | `reobf.tiny` | `1c1c48c2f6e8e7ab9b8ca0bc4e4644a76a1fe48ec57629e2bbd57f8eb38760f1` |
