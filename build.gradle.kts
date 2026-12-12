import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.io.File

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose)
}

group = "com.firstpick"
version = file("VERSION").readText().trim()
val firstPickPackageVersion = (project.findProperty("packageVersion") as String?) ?: version.toString()

require(Regex("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)").matches(version.toString())) {
    "VERSION must contain MAJOR.MINOR.PATCH."
}
require(firstPickPackageVersion == version.toString()) { "packageVersion must match VERSION." }

tasks.named<ProcessResources>("processResources") {
    from("VERSION") { rename { "app-version.txt" } }
    // Older checkouts may still contain ignored capture executables on disk.
    exclude("native/macos/window-capture", "native/macos/vision-ocr", "native/macos/deck-reader")
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    // Keep compileClasspath arch-independent so native arm64 compilation can be
    // reused directly when cross-packaging the x86_64 macOS distribution.
    implementation(compose.desktop.common)
    runtimeOnly(compose.desktop.currentOs)
    implementation(libs.compose.material3)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.jna)
    implementation("org.xerial:sqlite-jdbc:3.51.2.0")

    testImplementation(kotlin("test-junit"))
    testImplementation(libs.kotlinx.coroutines.test)
}

compose.desktop {
    application {
        mainClass = "com.firstpick.MainKt"
        jvmArgs("-Dfirstpick.version=$firstPickPackageVersion")
        if (System.getProperty("os.name").startsWith("Mac")) {
            jvmArgs("-Xdock:name=FirstPick")
        }

        val composeJdk = (project.findProperty("composeJdk") as String?)
            ?: providers.environmentVariable("COMPOSE_JDK").orNull
        if (composeJdk != null) javaHome = composeJdk

        nativeDistributions {
            targetFormats(TargetFormat.Dmg)
            packageName = "FirstPick"
            modules("java.instrument", "java.net.http", "java.sql", "jdk.unsupported")
            packageVersion = firstPickPackageVersion

            macOS {
                bundleID = "com.firstpick.app"
                iconFile.set(project.file("packaging/icon/FirstPick.icns"))
                val signingIdentity = providers.environmentVariable("MACOS_SIGNING_IDENTITY")
                signing {
                    sign.set(signingIdentity.isPresent)
                    identity.set(signingIdentity.orElse(""))
                }
                notarization {
                    appleID.set(providers.environmentVariable("NOTARIZATION_APPLE_ID").orElse(""))
                    password.set(providers.environmentVariable("NOTARIZATION_PASSWORD").orElse(""))
                    teamID.set(providers.environmentVariable("NOTARIZATION_TEAM_ID").orElse(""))
                }
            }
        }
    }
}

tasks.withType<JavaExec>().matching { it.name == "run" }.configureEach {
    environment("FIRSTPICK_DEMO", "1")
}

val buildNativeHelpers = tasks.register<Exec>("buildNativeHelpers") {
    group = "build"
    description = "Build optimized macOS helpers (host architecture, or -PnativeArchitecture=universal)."
    val architectureMode = providers.gradleProperty("nativeArchitecture").orElse("host").get()
    inputs.files(fileTree("native/macos") { include("*.swift", "*.json", "build.sh") })
    inputs.property("architectureMode", architectureMode)
    inputs.property("signingIdentity", providers.environmentVariable("MACOS_SIGNING_IDENTITY").orElse(""))
    inputs.property("sdkRoot", providers.environmentVariable("SDKROOT").orElse(""))
    inputs.property("developerDir", providers.environmentVariable("DEVELOPER_DIR").orElse(""))
    if (System.getProperty("os.name").startsWith("Mac")) {
        if (architectureMode == "host") {
            inputs.property("hostArchitecture", providers.exec {
                commandLine("uname", "-m")
            }.standardOutput.asText)
        }
        inputs.property("swiftVersion", providers.exec {
            commandLine("swiftc", "--version")
        }.standardOutput.asText)
        val defaultSdk = providers.exec {
            commandLine("xcrun", "--sdk", "macosx", "--show-sdk-path")
        }.standardOutput.asText.map(String::trim)
        val effectiveSdk = providers.environmentVariable("SDKROOT")
            .filter { it.isNotEmpty() }.orElse(defaultSdk)
        inputs.property("macosSdk", effectiveSdk)
        inputs.file(effectiveSdk.map { File(it, "SDKSettings.json") })
            .withPropertyName("sdkSettings")
    }
    outputs.files(
        "src/main/resources/native/macos/window-locator",
        "src/main/resources/native/macos/arena-memory",
    )
    workingDir(layout.projectDirectory)
    val nativeCommand = mutableListOf("bash", "native/macos/build.sh")
    if (architectureMode == "host") nativeCommand.add("--host")
    commandLine(nativeCommand)
    doFirst {
        check(System.getProperty("os.name").startsWith("Mac")) {
            "Production app builds require macOS and the Xcode command-line tools."
        }
        check(architectureMode in setOf("host", "universal")) {
            "nativeArchitecture must be 'host' or 'universal'."
        }
    }
}

