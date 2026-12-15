import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import java.security.MessageDigest

plugins {
    java
    id("com.gradleup.shadow") version "9.6.1"
}

group = "viaplugin"
version = providers.gradleProperty("viapluginVersion").get()

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    // Compile-only against the exact Paper 26.1.2 build this project targets. Paper provides
    // the API and its transitive libraries at runtime; they are never bundled in ViaPlugin.jar.
    compileOnly("io.papermc.paper:paper-api:26.1.2.build.74-stable")

    // Versions are pinned to the exact jars shipped by Paper 26.1.2 (libraries dir).
    implementation("org.ow2.asm:asm:9.9.1")
    implementation("org.ow2.asm:asm-commons:9.9.1")
    implementation("org.ow2.asm:asm-tree:9.9.1")
    implementation("org.ow2.asm:asm-util:9.9.1")
    implementation("com.google.code.gson:gson:2.13.2")
    implementation("org.yaml:snakeyaml:2.2")

    testImplementation(platform("org.junit:junit-bom:5.14.5"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = 25
    options.compilerArgs.addAll(listOf("-Xlint:deprecation", "-Xlint:unchecked"))
}

tasks.processResources {
    filesMatching("plugin.yml") {
        expand("version" to project.version)
    }
}

tasks.shadowJar {
    archiveBaseName = "ViaPlugin"
    archiveVersion = project.version.toString()
    archiveClassifier = ""
    mergeServiceFiles()
    manifest {
        attributes(
            "Premain-Class" to "viaplugin.agent.ViaAgent",
            "Agent-Class" to "viaplugin.agent.ViaAgent",
            "Can-Redefine-Classes" to "true",
            "Can-Retransform-Classes" to "true",
            "Main-Class" to "viaplugin.cli.ViaCli",
            "Implementation-Title" to "ViaPlugin",
            "Implementation-Version" to project.version.toString(),
            "Implementation-Vendor" to "ViaPlugin"
        )
    }
    relocate("org.objectweb.asm", "viaplugin.lib.asm")
    relocate("com.google.gson", "viaplugin.lib.gson")
    relocate("org.yaml.snakeyaml", "viaplugin.lib.yaml")
}

val stablePlugin by tasks.registering {
    dependsOn(tasks.shadowJar)
    doLast {
        // Stable artifact name for installation and scripts.
        val src = tasks.shadowJar.get().archiveFile.get().asFile
        val dst = layout.buildDirectory.file("libs/ViaPlugin.jar").get().asFile
        src.copyTo(dst, overwrite = true)
    }
}

tasks.shadowJar { finalizedBy(stablePlugin) }
tasks.build { dependsOn(stablePlugin, viaDevJar, "viaMappingJar") }

val viaDev by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "ViaDev developer migration assistant: diff two Paper versions and analyze plugin JAR/source inputs (offline, no hardcoded target version)."
    mainClass = "viaplugin.viadev.ViaDevCli"
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = layout.projectDirectory.asFile
    val from = providers.gradleProperty("viadevFrom").orElse(".cache/paper-bootstrap-26.1.2")
    val to = providers.gradleProperty("viadevTo").orElse(".cache/paper-bootstrap-26.3")
    args("--from", from.get(), "--to", to.get())
    providers.gradleProperty("viadevFromApi").orNull?.let { args("--from-api", it) }
    providers.gradleProperty("viadevToApi").orNull?.let { args("--to-api", it) }
    providers.gradleProperty("viadevFormat").orNull?.let { args("--format", it) }
    providers.gradleProperty("viadevOut").orNull?.let { args("--output", it) }
    providers.gradleProperty("viadevBaseName").orNull?.let { args("--base-name", it) }
    providers.gradleProperty("viadevJar").orNull?.let { value ->
        for (item in value.split(",")) {
            if (item.isNotBlank()) args("--jar", item.trim())
        }
    }
    providers.gradleProperty("viadevSource").orNull?.let { value ->
        for (item in value.split(",")) {
            if (item.isNotBlank()) args("--source", item.trim())
        }
    }
    dependsOn(tasks.classes)
}

