# Changelog

All notable changes to ViaPlugin are documented here. The project follows a pre-release Alpha versioning scheme; breaking changes should be expected before 1.0.0.

## [0.1.0-alpha.1] - 2026-12-15

**Experimental Alpha — not recommended for production servers.** This is the first prepared public snapshot. It does not claim general legacy-plugin compatibility and has unresolved licensing, name/trademark and verification blockers listed in [RELEASE_BLOCKERS.md](RELEASE_BLOCKERS.md).

### Added

- **vpm-3 mapping data** for target Paper 26.1.2 build 74 with four independent source versions: 1.21.8, 1.21.9, 1.21.10 and 1.21.11. `v1_21_R6` is shared by 1.21.9/1.21.10; the only differing member in that alias (`EntityItemFrame.y()I`) fails closed as `AMBIGUOUS_MAPPING` without source evidence.
- **ViaMapping** CLI (`ViaMapping.jar`) with `versions`, `fetch`, `generate`, `coverage`, `verify`, `diagnose`, `diff`, `update` and `manifest` commands, offline-first cache handling, JSON/Markdown output and exit codes 0/1/2.
- **Resource manager** (`PaperResources`): verified PaperMC Fill API version catalog (20 official versions; absent identifiers recorded), local cache inspection, SHA-256 verification, resumable download with system-curl fallback and isolated Paperclip bootstrap (`eula=false`).
- **Unified mapping model and analysis**: `MappingPack`, `MappingAnalyzer`, missing-symbol categories A–F, evidence/confidence fields, conflict summaries, coverage statistics, candidate reports (diagnostic only) and optional plugin usage accounting.
- **Verification framework**: layered `verify` (data integrity, symbol validation, bytecode/ASM fixture conversion, isolated JVM, real Paper evidence, real plugin function); unavailable/expired evidence is reported as `SKIPPED`, never as `PASS`.
- **Runtime updates**: vpm-3 multi-source resolution with agreement checks, generalized CraftBukkit token hints, typed source bindings (`-Dviaplugin.source.<sha256>=<version>` or per-class), trusted pack metadata and manifest validation, cache identity binding, inherited reflection lookup checks and VarHandle handling from the Stage 3 work.
- **ViaDev integration**: version labels reuse the shared Paper bootstrap cache, inherited-member risk reporting, and `ViaMapping diff/update` delegate to the ViaDev analysis engine.
- **ViaInstaller data interface**: deterministic `via-installer-manifest/v1` with launcher SHA-256, target build, supported source versions/resources, file sizes/SHA-256, conflict summary, install path and rollback notes; `manifest --validate` verifies an installed mapping directory. No ViaInstaller application exists in this repository.
- **Release engineering**: Apache-2.0 code JARs without embedded mappings, separately distributed GPL-3.0-provenance mapping data pack and ZIP, deterministic `SHA256SUMS.txt`, source archives, issue/PR templates, CI workflow draft, installation/rollback instructions and release blockers.

### Compatibility and test summary (Alpha snapshot)

- Unit, bytecode and agent tests: executed locally; see [RELEASE_CHECKLIST.md](RELEASE_CHECKLIST.md) for the exact pass/fail/skip record.
- Real Paper A/B/C comparisons with project test fixtures: PASS (test-plugin recovery only; not a third-party plugin fix).
- Real third-party plugin samples: earlier limited functional probes passed in TA/TB/TC; the **TAB 5.0.7 dual-client header test still fails in TB/TC**, and SkinsRestorer/ViaVersion version gates remain. Full in-game functionality is unverified.
- Target analysis for Paper 26.2 and 26.3: 6,609 and 11,404 differences respectively; **no runtime mapping packs are generated or validated for 26.2/26.3**.
- Strict third-party plugin fixes: **0**. Static mapping coverage: ~84.8% symbol-level (not a compatibility rate). Conflicts: 8,980 keys. Diagnostic candidates: 26,340; unsupported symbols: 4,878.

### Known issues / not included

- Mapping data GPL-3.0 obligations, test-fixture/derived-artifact licensing, third-party sample redistribution and project name/trademark clearance are unresolved release blockers (see [RELEASE_BLOCKERS.md](RELEASE_BLOCKERS.md)).
- Third-party test plugin JARs are not redistributed in the public source/release staging directory.
- 26.2/26.3 are analysis-only targets; older versions (1.20.x/early 1.21) are catalog-only.
- Dynamic reflection, runtime-generated names, full interface dispatch, cross-plugin calls, registry/enum semantic mapping, plugin metadata pre-validation, Folia, and full GUI/gameplay testing are not implemented or not verified.
- Manifest/cache integrity checks are hashes, not digital signatures; a local writer can forge them. The agent is not a security sandbox.
- Hosted GitHub Actions workflow has not yet been executed on GitHub; EULA-requiring real-server tests are intentionally excluded from CI.