// Order native resources before the shared JVM resource/JAR tasks, without
// requiring Xcode for ordinary development builds or unit tests.
tasks.named("processResources") { mustRunAfter(buildNativeHelpers) }
val testNativeMemory = tasks.register<Exec>("testNativeMemory") {
    group = "verification"
    description = "Verify the compiled Arena reader against synthetic IL2CPP graphs without game access."
    dependsOn(buildNativeHelpers)
    workingDir(layout.projectDirectory)
    commandLine("python3", "-B", "-m", "unittest", "discover", "-s", "native/tests", "-v")
}
tasks.matching { it.name == "createDistributable" }.configureEach {
    dependsOn(testNativeMemory, "test")
}

val productionApp = layout.buildDirectory.dir("compose/binaries/main/app/FirstPick.app")

// Keep authorization-capable executables inside the signed app on Developer ID
// builds too. Local builds receive their persistent signature in the next task.
val bundledNativeDirectory = layout.projectDirectory.dir("src/main/resources/native/macos").asFile
val developerSigningIdentity = providers.environmentVariable("MACOS_SIGNING_IDENTITY").orElse("")
tasks.matching { it.name == "createDistributable" }.configureEach {
    val appDirectory = productionApp
    val nativeDirectory = bundledNativeDirectory
    val signingIdentity = developerSigningIdentity
    doLast {
        val app = appDirectory.get().asFile
        val helpers = File(app, "Contents/Helpers").apply { mkdirs() }
        for (name in listOf("window-locator", "arena-memory")) {
            val destination = File(helpers, name)
            File(nativeDirectory, name).copyTo(destination, overwrite = true)
            check(destination.setExecutable(true, false)) { "Could not make bundled helper executable." }
        }
        val identity = signingIdentity.get()
        if (identity.isNotBlank()) {
            check(ProcessBuilder("/usr/bin/codesign", "--force", "--sign", identity, "--timestamp", "--options", "runtime",
                "--identifier", "com.firstpick.app", "--preserve-metadata=entitlements", app.absolutePath)
                .inheritIO().start().waitFor() == 0) { "Signing the bundled native helpers failed." }
            check(ProcessBuilder("/usr/bin/codesign", "--verify", "--deep", "--strict", app.absolutePath)
                .inheritIO().start().waitFor() == 0) { "Bundled app signature verification failed." }
        }
    }
}

val signLocalProduction = tasks.register<Exec>("signLocalProduction") {
    dependsOn("createDistributable")
    val useLocalSigning = providers.environmentVariable("MACOS_SIGNING_IDENTITY")
        .map { it.isBlank() }.orElse(true)
    onlyIf { useLocalSigning.get() }
    commandLine("python3", "scripts/sign-local-app.py", productionApp.get().asFile.absolutePath,
        layout.projectDirectory.dir("src/main/resources/native/macos").asFile.absolutePath)
}

val buildProduction = tasks.register("buildProduction") {
    group = "build"
    description = "Test and build the shipping-equivalent FirstPick.app with its bundled JVM and native helpers."
    dependsOn(buildNativeHelpers, "test", "createDistributable", signLocalProduction)
    val appPath = productionApp.get().asFile.absolutePath
    doLast {
        logger.lifecycle("Production app: $appPath")
        logger.lifecycle("Open it with ./gradlew runProduction, or launch it from Finder.")
    }
}

tasks.register<Exec>("runProduction") {
    group = "application"
    description = "Build and open the production app, with development/preview flags disabled."
    dependsOn(buildProduction)
    commandLine("python3", "scripts/run-production.py", productionApp.get().asFile.absolutePath)
}

