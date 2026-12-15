## Summary

<!-- What problem does this change solve? Keep it focused. -->

## Type of change

- [ ] Bug fix
- [ ] Mapping data / mapping infrastructure change
- [ ] Runtime / agent / reflection change
- [ ] ViaDev / ViaMapping tooling
- [ ] Build / release / documentation
- [ ] Test fixture or CI change

## Evidence and tests

List the commands actually run and exact results (PASS / FAIL / SKIPPED). Do not describe one category as another:

- Static mapping coverage (specify counts/definitions; not a plugin compatibility rate):
- Test-fixture recovery (A/B/C or synthetic tests):
- Real third-party plugin probe / limited functional result (strict fixes remain 0 unless proven):
- Unverified or skipped scope:

```text
<commands and observed results>
```

## Compatibility / mapping checks

- [ ] New or changed mappings are generated reproducibly from real cached inputs and documented with provenance/SHA-256; no guessed mappings or runtime candidate insertion.
- [ ] Unsupported/ambiguous symbols remain fail-closed; no fake implementations, version spoofing, registry substitution or access-check bypass.
- [ ] Trusted pack metadata/digests and cache identity updated if mapping data/format/semantics changed.
- [ ] Reflection changes only cover statically evidenced forms and are documented in `docs/REFLECTION.md`.

## Release hygiene

- [ ] No personal paths, usernames, account identifiers, tokens, private server addresses, private logs, caches, worlds or unrelated build outputs.
- [ ] No Paper server jars and no third-party plugin JARs added without confirmed redistribution license and notices.
- [ ] Apache-2.0 code and GPL-3.0-provenance mapping data boundary preserved; required license/notice texts updated.
- [ ] Documentation/CHANGELOG/release blockers updated honestly; Alpha limitations not hidden.
- [ ] EULA is never auto-accepted by code, tests or CI; real-server tests require operator-supplied `eula.txt`.
- [ ] If behavior/claim changed, `COMPATIBILITY.md`, `docs/TESTING.md` and/or `RELEASE_BLOCKERS.md` updated.

## Notes for reviewers

<!-- Risks, follow-ups, blockers or questions. Do not claim legal clearance. -->