val viaDevJar by tasks.registering(Jar::class) {
    group = "distribution"
    description = "Standalone ViaDev CLI jar (includes runtime dependencies; Apache-2.0 code)."
    archiveBaseName = "ViaDev"
    archiveVersion = ""
    archiveClassifier = ""
    destinationDirectory = layout.buildDirectory.dir("libs")
    manifest {
        attributes(
            "Main-Class" to "viaplugin.viadev.ViaDevCli",
            "Implementation-Title" to "ViaDev",
            "Implementation-Version" to project.version.toString()
        )
    }
    from(sourceSets["main"].output) { exclude("mappings/**") }
    from({ configurations.runtimeClasspath.get().map { if (it.isDirectory) it else zipTree(it) } })
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

val viaMappingJar by tasks.registering(Jar::class) {
    group = "distribution"
    description = "Standalone ViaMapping CLI jar (Apache-2.0 code; mapping data packs are separate)."
    archiveBaseName = "ViaMapping"
    archiveVersion = ""
    archiveClassifier = ""
    destinationDirectory = layout.buildDirectory.dir("libs")
    manifest {
        attributes(
            "Main-Class" to "viaplugin.viamapping.ViaMappingCli",
            "Implementation-Title" to "ViaMapping",
            "Implementation-Version" to project.version.toString()
        )
    }
    from(sourceSets["main"].output) { exclude("mappings/**") }
    from({ configurations.runtimeClasspath.get().map { if (it.isDirectory) it else zipTree(it) } })
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

val viaMappingManifest by tasks.registering(JavaExec::class) {
    group = "distribution"
    description = "Generate the deterministic ViaInstaller manifest for the embedded vpm-3 mapping pack."
    dependsOn(tasks.classes)
    mainClass = "viaplugin.viamapping.ViaMappingCli"
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = layout.projectDirectory.asFile
    args("manifest", "--pack", "src/main/resources/mappings",
        "--output", layout.buildDirectory.file("viamapping/installer-manifest-26.1.2.json").get().asFile.absolutePath)
}

val viaMapping by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "ViaMapping CLI (pass -PviaMappingArgs=\"coverage --from 1.21.11 --to 26.1.2\")."
    mainClass = "viaplugin.viamapping.ViaMappingCli"
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = layout.projectDirectory.asFile
    providers.gradleProperty("viaMappingArgs").orNull?.let { value ->
        for (item in value.split(" ")) {
            if (item.isNotBlank()) args(item)
        }
    }
    dependsOn(tasks.classes)
}

val releaseJar by tasks.registering(Jar::class) {
    group = "distribution"
    description = "Compliant release build: Apache-2.0 code JAR without embedded GPL-3.0 mapping data."
    dependsOn(tasks.shadowJar, tasks.jar)
    archiveBaseName = "ViaPlugin"
    archiveVersion = ""
    archiveClassifier = ""
    destinationDirectory = layout.buildDirectory.dir("release")
    from(zipTree(tasks.shadowJar.get().archiveFile)) {
        exclude("mappings/**")
        exclude("META-INF/MANIFEST.MF")
    }
    manifest {
        attributes(
            "Premain-Class" to "viaplugin.agent.ViaAgent",
            "Agent-Class" to "viaplugin.agent.ViaAgent",
            "Can-Redefine-Classes" to "true",
            "Can-Retransform-Classes" to "true",
            "Main-Class" to "viaplugin.cli.ViaCli",
            "Implementation-Title" to "ViaPlugin",
            "Implementation-Version" to project.version.toString(),
            "Implementation-Vendor" to "ViaPlugin"
        )
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

val release by tasks.registering {
    group = "distribution"
    description = "Assemble build/release: Apache-2.0 code JAR, ViaDev CLI, and separately licensed GPL-3.0 mapping data pack."
    dependsOn(stablePlugin, releaseJar, viaDevJar, "viaMappingJar", "releaseMappingZip", viaMappingManifest)
    doLast {
        val out = layout.buildDirectory.dir("release").get().asFile
        out.mkdirs()
        val mappingOut = File(out, "mapping-data")
        project.copy {
            from("src/main/resources/mappings")
            into(mappingOut)
            exclude("README.md")
        }
        project.copy {
            from("LICENSES/GPL-3.0.txt")
            into(mappingOut)
        }
        project.copy {
            from("THIRD_PARTY_NOTICES.md", "docs/MAPPING_PROVENANCE.md", "docs/VIAMAPPING.md",
                "docs/STAGE3.md", "docs/REFLECTION.md", "docs/TESTING.md", "COMPATIBILITY.md",
                "ARCHITECTURE.md", "CHANGELOG.md", "CONTRIBUTING.md", "SECURITY.md", "RELEASE_BLOCKERS.md",
                "RELEASE_NOTES.md", "RELEASE_CHECKLIST.md", "LICENSE")
            into(out)
        }
        project.copy {
            from("LICENSES")
            into(File(out, "LICENSES"))
        }
        project.copy {
            from("docs/RELEASE.md")
            into(out)
            rename { "README.md" }
        }
        project.copy {
            from(layout.buildDirectory.file("libs/ViaDev.jar"))
            into(out)
        }
        project.copy {
            from(layout.buildDirectory.file("libs/ViaMapping.jar"))
            into(out)
        }
        project.copy {
            from(layout.buildDirectory.file("viamapping/installer-manifest-26.1.2.json"))
            into(out)
        }
        // Deterministic checksum file for the assembled release (excludes itself and local evidence/).
        fun sha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            val hex = "0123456789abcdef"
            return md.digest().joinToString("") { b: Byte ->
                val v = b.toInt() and 0xff
                "" + hex[v ushr 4] + hex[v and 0x0f]
            }
        }
        val lines = out.walkTopDown()
            .filter { it.isFile }
            .filter { it.name != "SHA256SUMS.txt" }
            .filter { !it.relativeTo(out).invariantSeparatorsPath.startsWith("evidence/") }
            .map { f ->
                val rel = f.relativeTo(out).invariantSeparatorsPath
                sha256(f) + "  " + rel
            }
            .sorted()
            .toList()
        File(out, "SHA256SUMS.txt").writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8)
    }
}

val releaseMappingZip by tasks.registering(Zip::class) {
    group = "distribution"
    description = "Separate GPL-3.0 mapping data pack for the compliant release layout."
    dependsOn(releaseJar, viaDevJar)
    archiveBaseName = "ViaPlugin-mapping-data-${project.version}-gpl3"
    archiveVersion = ""
    destinationDirectory = layout.buildDirectory.dir("release")
    from("src/main/resources/mappings") {
        exclude("README.md")
        into("mapping-data")
    }
    from("LICENSES/GPL-3.0.txt") {
        into("licenses")
    }
    from("THIRD_PARTY_NOTICES.md", "RELEASE_BLOCKERS.md", "LICENSE")
    from("docs/MAPPING_PROVENANCE.md")
    from("docs/VIAMAPPING.md", "docs/STAGE3.md")
    from("docs/RELEASE.md") {
        rename { "README.md" }
    }
}

val fastTest by tasks.registering(Test::class) {
    group = "verification"
    description = "Fast unit tests (no Minecraft, no agent child JVM)."
    useJUnitPlatform {
        excludeTags("agent", "bytecode", "integration", "compatibility", "benchmark")
    }
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    shouldRunAfter(tasks.test)
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = TestExceptionFormat.FULL
        showStandardStreams = false
    }
}

