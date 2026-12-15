# ViaPlugin v0.1.0-alpha.1 — Public Alpha Release Notes

**Status: Alpha pre-release — NOT recommended for production servers. Not yet published; publication is blocked by unresolved licensing/name/CI items in [RELEASE_BLOCKERS.md](RELEASE_BLOCKERS.md).** This is the prepared GitHub Release note for the first public snapshot. The project does not claim compatibility with all legacy plugins.

## Highlights

- **Paper 26.1.2 build 74 / Java 25 target**, with vpm-3 mapping data for four source versions: **1.21.8, 1.21.9, 1.21.10, 1.21.11**.
- **1.21.9/1.21.10 support** with shared CraftBukkit token `v1_21_R6`: source resolution requires agreement across aliased mappings; the only conflicting alias member (`EntityItemFrame.y()I`) fails closed as `AMBIGUOUS_MAPPING` unless explicit source evidence is supplied.
- **ViaPlugin runtime**: class-loading-time remapping of plugin classes under `plugins/` only, fail-closed on unsupported/ambiguous symbols, reflection/MethodHandles constant rewriting, typed source bindings, trusted pack/manifest validation, local declarative patches, scanning and cache.
- **ViaDev**: version-diff/migration analysis with inherited-member/lookup risk reporting, standalone CLI and MCP stdio server. Real 26.1.2→26.3 analysis has 11,404 differences; 26.2 has 6,609 differences (analysis only; no runtime packs for those targets).
- **ViaMapping**: CLI (`versions`, `fetch`, `generate`, `coverage`, `verify`, `diagnose`, `diff`, `update`, `manifest`), version/resource manager, unified mapping model, coverage/conflict/candidate reports, verification layers, and ViaInstaller manifest/validation interface.
- **Alpha release engineering**: Apache-2.0 code JARs without mapping data, separate GPL-3.0-provenance mapping data pack/ZIP, deterministic `SHA256SUMS.txt`, source archives, issue/PR templates, CI workflow, and documentation.

## Release artifacts

The staging directory contains:

- `repository/` — sanitized source snapshot with fresh single-commit Git history (no private history, no third-party plugin JARs, no caches/worlds/logs).
- `artifacts/ViaPlugin.jar` — Apache-2.0 runtime code, **no embedded mappings**.
- `artifacts/ViaDev.jar`, `artifacts/ViaMapping.jar` — Apache-2.0 standalone tools, no embedded mappings.
- `artifacts/installer-manifest-26.1.2.json` — `via-installer-manifest/v1` for the vpm-3 data pack.
- `artifacts/mapping-data/` and `artifacts/ViaPlugin-mapping-data-0.1.0-alpha.1-gpl3.zip` — GPL-3.0-provenance mapping data with GPL text and provenance; **not Apache-2.0**.
- `artifacts/SHA256SUMS.txt` — SHA-256 for all released artifacts/source archives (verify from inside `artifacts/`).
- `artifacts/ViaPlugin-0.1.0-alpha.1-source.tar.gz` and `.zip` — source archives matching the clean public repository commit.
- `artifacts/LICENSE`, `artifacts/LICENSES/`, `artifacts/THIRD_PARTY_NOTICES.md`, and release documentation.

## What is actually verified (and what is not)

- **Test-fixture recovery:** real Paper A/B/C comparison PASS. Group B (no ViaPlugin) fails legacy fixture plugins as expected; group C (with ViaPlugin) restores project test fixtures (1.21.8/9/10/11 NMS, reflection, API, modern baseline) and logs `=ok`; `incompatible-missing` remains UNSUPPORTED. This is **test-plugin recovery, not third-party plugin repair**.
- **Real third-party samples:** earlier/current local isolated runs completed with 12 limited functional checks per TA/TB/TC. **TAB 5.0.7 dual-client header test still fails in TB/TC** (TC dedicated run exits 1); SkinsRestorer 15.11.1 / ViaVersion 5.7.2 version gates remain. **Strict third-party plugin fixes: 0.** Full in-game GUI/protocol/skin/economy behavior is unverified.
- **Static mapping coverage (not a compatibility rate):** ~84.8% symbol-level coverage. Missing (renamed classes/methods/fields): 1.21.8 538/6,648/1,264; 1.21.9 509/6,345/1,119; 1.21.10 507/6,317/1,119; 1.21.11 93/5,733/645. 8,980 conflict keys (70 classes / 2,553 methods / 6,357 fields). 26,340 diagnostic candidates (never inserted into the runtime pack), 4,878 unsupported symbols. Third-party static gap audit: 1,593 independent positions / 27 symbols across the local sample set.
- **Tests executed for this snapshot:** local unit tests (88 tests, 13 XML suites) PASS; bytecode tests (13) PASS; agent isolated JVM test (1) PASS; benchmark PASS; clean staging build/test/verify/release PASS; release manifest validation and checksums PASS; YAML syntax of CI/templates PASS. `compatibilityTest` in the dev workspace remains `PARTIAL` (static only). Real Paper integration A/B/C PASS; TA/TB/TC 12/12 functional checks each; E2E 15/15 PASS; TAB header pair test TC FAIL (known issue). Real-server tests were executed only in isolated pre-authorized dev environments and are not included/rerun in the clean staging copy or hosted CI.
- **Not run:** GitHub Actions on hosted runners (workflow prepared but unexecuted — blocker B6); E2E/integration/third-party tests in the clean staging environment (need Paper resources, locally supplied third-party JARs, Node/mineflayer and isolated EULA acceptance).

## Install (Alpha, isolated test server only)

1. Obtain Paper 26.1.2 build 74 and Java 25 yourself (not redistributed).
2. Verify `artifacts/SHA256SUMS.txt` and confirm the Paper launcher SHA-256 matches `launcherSha256` in the installer manifest.
3. Put `ViaPlugin.jar` in `plugins/`, unpack `mapping-data/` into `plugins/ViaPlugin/mappings/`, and validate with:
   `java -jar ViaMapping.jar manifest --pack plugins/ViaPlugin/mappings --validate installer-manifest-26.1.2.json`
4. Start with `-javaagent:plugins/ViaPlugin.jar` before `-jar paper-26.1.2.jar nogui`; back up and keep a rollback set. Do not use on production servers.
5. See [README.md](README.md), [README.en.md](README.en.md) and `docs/RELEASE.md` for full commands, source bindings, limitations and rollback.

## Known issues and release blockers

See [RELEASE_BLOCKERS.md](RELEASE_BLOCKERS.md). Publication is blocked at minimum by:

- **B1** GPL-3.0 provenance/source-offer obligations for mapping data — legal review not completed.
- **B2** Project name/trademark clearance — no exact `ViaPlugin` GitHub/npm/PyPI hit found in quick checks, but similar names and the ViaVersion `Via*` ecosystem plus Minecraft/Paper marks require formal review.
- **B3** Third-party notice/license text verification (including shaded ASM/Gson/SnakeYAML and Paper API terms).
- **B4** Legal treatment of project-built test fixture JARs built using `reobf.tiny` in the public source repo.
- **B5** Third-party plugin test JARs remain excluded (some licenses unverified); any later inclusion needs per-plugin clearance.
- **B6** GitHub Actions has not run on GitHub-hosted runners yet.
- **B7** Official repository metadata/security reporting channel/tag not yet created.

Nothing in these notes is legal advice or a claim of compliance. Do not publish this release until the blockers are resolved and maintainers approve.
