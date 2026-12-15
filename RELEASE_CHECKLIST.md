# Public Alpha Release Checklist — `0.1.0-alpha.1` (2026-12-15)

This is the preparation/verification record for the public staging directory. **It is not a legal clearance and not a GitHub publication.** Source development commit base: `ef8fec4` (dev repo); the public staging repository is a fresh single-commit Git repository with generic author identity and no remotes/history from development.

## 1. Staging layout

- `repository/` — sanitized public source snapshot (fresh Git history, one commit, generic placeholder author `ViaPlugin Contributors <noreply@example.invalid>`; no remote).
- `artifacts/` — code JARs, vpm-3 mapping data + ZIP, installer manifest, source archives, licenses/notices, docs and `SHA256SUMS.txt`.
- `RELEASE_NOTES.md`, `RELEASE_BLOCKERS.md`, `RELEASE_CHECKLIST.md`, `SHA256SUMS.txt` at staging root.

## 2. Privacy / personal-information scrub

| Check | Result |
|---|---|
| Development-tracked text files scanned for workstation paths (`ofgt9`, `deepseek-harness`, `default-workspace`, `C:\Users`, `AppData`, `Documents`) | Initial hits in `AGENTS.md`, `docs/TESTING.md`, `docs/VIAMAPPING.md`, `scripts/build-test-plugins.ps1`, `E2eTestMain.java`, `test-fixtures/compatibility-report.json`, `test-fixtures/plugins-built/manifest.json` were replaced with portable/relative placeholders; final scan of public source/release finds **0 hits**. |
| Emails/account IDs/tokens/private keys scan (tracked text) | No matches for email/token/private-key patterns; no credentials or account names found. |
| Binary/JAR scan for workstation path substrings | No matches in shipped/project JARs or public source; release directory scan **0 hits**. |
| Invented personal URL in `plugin.yml` | Removed (`website: https://github.com/ViaPlugin/ViaPlugin` was not a real repository). |
| Internal handoff documents | `AGENTS.md`, `PROJECT_STATE.md`, `TASKS.md` are **excluded** from the public source tree (kept only in the development workspace). |
| Third-party plugin test JARs | **Excluded** from public source/release: 10 JARs under `test-fixtures/plugins-thirdparty/` (some licenses unverified/`Unspecified`); only `README.md` and provenance `manifest.json` remain. |
| Unrelated build/cache/test data | **Excluded**: `.cache/`, `build/`, `.gradle/`, test worlds/servers (`test-fixtures/servers/`), logs, local reports (`test-fixtures/compatibility-report.json` excluded), DSH/harness config, old Git history. |
| Git history | Public staging uses a new `git init` with one commit; old development history (including old paths/manifests/third-party JARs) is not present; no remotes configured. |

## 3. License and provenance checks

- Apache-2.0 code: `LICENSE`, `LICENSES/Apache-2.0.txt`; code JARs `ViaPlugin.jar`, `ViaDev.jar`, `ViaMapping.jar` contain no `mappings/**` (verified by JAR listing).
- Mapping data: vpm-3 pack and separate ZIP carry GPL-3.0 text and provenance; `metadata.json` vpm-3/format 3, target 26.1.2 build 74, four sources. Paper server/API/library jars are not redistributed.
- Third-party runtime components: ASM 9.9.1 BSD-3-Clause text included; Gson 2.13.2 / SnakeYAML 2.2 Apache-2.0 notices; JUnit EPL-2.0 test-only (not bundled); Gradle Wrapper included. Upstream NOTICE/copyright wording and Paper API terms still require review.
- Third-party sample JARs excluded; project-built fixture JARs remain in the public source for test reproducibility and are flagged for legal review.
- **Open blockers:** B1 GPL data obligations, B2 name/trademark, B3 license notices, B4 derived fixture artifacts, B5 third-party redistribution (conditional), B6 hosted CI, B7 repository metadata — see [RELEASE_BLOCKERS.md](RELEASE_BLOCKERS.md). **No legal compliance is claimed.**

## 4. Name / trademark quick checks (2026-12-15)

- GitHub API repository search for `ViaPlugin in:name`, `in:description`, `in:readme` and user/org `viaplugin`: no exact `ViaPlugin` repository/org/user found; similar hits: `Viaplugins`, `ViaPlugins` (browser extension plugins), `ViaPluginUpdater`, `ViaPluginsAutoUpdater`. ViaVersion org contains `Via*` projects (ViaVersion, ViaBackwards, ViaRewind, ViaProxy, etc.).
- npm registry `viaplugin`: HTTP 404; PyPI `viaplugin`: HTTP 404.
- These are quick, non-exhaustive checks; no trademark search/clearance was performed. Minecraft/Paper/Spigot/Bukkit/Via* marks require maintainer/counsel review (**B2**). The READMEs contain non-affiliation disclaimers.

## 5. Actual test results (PASS / FAIL / SKIPPED)

### 5.1 Clean public staging repository (`repository/`)

Command: `./gradlew.bat --offline --no-daemon --console=plain clean build test verifyBytecode agentTest benchmark release` (JDK 25.0.5, Gradle 9.9.4, local dependency cache).