tasks.test {
    group = "verification"
    description = "Default quick unit tests (same scope as fastTest)."
    useJUnitPlatform {
        excludeTags("agent", "bytecode", "integration", "compatibility", "benchmark")
    }
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = TestExceptionFormat.FULL
    }
}

// vpm-3 loads four source mappings plus the target index; give all test executors enough heap.
tasks.withType<Test>().configureEach {
    maxHeapSize = "1536m"
}

// Build the reflection-only probe from source. No NMS compile dependency or reobfuscation.
val compileMemberProbe by tasks.registering(JavaCompile::class) {
    source("test-plugins/legacy-members/src/main/java")
    classpath = sourceSets["main"].compileClasspath
    destinationDirectory.set(layout.buildDirectory.dir("classes/memberProbe"))
}
val memberProbe by tasks.registering(Jar::class) {
    archiveFileName.set("legacy-members.jar")
    destinationDirectory.set(layout.buildDirectory.dir("fixtures"))
    from(compileMemberProbe.flatMap { it.destinationDirectory })
    from("test-plugins/legacy-members/src/main/resources")
}

val verifyBytecode by tasks.registering(Test::class) {
    dependsOn(memberProbe)
    group = "verification"
    description = "Level 1: ASM/CheckClassAdapter static & bytecode verification."
    useJUnitPlatform {
        includeTags("bytecode")
    }
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = TestExceptionFormat.FULL
    }
}