tasks.register<JavaExec>("locateArena") {
    group = "verification"
    description = "Print MTG Arena's window bounds via the bundled CoreGraphics helper (macOS)."
    mainClass.set("com.firstpick.tools.LocateArenaKt")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register<JavaExec>("replay") {
    group = "verification"
    description = "Replay an MTGA Player.log and print the reconstructed draft."
    mainClass.set("com.firstpick.tools.ReplayKt")
    classpath = sourceSets["main"].runtimeClasspath
    if (project.hasProperty("logPath")) args(project.property("logPath").toString())
}

tasks.register<JavaExec>("rankDemo") {
    group = "verification"
    description = "Reconstruct a pack and print it ranked by 17Lands GIH win rate."
    mainClass.set("com.firstpick.tools.RankDemoKt")
    classpath = sourceSets["main"].runtimeClasspath
    val a = mutableListOf<String>()
    a.add(if (project.hasProperty("logPath")) project.property("logPath").toString() else "")
    a.add(if (project.hasProperty("format")) project.property("format").toString() else "")
    if (project.hasProperty("stop")) a.add(project.property("stop").toString())
    args(a)
}

tasks.register<JavaExec>("evalHarness") {
    group = "verification"
    description = "Backtest the advisor's picks against a 17Lands draft dataset."
    mainClass.set("com.firstpick.eval.EvalHarnessKt")
    classpath = sourceSets["main"].runtimeClasspath
    maxHeapSize = "2g"

    System.getProperties().forEach { (k, v) ->
        if (k.toString().startsWith("firstpick.")) systemProperty(k.toString(), v.toString())
    }

    project.findProperty("net")?.let { systemProperty("firstpick.net", it.toString()) }
    val a = mutableListOf<String>()
    a.add(project.findProperty("data")?.toString() ?: "")
    a.add(project.findProperty("set")?.toString() ?: "MKM")
    a.add(project.findProperty("format")?.toString() ?: "PremierDraft")
    project.findProperty("limit")?.let { a.add(it.toString()) }
    args(a)
}

tasks.register<JavaExec>("clickThroughProbe") {
    group = "verification"
    description = "Verify overlay click-through end-to-end on a real window; -Pstay=1 keeps it up for manual clicks."
    mainClass.set("com.firstpick.tools.ClickThroughProbeKt")
    classpath = sourceSets["main"].runtimeClasspath
    if (project.findProperty("stay") != null) args("stay")
}

tasks.register<JavaExec>("coldStartProbe") {
    group = "verification"
    description = "Test whether a new set's card quality can be imputed from functional analogs (cold-start)."
    mainClass.set("com.firstpick.tools.ColdStartProbeKt")
    classpath = sourceSets["main"].runtimeClasspath
    val a = mutableListOf<String>()
    a.add(project.findProperty("set")?.toString() ?: "FIN")
    project.findProperty("format")?.let { a.add(it.toString()) }
    args(a)
}

tasks.register<JavaExec>("auditSets") {
    group = "verification"
    description = "Check bundled synergy profiles against live Standard legality; flag rotated sets to drop."
    mainClass.set("com.firstpick.tools.AuditSetsKt")
    classpath = sourceSets["main"].runtimeClasspath
}

tasks.register("printEvalClasspath") {
    val out = layout.buildDirectory.file("eval-classpath.txt")
    val cp = sourceSets["main"].runtimeClasspath
    doLast { out.get().asFile.writeText(cp.asPath) }
}


// Larger deterministic runs are separate from the fast default regression sample.
tasks.register<Test>("deckAudit") {
    group = "verification"
    description = "Audit complete seeded demo drafts and random pools across frozen multi-set data."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    filter { includeTestsMatching("com.firstpick.sim.DeckBuildAuditTest") }
    systemProperty("firstpick.audit.seeds", providers.gradleProperty("auditSeeds").orElse("100").get())
    systemProperty("firstpick.audit.seedStart", providers.gradleProperty("auditSeedStart").orElse("0").get())
    outputs.upToDateWhen { false }
}

// Test-only native fixture: no Arena reads or authorization prompts.
tasks.register<JavaExec>("overlayInteractionProbe") {
    group = "verification"
    description = "Open synthetic Arena controls to manually check overlay clicks, hover details, and click-through."
    dependsOn("testClasses")
    mainClass.set("com.firstpick.overlay.OverlayInteractionProbeKt")
    classpath = sourceSets["test"].runtimeClasspath
}

// Isolated visual fixture runner. It renders production composables without reading player data.
tasks.register<JavaExec>("workbenchVisuals") {
    group = "verification"
    description = "Render fixed-data workspace snapshots at mockup comparison sizes."
    dependsOn("testClasses")
    mainClass.set("com.firstpick.ui.WorkbenchVisualProbeKt")
    classpath = sourceSets["test"].runtimeClasspath
    args(providers.gradleProperty("visualOutput").orElse("build/workbench-visuals").get())
}
