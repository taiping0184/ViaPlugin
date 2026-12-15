# ViaPlugin

**Alpha release `0.1.0-alpha.1`. This is an experimental pre-release and is NOT recommended for production servers.** It targets only **Paper 26.1.2 build 74 on Java 25** and does not promise compatibility with all legacy plugins. Test it in an isolated server first and keep backups of worlds, plugins and configuration. This project is not affiliated with or endorsed by Mojang/Microsoft, PaperMC, Spigot/Bukkit, or the ViaVersion team.

ViaPlugin is an experimental cross-version plugin bytecode compatibility layer. Without editing the original plugin JAR, asking authors to rebuild, or modifying Paper, it rewrites legacy Spigot/NMS references before class definition to Paper 26.1.2 Mojang/unversioned CraftBukkit names, and fails closed when a reference cannot be verified. The repository also contains ViaDev (version/source migration analysis) and ViaMapping (mapping generation, diagnostics, coverage and verification).

See [README.md](README.md) for the full Chinese documentation; [CHANGELOG.md](CHANGELOG.md), [CONTRIBUTING.md](CONTRIBUTING.md), [SECURITY.md](SECURITY.md), [RELEASE_BLOCKERS.md](RELEASE_BLOCKERS.md) and [COMPATIBILITY.md](COMPATIBILITY.md) provide release, contribution, security and compatibility details.

## Alpha status and scope

- **Target runtime:** Paper **26.1.2 build 74** (launcher SHA-256 `1d70b1dab9cf4a6de615209a536f3a45a2186240253c428213ce2188ab95e5f7`), Java 25.
- **Sources:** 1.21.8, 1.21.9, 1.21.10 and 1.21.11 → 26.1.2 (vpm-3, format 3). 1.21.9/1.21.10 share `v1_21_R6`; the only differing member mapping (`EntityItemFrame.y()I`) fails closed as `AMBIGUOUS_MAPPING` without explicit source evidence.
- **Strict third-party plugin fixes: 0.** No plugin-specific patch/fix is shipped. Some third-party plugins start and pass limited probes through mapping compatibility; that is not a fix of their full functionality.
- **Test-plugin recovery:** A/B/C Paper comparisons pass. Group B (no ViaPlugin) fails legacy NMS test fixtures as expected; group C (with ViaPlugin) restores them and logs `=ok`.
- **Real third-party tests:** earlier runs passed 12 limited functional checks in TA/TB/TC, but the **TAB 5.0.7 dual-client header test still fails in TB/TC** (header packet not observed; dedicated run exits non-zero). SkinsRestorer 15.11.1 and ViaVersion 5.7.2 version gates remain. Full in-game behavior (GUI, protocol, skin network, economy) is unverified.
- **Static coverage is not compatibility:** vpm-3 symbol coverage is about 84.8% (for 1.21.11: 93 renamed classes missing, 5,733 methods missing, 645 fields missing; 1.21.8: 538/6,648/1,264; 1.21.9: 509/6,345/1,119; 1.21.10: 507/6,317/1,119). There are 8,980 conflict keys (70 classes / 2,553 methods / 6,357 fields), 26,340 diagnostic candidates and 4,878 unsupported symbols; none of these numbers is a plugin compatibility rate. Candidates are offline diagnostics only and never enter the runtime pack.
- **Third-party static gaps (latest audit):** 1,593 independent reference positions / 27 symbols across the 10 third-party samples (WorldEdit 1,584, SkinsRestorer 9, the other eight 0 for that gap set), representing 4,750 cross-version projections. Positions are not proof of runtime failure.
- **26.2/26.3:** target resource/diff analysis only (6,609 / 11,404 changes). No runtime mapping pack is generated or validated for those targets. Older versions (P3) are catalog-only.

## Release artifacts

The public staging directory contains Apache-2.0 code JARs without mappings (`ViaPlugin.jar`, `ViaDev.jar`, `ViaMapping.jar`), the separately licensed GPL-3.0-provenance vpm-3 mapping data pack (`mapping-data/` and `ViaPlugin-mapping-data-0.1.0-alpha.1-gpl3.zip`), `installer-manifest-26.1.2.json`, `SHA256SUMS.txt`, source archives (`.tar.gz` and `.zip`), and release documentation. Development JARs under `build/libs/` embed mapping data for local tests and are not the public code distribution.