val agentTest by tasks.registering(Test::class) {
    group = "verification"
    description = "Level 2: isolated JVM javaagent tests (no Minecraft server)."
    useJUnitPlatform {
        includeTags("agent")
    }
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    // Child JVMs launched by tests need the agent jar; pass its location explicitly.
    systemProperty("viaplugin.agent.jar", tasks.shadowJar.get().archiveFile.get().asFile.absolutePath)
    dependsOn(tasks.shadowJar)
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = TestExceptionFormat.FULL
        showStandardStreams = true
    }
}

val integrationTest by tasks.registering(JavaExec::class) {
    dependsOn(memberProbe)
    group = "verification"
    description = "Level 4: real Paper 26.1.2 automated integration test harness (requires user EULA consent)."
    mainClass = "viaplugin.testing.PaperIntegrationMain"
    classpath = sourceSets["test"].runtimeClasspath
    workingDir = layout.projectDirectory.asFile
    args("--project-root", layout.projectDirectory.asFile.absolutePath)
    // Optional: -PviaGroup=B|C|A restricts the run; -PviaTimeout=seconds overrides the per-group timeout.
    if (providers.gradleProperty("viaRelease").orNull == "true") {
        dependsOn("release")
        systemProperty("viaplugin.test.release", "true")
    }
    providers.gradleProperty("viaGroup").orNull?.let { args("--group", it) }
    providers.gradleProperty("viaTimeout").orNull?.let { args("--timeout-seconds", it) }
    // Depend on the full `build` so build/libs/ViaPlugin.jar (the copy used by the harness)
    // is always refreshed from the current sources; shadowJar alone only updates ViaPlugin-<version>.jar.
    dependsOn(tasks.build, tasks.testClasses)
    // Exit code is propagated by JavaExec. The runner writes build/test-results/integration/summary.json.
}

val thirdPartyTest by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Real Paper integration run for the ten pinned third-party open-source plugins (requires EULA consent in isolated dirs)."
    mainClass = "viaplugin.testing.ThirdPartyIntegrationMain"
    classpath = sourceSets["test"].runtimeClasspath
    workingDir = layout.projectDirectory.asFile
    args("--project-root", layout.projectDirectory.asFile.absolutePath)
    providers.gradleProperty("tpGroup").orNull?.let { args("--group", it) }
    providers.gradleProperty("tpTimeout").orNull?.let { args("--timeout-seconds", it) }
    dependsOn(tasks.build, tasks.testClasses)
}

val e2eTest by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Level 5: real mineflayer robot end-to-end test on isolated Paper 26.1.2 (requires EULA consent in the isolated server dir)."
    mainClass = "viaplugin.testing.E2eTestMain"
    classpath = sourceSets["test"].runtimeClasspath
    workingDir = layout.projectDirectory.asFile
    args("--project-root", layout.projectDirectory.asFile.absolutePath)
    providers.gradleProperty("e2eTimeout").orNull?.let { args("--timeout-seconds", it) }
    dependsOn(tasks.build, tasks.testClasses)
}

val compatibilityTest by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Scan and remap real third-party plugin jars; produce compatibility report (no server launch)."
    mainClass = "viaplugin.testing.CompatibilityTestMain"
    classpath = sourceSets["test"].runtimeClasspath
    workingDir = layout.projectDirectory.asFile
    args("--project-root", layout.projectDirectory.asFile.absolutePath)
    dependsOn(tasks.shadowJar, tasks.testClasses)
}

val benchmark by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Reproducible micro-benchmark of scan/remap/transform performance (not gameplay MSPT)."
    mainClass = "viaplugin.testing.BenchmarkMain"
    classpath = sourceSets["test"].runtimeClasspath
    workingDir = layout.projectDirectory.asFile
    args("--project-root", layout.projectDirectory.asFile.absolutePath)
    jvmArgs("-Xms256m", "-Xmx1g")
    dependsOn(tasks.shadowJar, tasks.testClasses)
}

val fullTest by tasks.registering {
    group = "verification"
    description = "Run all verification tiers; unavailable tiers write explicit SKIPPED summaries and are never treated as passed."
    // integrationTest/e2eTest themselves enforce the EULA/bot availability gates and write
    // SKIPPED summaries (exit 0) when they cannot run, so fullTest can safely include them.
    dependsOn(tasks.test, verifyBytecode, agentTest, integrationTest, e2eTest, compatibilityTest, benchmark)
    doLast {
        logger.lifecycle("fullTest: all tiers invoked. Check build/test-results/{integration,e2e,compatibility,benchmark}/summary.json; SKIPPED is NOT a pass.")
    }
}

tasks.register("printVersion") {
    doLast { println(project.version) }
}
