# Third-party test plugin samples (NOT redistributed)

This directory in the public repository intentionally contains **no third-party plugin JARs**. The local development workspace used ten real open-source plugin JARs for static scans and isolated-server probes, but redistribution permission and complete license metadata were not confirmed for all of them (the local manifest recorded some licenses as `Unspecified`). They are therefore excluded from the public source repository and public release staging directory.

`manifest.json` is retained as a provenance record of the samples used in local development (names, versions, upstream URLs, hashes and recorded license values). It is **not** a license clearance and does not grant any redistribution right.

To run the optional local tests that need these samples:

1. Obtain each plugin JAR from its official upstream source under terms that permit your use.
2. Verify its license and provenance yourself; do not commit the JARs or include them in a release.
3. Place your locally obtained files in this directory and run the relevant Gradle task (for example `thirdPartyTest -PtpGroup=TA|TB|TC` or `compatibilityTest`) in an isolated test environment.

Without these JARs, `compatibilityTest` reports `SKIPPED` and `thirdPartyTest` is not runnable; mapping analysis still works and `ViaMappingAnalysisTest` uses a generated synthetic JAR rather than third-party binaries. See [RELEASE_BLOCKERS.md](../../RELEASE_BLOCKERS.md) B5.