## Install (Alpha, isolated test server only)

1. Stop the server and back up `plugins/`, mapping data and configuration.
2. Verify downloads from the `artifacts` directory with `cd artifacts && sha256sum -c SHA256SUMS.txt` (Windows: compare with `Get-FileHash`), and confirm the Paper launcher SHA-256 matches `launcherSha256` in `installer-manifest-26.1.2.json`.
3. Put `ViaPlugin.jar` in `plugins/`.
4. Unpack `mapping-data/` into `plugins/ViaPlugin/mappings/` (or use `-Dviaplugin.mappingsDir=<absolute path>` / `VIAPLUGIN_MAPPINGS_DIR`).
5. Validate: `java -jar ViaMapping.jar manifest --pack plugins/ViaPlugin/mappings --validate installer-manifest-26.1.2.json` must exit 0 with `valid: true`.
6. Start with `-javaagent:plugins/ViaPlugin.jar` before `-jar paper-26.1.2.jar nogui`. Without `-javaagent:` no transformation happens; the plugin logs this.
7. Use `/viaplugin help`; rollback by stopping the server and restoring the previous code/mappings/manifest set. There is no auto-installer or remote update channel.

vpm-3 data requires `metadata.json`, `target-index.bin.gz`, `conflicts.json` and the four `source-1.21.*.bin.gz` files. Legacy vpm-2 is still readable but only has 1.21.8/1.21.11 sources. Trusted data digests are pinned in the runtime; changing a pack requires matching code/trusted digests, not just editing `metadata.json`.

## Commands

- In-game/console: `/viaplugin help|scan|list|info|diagnose|report|enable|disable|restore|cache` (see `docs/COMMANDS.md`). `enable`/`disable`/`restore` require a safe restart and never hot-reload plugin JARs.
- Offline: `java -jar ViaPlugin.jar remap-check <plugin.jar>` and `java -jar ViaPlugin.jar remap <plugin.jar> <output.jar>` (never edits the original JAR; fails closed).
- ViaDev: `java -jar ViaDev.jar --from 26.1.2 --to 26.3 --jar <plugin.jar> --format all --output build/viadev`; MCP stdio: `java -cp ViaDev.jar viaplugin.viadev.ViaDevMcpMain`.
- ViaMapping: `versions`, `fetch`, `generate`, `coverage`, `verify`, `diagnose`, `diff`, `update`, `manifest`; see `docs/VIAMAPPING.md` and `docs/RELEASE.md`. `--json` emits machine-readable JSON; exit codes are 0/1/2. `verify` layers 4 and 6 are `SKIPPED` unless matching evidence for the current build is supplied; `SKIPPED` is not `PASS`.
- Source bindings: `-Dviaplugin.source.<lowercase-plugin-sha256>=1.21.9` or `-Dviaplugin.source.<sha256>.<binary class name>=1.21.10`; class binding overrides JAR binding. `api-version`, ordinary strings or sibling classes must not select an NMS source alone.

## How it works

ViaAgent installs a `ClassFileTransformer` only for Paper plugin classes loaded from `plugins/`; no JDK/Paper transformation, no retransform, no continuous scanning, and it is **not a malicious-plugin sandbox**. vpm-3 mappings are generated offline from real Paper `reobf.tiny` data with a target symbol index and cross-source conflict detection. Unresolved/ambiguous references keep the original class and report issues. ViaReflection only rewrites statically evidenced constant names and some MethodHandles (declarative lookups do not inherit; public reflection walks supertypes; hidden/ambiguous cases are rejected). ViaScanner/ViaPatch/ViaCache provide static diagnostics, local declarative patches only, and cache identity/content validation. See `ARCHITECTURE.md` and `docs/REFLECTION.md`.

## Compatibility summary