| Tier | Result | Actual counts |
|---|---|---|
| `test` | **PASS** | 13 XML suites / 88 tests, 0 failures, 0 errors, 0 skipped (includes transformed-cache version test and generated-JAR mapping analysis test; no third-party JAR dependency) |
| `verifyBytecode` | **PASS** | 3 XML suites / 13 tests, 0 failures |
| `agentTest` | **PASS** | 1 isolated-JVM agent test, 0 failures |
| `benchmark` | **PASS** | micro-benchmark completed (not gameplay MSPT/TPS) |
| `build` / `release` | **PASS** | code JARs + separate vpm-3 mapping data/ZIP + manifest + licenses/docs + `SHA256SUMS.txt` |
| `ViaMapping manifest --validate` | **PASS** | `valid: true`, `plugins/ViaPlugin/mappings`, target 26.1.2 |
| Release `SHA256SUMS.txt` | **PASS** | 35 entries (33 released files + 2 source archives, excluding the checksum file itself), 0 mismatches; top-level `SHA256SUMS.txt` covers all 35 artifact files plus 3 top-level release docs (38 entries) |
| `compatibilityTest` | **SKIPPED in clean repo** | Not run after removing third-party sample JARs; dev workspace run is `PARTIAL` (static only) |
| `integrationTest` / `thirdPartyTest` / `e2eTest` | **SKIPPED in clean repo** | Require Paper resources, isolated EULA-authorized directories, locally supplied third-party JARs and/or Node/mineflayer; not shipped |
| Real Paper A/B/C, third-party TA/TB/TC, E2E | **Executed in dev environment only** | See 5.2; not reproducible from public staging alone |
| GitHub Actions hosted run | **SKIPPED / NOT RUN** | Workflow prepared; B6 blocker. YAML syntax parsed successfully for ci.yml and issue templates. |

### 5.2 Development environment real-server regression (isolated, authorized dirs; logs not shipped)

| Tier | Actual result |
|---|---|
| `integrationTest -PviaGroup=ALL` | **PASS** (B/C/A; 51.6s); C restores project fixture probes including 1.21.8/9/10/11 NMS; B fails legacy fixtures as expected |
| `thirdPartyTest -PtpGroup=TA` | **COMPLETED**, 12/12 functional checks PASS, 2 probes OK (41.2s) |
| `thirdPartyTest -PtpGroup=TB` | **COMPLETED**, 12/12 functional checks PASS, 2 probes OK (39.5s); known version-gate/TAB limitations recorded |
| `thirdPartyTest -PtpGroup=TC` | **COMPLETED**, 12/12 functional checks PASS, 2 probes OK (67.0s); known limitations recorded |
| `e2eTest` | **PASS 15/15** (38.5s) with locally supplied Node/mineflayer |
| `scripts/tab-pair.ps1 -Group TC` | **FAIL (exit 1)** (56.4s): TAB 5.0.7 dual-client header packet not observed — known issue; strict third-party fixes remain 0 |
| `compatibilityTest` (dev workspace, 10 local samples) | **PARTIAL** (static scan/remap only; UNSUPPORTED classes; not a runtime result) |
| `gradlew --offline test verifyBytecode agentTest benchmark compatibilityTest release` (dev) | **BUILD SUCCESSFUL**; test/verify/agent/benchmark PASS, compatibility PARTIAL |

Known limitations remain: TAB 5.0.7 header test failure; SkinsRestorer 15.11.1/ViaVersion 5.7.2 version gates; Skript/Vault hook; full gameplay functionality unverified; 26.2/26.3 analysis-only; older versions catalog-only; no digital signatures or viaInstaller app.

## 6. Artifact integrity and content checks

- `artifacts/ViaPlugin.jar` has 0 `mappings/**` entries and reports `Implementation-Version: 0.1.0-alpha.1`; `plugin.yml` inside the JAR has `version: '0.1.0-alpha.1'`; `ViaDev.jar`/`ViaMapping.jar` build metadata reports the same project version.
- `artifacts/mapping-data/`: vpm-3 target 26.1.2, sources 1.21.8/1.21.9/1.21.10/1.21.11, `conflicts.json` 8,980 entries, GPL text; manifest `files` lists all 9 data files.
- Source archives (`ViaPlugin-0.1.0-alpha.1-source.tar.gz`/`.zip`) are generated from the public repository HEAD; verified to contain no third-party plugin JARs, no `.cache/`, no `build/`, no worlds/logs, no private paths (ZIP entry scan: 345 entries, 0 forbidden; TAR.GZ checked with the same exclusion pattern).
- `artifacts/SHA256SUMS.txt` covers all artifacts including source archives; top-level `SHA256SUMS.txt` covers artifacts + release docs. Actual hashes are recorded there (do not trust copied hashes out of band).
- CI workflow: YAML parsed; permissions read-only; no EULA acceptance/real server tests; uses JDK 25 + Gradle wrapper; not executed on GitHub.

## 7. Remaining pre-publish actions

1. Resolve **B1–B4** with maintainers/counsel; decide whether project-built fixture JARs remain in public history (**B4**) and whether the project name can be used (**B2**).
2. Confirm third-party sample JARs stay excluded (**B5**) or obtain per-plugin license clearance before including any.
3. Run the prepared workflow on an authorized GitHub repository and record the run URL (**B6**); create official repository metadata, security reporting channel and tag (**B7**); push/publish only with explicit maintainer authorization.
4. Re-check release notes/blockers after any renaming or artifact changes; never describe the separated layout as completed legal compliance.
