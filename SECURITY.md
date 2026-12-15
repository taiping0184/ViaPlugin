# Security Policy

ViaPlugin is a **pre-release Alpha** and is not recommended for production servers. It is a high-privilege JVM agent/plugin that rewrites plugin bytecode in memory; it is **not a malicious-plugin sandbox** and must not be used as a security boundary.

## Supported versions

| Version | Supported for security fixes |
|---|---|
| `0.1.0-alpha.1` | Best-effort during Alpha only |
| Earlier/unreleased development builds | No |

Only the exact target runtime (Paper 26.1.2 build 74, Java 25) and the published Alpha artifact are in scope. There is no production support commitment.

## Security model and known limitations

- The agent requires JVM startup access (`-javaagent`) and runs with the same privileges as the server. Only install plugins you already trust.
- Mapping data, cache entries, installer manifests and `SHA256SUMS.txt` use hashes for integrity/version mismatch detection. **They are not digitally signed.** Anyone with local write access can alter caches/reports/metadata or forge a manifest together with its hashes. Obtain releases from the official project release page and verify checksums out-of-band.
- Trusted metadata/file digests and cache keys detect accidental mismatch or tampering in the local files; they do not establish authorship or legal authority.
- The transformer only handles classes from Paper plugin classloaders whose code source is under `plugins/`; it does not scan the JDK/Paper classes and does not use retransform or continuous server-wide scanning. Transformation remains fail-closed for unsupported/ambiguous symbols, but an agent failure returns original bytes and logs an issue; cross-class atomicity is not guaranteed.
- Reflection rewriting covers only statically evidenced constant names/descriptors and limited MethodHandles cases; dynamic names and unsupported forms are rejected. It does not disable Java access checks or grant permissions.
- Remote code execution, downloading executable third-party artifacts, version spoofing, registry substitution and cross-plugin call rewriting are not implemented. Patch files are local declarative JSON only.
- Third-party plugin sample JARs are not part of the public repository/release and have not been security-reviewed by this project.

## Reporting a vulnerability

When the repository is published, please use GitHub's **private vulnerability reporting / Security Advisories** feature: open the repository's Security tab and choose "Report a vulnerability". Do not open a public issue containing exploit details, secrets, tokens, personal data or full server logs. If private reporting is unavailable, contact the repository maintainers through the public GitHub profile listed on the repository page once one exists; no private email address is published by this Alpha snapshot.

Include: affected version/commit, environment (OS, Java 25, Paper build), reproduction steps or proof of concept, impact, and whether the issue requires local write access, a malicious plugin, or special server configuration. Redact player names/IPs/account identifiers and do not include third-party plugin binaries.

We will acknowledge reports on a best-effort basis during Alpha. There is no bug bounty or response-time SLA. License/trademark concerns are not security vulnerabilities but can be reported privately to maintainers and will be tracked against [RELEASE_BLOCKERS.md](RELEASE_BLOCKERS.md).