| Area | Actual result | Notes |
|---|---|---|
| A: Paper 1.21.11 baseline | test fixtures pass | 1.21.9/1.21.10 fixture plugins were not run on old servers |
| B: Paper 26.1.2 without ViaPlugin | legacy fixtures fail as expected | demonstrates the probes really depend on remapping |
| C: Paper 26.1.2 with ViaPlugin | **test fixtures restored** | 1.21.8/9/10/11 NMS, reflection, API and modern fixtures `=ok`; `incompatible-missing` remains UNSUPPORTED |
| 10 real third-party plugins | limited probes passed earlier; **strict fixes 0** | **TAB dual-client header test still fails**; version gates and Skript/Vault hook limitations remain; full functionality unverified |
| Static mapping coverage | ~84.8% symbol-level | not a compatibility rate; candidates are diagnostic only; 8,980 conflicts |
| Third-party static gaps | 1,593 positions / 27 symbols | WorldEdit 1,584, SkinsRestorer 9; cannot infer runtime failure or fix count from differences |
| 26.2/26.3 | target diff only | no runtime pack, unsupported as runtime target |

## Build and test from source

Requirements: JDK 25, bundled Gradle Wrapper 9.9.4, network for the first dependency resolution (ASM 9.9.1, Gson 2.13.2, SnakeYAML 2.2, JUnit 5.14.5 for tests). Paper resources are **not** needed for the default build/unit tests/release assembly; real-server tests and mapping regeneration need operator-provided Paper resources and isolated test environments, and the operator must accept the Minecraft EULA themselves.

```bash
./gradlew --no-daemon --console=plain clean build test
./gradlew --no-daemon --console=plain verifyBytecode agentTest benchmark
./gradlew --no-daemon --console=plain release
```

`build` creates the development JARs; `release` creates `build/release/` (Apache-2.0 code JARs without `mappings/**`, separate GPL-3.0 data pack and ZIP, installer manifest, `SHA256SUMS.txt`, notices/licenses). Optional real tests: `integrationTest -PviaGroup=ALL`, `thirdPartyTest -PtpGroup=TA|TB|TC`, `e2eTest` (requires Node.js via `VIAPLUGIN_NODE`/PATH and locally installed mineflayer; neither Node deps nor third-party plugin JARs are redistributed). Test harnesses never create or modify `eula.txt`.

Project-owned built test fixture JARs under `test-fixtures/plugins-built/` and probe JARs are part of the public source repository to make tests reproducible; third-party plugin JARs under `test-fixtures/plugins-thirdparty/` are **not** redistributed (see that directory's README and `RELEASE_BLOCKERS.md`). Their licenses are not confirmed for redistribution.

CI: `.github/workflows/ci.yml` is prepared for GitHub-hosted runners (JDK 25, Gradle cache, build/unit/bytecode/agent/benchmark/release layout) and deliberately never runs real Paper servers or accepts the EULA. **The workflow has not yet been executed on GitHub**; local clean-copy verification is recorded in `RELEASE_CHECKLIST.md`.

## Known limitations and release blockers

- Alpha API/data/commands may change; not production-ready.
- Only 26.1.2 is a validated runtime target; 26.2/26.3 are analysis-only; older versions are catalog-only.
- Missing symbols, dynamic reflection, metadata pre-validation, cross-plugin calls, registries/enums, Folia and full gameplay behavior remain unsupported; TAB header test still fails.
- Performance is a short initial snapshot only; not a TPS/MSPT claim.
- Manifest/cache integrity checks are not digital signatures; no ViaInstaller project exists (only manifest/validation interfaces).
- **Licensing/name blockers:** GPL-3.0 provenance/source-offer obligations for mapping data, the legal boundary for test fixtures derived using `reobf.tiny`, third-party test sample redistribution, and project name/trademark conflicts (Minecraft/Paper/Via* naming) are **not cleared**. No hosted CI run yet. See [RELEASE_BLOCKERS.md](RELEASE_BLOCKERS.md). This staging directory must not be treated as legally cleared for public distribution.

## Licence

Project code: Apache License 2.0 ([LICENSE](LICENSE), [LICENSES/Apache-2.0.txt](LICENSES/Apache-2.0.txt)). Mapping data: GPL-3.0 provenance, distributed separately with GPL-3.0 text and provenance. Third-party components: [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and `LICENSES/` (ASM BSD-3-Clause; Gson/SnakeYAML Apache-2.0 notices; JUnit test-only EPL-2.0). **Nothing here is legal advice; legal review is required before public release.**
