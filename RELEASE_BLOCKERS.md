# Release blockers and open compliance questions — `0.1.0-alpha.1`

Status: **NOT CLEARED FOR PUBLIC DISTRIBUTION / NOT LEGAL ADVICE.**

The staging directory is prepared for review, but the following items must be resolved by the project maintainers and qualified counsel before publishing/pushing a public release. This document does not conclude that any license obligation is satisfied.

## Blockers

| ID | Status | Item | What is unresolved | Exit criteria |
|---|---|---|---|---|
| B1 | **OPEN — BLOCKER** | GPL-3.0 provenance and source-offer obligations for mapping data | The vpm-3 pack is derived from Paper `reobf.tiny` files (and target/API/library class indexes). Code is Apache-2.0, data is distributed separately with GPL-3.0 text and provenance, but the project has not obtained legal review of whether the separated layout satisfies GPL-3.0 corresponding-source/preferred-form, notice, and source-offer duties. Paper server/API/library jars are not redistributed, so the referenced inputs may not be available from the release itself. | Qualified counsel confirms obligations and required source/offer materials; maintainers implement any required source archive/offer and notices. |
| B2 | **OPEN — BLOCKER** | Project name, trademark and namespace clearance | Quick public checks on 2026-12-15 found no exact GitHub repository/user/org, npm package or PyPI package named `ViaPlugin`, but similar names exist (`ViaPlugins`, `ViaPluginUpdater`, and the ViaVersion ecosystem's ViaVersion/ViaBackwards/ViaRewind/ViaFabric/ViaProxy/VIAaaS/ViaForge/ViaFabricPlus names). "Via" naming may be associated with ViaVersion; Minecraft, Paper, Spigot, Bukkit and related marks belong to their owners. No formal trademark/name search was performed and no permission was obtained. | Maintainer/counsel performs a proper name and trademark clearance (including domain/package/GitHub org checks), decides on renaming or permission, and adds accurate non-affiliation wording. |
| B3 | **OPEN — BLOCKER** | Third-party dependency notices and license texts | ASM 9.9.1 BSD-3-Clause text is included (`LICENSES/ASM-BSD-3-Clause.txt`). Gson 2.13.2 and SnakeYAML 2.2 are Apache-2.0; the project Apache-2.0 license text and notices are included, but upstream NOTICE/copyright wording could not be re-fetched in this environment and must be checked. Paper API/server and Paper/Spigot mapping provenance terms, Gradle Wrapper/plugin, and test-only JUnit EPL-2.0 obligations need review of what is actually distributed. | Counsel/build owner verifies every third-party notice and license text for the exact shipped artifacts, including shaded ASM/Gson/SnakeYAML and test-only dependencies. |
| B4 | **OPEN — BLOCKER** | Project-built test fixture JARs built using `reobf.tiny` | `test-fixtures/plugins-built/*.jar` and project probe JARs are included in the public source staging to make local/CI tests reproducible. They are built from Apache-2.0 project test sources, but they were compiled against Paper jars and reobfuscated with GPL-3.0-provenance `reobf.tiny`. Whether these binary test artifacts may remain in the public source repository or should be removed/relicensed is unresolved. | Counsel/maintainer decides: confirm redistribution treatment and notices, or remove them from public history/source archive and adjust tests/CI accordingly. |
| B5 | **OPEN — CONDITIONAL BLOCKER** | Third-party test plugin JAR redistribution | The 10 sample JARs under `test-fixtures/plugins-thirdparty/` are **excluded** from the public staging directory. Some upstream license metadata is incomplete/`Unspecified` (e.g., WorldEdit in the local manifest), and redistribution permission has not been confirmed for all samples. Current staging does not distribute them; including them later requires per-plugin license confirmation and notices. | Keep JARs uncommitted; or document confirmed licenses/redistribution permissions for every included JAR and add required notices. Do not rely on the local manifest as license clearance. |
| B6 | **OPEN — PUBLICATION GATE** | GitHub Actions has not run on GitHub-hosted runners | `.github/workflows/ci.yml` was prepared and checked against the repository, but this environment has no GitHub push and the workflow has not yet executed on GitHub Actions. A green local clean-copy build does not prove hosted CI. | Maintainer pushes to a private/test GitHub repository (or runs workflow in an authorized environment), confirms all jobs pass, then records the run URL. |
| B7 | **OPEN — PUBLICATION GATE** | Official release repository metadata | No GitHub repository/remote, maintainer contact identity, security reporting channel, release tag, license classification or release page exists yet for this staging snapshot. The project name may need to change per B2. | Maintainer creates/approves official repository metadata, enables private vulnerability reporting, tags `v0.1.0-alpha.1`, and publishes only after B1–B4 and B6 are closed. |

## Non-blocking limitations (must remain documented, not silently fixed by claims)

- Strict third-party plugin fixes = 0; test-fixture recovery, static coverage and limited probes are not full compatibility.
- TAB 5.0.7 dual-client header test fails in TB/TC; SkinsRestorer/ViaVersion version gates remain; full in-game functionality is unverified.
- 26.2/26.3 are target-analysis-only; no runtime packs; older versions are catalog-only.
- No ViaInstaller project exists; only manifest/validation interfaces and CLI.
- Manifest/cache digests are not signatures; the agent is not a sandbox.
- Performance results are a short initial snapshot, not production overhead/TPS claims.
- Real-server tests require operator-provided Paper resources and EULA acceptance; CI intentionally omits them.

## Evidence of preparation

- Privacy/path scrub and excluded-file evidence: see `RELEASE_CHECKLIST.md`.
- Actual pass/fail/skip test records: see `RELEASE_CHECKLIST.md` and `docs/TESTING.md`.
- License texts in the staging tree: `LICENSE`, `LICENSES/Apache-2.0.txt`, `LICENSES/ASM-BSD-3-Clause.txt`, `LICENSES/GPL-3.0.txt` (mapping data), and `THIRD_PARTY_NOTICES.md`.
- Name/trademark checks are non-exhaustive quick API/registry checks, not legal clearance.
