# Contributing to ViaPlugin

Thanks for helping with ViaPlugin. The project is a **pre-release Alpha**; correctness, honest evidence and license hygiene matter more than adding broad compatibility claims. Please read [README.md](README.md), [COMPATIBILITY.md](COMPATIBILITY.md), [docs/TESTING.md](docs/TESTING.md), [docs/REFLECTION.md](docs/REFLECTION.md) and [RELEASE_BLOCKERS.md](RELEASE_BLOCKERS.md) before contributing.

## Ground rules

1. **No fabricated results or compatibility claims.** Report only what was executed: distinguish static mapping coverage, test-fixture recovery, third-party probe results and verified functionality. Use `SKIPPED`/`UNTESTED` when something was not run; `SKIPPED` is not a pass.
2. **Do not modify original plugin JARs.** Runtime transformation is in memory; offline tools write only independent outputs; caches belong under `plugins/ViaPlugin/cache` or `.cache/`. Do not bypass security/authorization checks, grant permissions automatically, or spoof server versions/registries.
3. **Fail closed.** Unknown or unverified mappings must keep the original class/bytes and report issues; never emit empty implementations, fake return values or swallowed exceptions.
4. **Respect the EULA.** The test harness never creates or edits `eula.txt`. Real server tests require the operator to accept the Minecraft EULA in their own isolated test directory. Do not enable real-server tests in CI or automate EULA acceptance.
5. **License and data boundary.** Project code is Apache-2.0; vpm-3 mapping data is GPL-3.0-provenance and must remain separately licensed/documented. Do not mix mapping data into the Apache-2.0 code JARs. Do not add third-party plugin JARs, Paper server jars, or sample binaries unless their license explicitly allows redistribution and the notice/attribution requirements are met. When in doubt, leave them out and describe how to obtain them locally.
6. **No private data in commits/issues.** Remove workstation paths, usernames, account identifiers, tokens, private server addresses, logs/worlds and personal data. Use placeholders such as `<path-to-jdk-25>`/`<plugin.jar>` in docs and tests.
7. **No remote-side effects.** Do not push, publish releases, or open remote repositories as part of a contribution unless the maintainer explicitly asks.

## Building and testing

Environment: JDK 25 and the bundled Gradle Wrapper (Gradle 9.9.4). First build resolves Maven dependencies (ASM 9.9.1, Gson 2.13.2, SnakeYAML 2.2, JUnit 5.14.5 for tests). Paper server jars and real-server test directories are not needed for default tests.

```bash
./gradlew --no-daemon --console=plain clean build test
./gradlew --no-daemon --console=plain verifyBytecode agentTest benchmark
./gradlew --no-daemon --console=plain release
```

Optional real-server tiers (require operator-provided Paper resources and isolated directories with operator-accepted `eula.txt`):

```bash
./gradlew --no-daemon --console=plain integrationTest -PviaGroup=ALL
./gradlew --no-daemon --console=plain thirdPartyTest -PtpGroup=TA|TB|TC
./gradlew --no-daemon --console=plain e2eTest
```

- `thirdPartyTest` requires locally supplied third-party sample JARs under `test-fixtures/plugins-thirdparty/`; these are **not redistributed** (see that directory's README). Do not commit them.
- `e2eTest` additionally needs Node.js (`VIAPLUGIN_NODE` or `node` on `PATH`) and locally installed mineflayer under `.cache/tools/vitaminmcp/node_modules/`.
- Mapping regeneration/full fixture rebuilds need cached Paper bootstrap resources under `.cache/paper-bootstrap-<version>/`; use `ViaMapping fetch --version <v>` only when you intend to download resources, and keep `eula=false`. Never commit `.cache/`, `build/`, `test-fixtures/servers/` or generated reports containing local paths.

When changing behavior, add or update tests and document actual results in `docs/TESTING.md`/release notes. For data-format or trusted-hash changes, update provenance, expected digests and validation; never edit metadata alone to make a mismatched pack load.

## Pull request expectations

- Keep changes focused; explain the problem, evidence, test commands and exact observed results (including skipped/failed checks).
- State whether a result is static/bytecode, test-fixture recovery, third-party probe or verified functional behavior. Do not describe one as another.
- Avoid new dependencies unless necessary; verify licenses, add notices/license texts, and cache/update build reproducibility notes.
- Keep code JARs free of mapping data; verify `gradlew release` and `ViaMapping manifest --validate` if you touch packaging.
- Use the PR template checklist. Maintainers may request a clean public-history check (no personal paths, secrets, caches, worlds, private logs, or unlicensed third-party JARs).

## Reporting issues and security

Use the GitHub issue templates for bugs/features. Do not paste secrets, tokens, private server addresses or full third-party plugin JARs. For security issues, follow [SECURITY.md](SECURITY.md) instead of opening a public issue with exploit details. License/trademark concerns can be reported privately to maintainers and will be tracked against [RELEASE_BLOCKERS.md](RELEASE_BLOCKERS.md).
