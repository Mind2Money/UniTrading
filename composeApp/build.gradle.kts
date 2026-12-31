import java.util.zip.ZipFile
import org.gradle.api.tasks.testing.Test
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.android.multiplatform.library)
}

if (providers.environmentVariable("GITHUB_ACTIONS").orNull == "true") {
    tasks.withType<Test>().configureEach {
        testLogging.events("started", "skipped", "failed")
        if (name == "desktopTest" && providers.systemProperty("os.name").orNull == "Linux" &&
            providers.environmentVariable("DISPLAY").isPresent
        ) {
            // Run Linux UI tests on the Xvfb display without requesting an OpenGL context.
            systemProperty("skiko.renderApi", "SOFTWARE_COMPAT")
            addTestOutputListener { _, output ->
                if (output.message.startsWith("Tablet replay UI: ")) logger.lifecycle(output.message.trimEnd())
            }
        }
    }
}

kotlin {
    // Called explicitly because jvmAndAndroidMain below adds a dependsOn edge of its own.
    applyDefaultHierarchyTemplate()
    jvm("desktop") { compilerOptions.jvmTarget.set(JvmTarget.JVM_17) }
    android {
        namespace = "com.unitrading.shared"
        compileSdk = 37
        minSdk = 26
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        androidResources.enable = true
    }
    listOf(iosArm64(), iosSimulatorArm64()).forEach {
        it.binaries.framework {
            baseName = "UniTrading"
            isStatic = true
        }
    }
    jvmToolchain(21)
    sourceSets {
        // The update's download and state machine need java.io and java.net, which the desktop and Android share and iOS lacks.
        val jvmAndAndroidMain by creating {
            dependsOn(commonMain.get())
            dependencies { implementation("org.tukaani:xz:1.12") }
        }
        getByName("desktopMain").dependsOn(jvmAndAndroidMain)
        getByName("androidMain").dependsOn(jvmAndAndroidMain)
        commonMain.dependencies {
            api(project(":broker-api"))
            api(project(":tradovate-broker"))
            api(project(":rithmic-broker"))
            implementation(project(":demo-broker"))
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
            implementation(compose.components.resources)
            implementation(libs.navigationevent.compose)
            implementation(libs.serialization.json)
            implementation(libs.datetime)
        }
        getByName("androidMain").dependencies { implementation(libs.activity.compose) }
        getByName("iosMain").dependencies { implementation("io.ktor:ktor-client-darwin:3.1.0") }
        getByName("desktopMain").dependencies {
            implementation(project(":community-desktop"))
            implementation(compose.desktop.currentOs)
            implementation(libs.coroutines.swing)
            implementation("net.java.dev.jna:jna-platform:5.14.0")
            implementation("javazoom:jlayer:1.0.1") // Decode imported MP3s locally, including in the portable runtime.
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.coroutines.test)
        }
        getByName("desktopTest").dependencies {
            implementation(compose.desktop.uiTestJUnit4)
            implementation(project(path = ":tradovate-broker", configuration = "desktopTestFixtures"))
            implementation(project(path = ":rithmic-broker", configuration = "desktopTestFixtures"))
        }
    }
}
val isWindows = System.getProperty("os.name").startsWith("Windows")
val isMac = System.getProperty("os.name").startsWith("Mac")
// Compose packages only appResources/{common,<os>,<os>-<arch>}. `run` and the probes read this folder as the resources dir.
val desktopAppResources = layout.buildDirectory.dir(if (isMac) "appResources/macos" else "appResources/windows")
val buildTradovateLoginHost = tasks.register<Exec>("buildTradovateLoginHost") {
    onlyIf { isWindows || isMac }
    val output = rootProject.file("native-auth/build/1.1.1")
    if (isMac) {
        inputs.property("macHostArch", System.getProperty("os.arch"))
        inputs.files(rootProject.file("native-auth/TradovateLogin.swift"), rootProject.file("native-auth/build-macos.sh"))
        outputs.file(output.resolve("UniTrading.TradovateLogin"))
        commandLine("bash", rootProject.file("native-auth/build-macos.sh").absolutePath, output.absolutePath)
    } else {
        inputs.files(rootProject.file("native-auth/TradovateLogin.cs"), rootProject.file("native-auth/build.ps1"))
        outputs.file(output.resolve("UniTrading.TradovateLogin.exe"))
        commandLine("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", rootProject.file("native-auth/build.ps1").absolutePath,
            "-OutputDir", output.absolutePath)
    }
}
val stageTradovateLoginHost = tasks.register<Copy>("stageTradovateLoginHost") {
    dependsOn(buildTradovateLoginHost)
    onlyIf { isWindows || isMac }
    from(rootProject.file("native-auth/build/1.1.1")) { include("*.exe", "*.dll", "*.txt", "UniTrading.TradovateLogin") }
    into(desktopAppResources.map { it.dir("tradovate-login/1.1.1") })
}
val cmeCalendarAsset = layout.projectDirectory.file("src/commonMain/pine/cme-sessions.tsv")
val generatedCmeCalendar = layout.buildDirectory.dir("generated/pineCmeCalendar")
val generatePineCmeCalendar = tasks.register("generatePineCmeCalendar") {
    inputs.file(cmeCalendarAsset)
    outputs.dir(generatedCmeCalendar)
    doLast {
        val data = cmeCalendarAsset.asFile.readText()
        val delimiter = "\"\"\""
        require(delimiter !in data && '$' !in data)
        generatedCmeCalendar.get().file("PineBundledCmeCalendar.kt").asFile.apply {
            parentFile.mkdirs()
            writeText("package com.unitrading.chart.pine\n\ninternal val bundledPineCmeCalendar = $delimiter$data$delimiter\n")
        }
    }
}
kotlin.sourceSets.named("commonMain") { kotlin.srcDir(generatePineCmeCalendar) }

val desktopTestCompilation = kotlin.targets.getByName("desktop").compilations.getByName("test")
providers.gradleProperty("pineAuditJunitDir").orNull?.let { destination ->
    tasks.withType<Test>().configureEach {
        if (name == "desktopTest") reports.junitXml.outputLocation.set(file(destination))
    }
}
tasks.register<JavaExec>("pineCommunityOfflineTest") {
    group = "verification"
    description = "Exercise protected Pine delivery with a temporary SQLite database and Flask test client."
    dependsOn("desktopTestClasses")
    classpath = files(desktopTestCompilation.output.allOutputs, desktopTestCompilation.runtimeDependencyFiles)
    mainClass.set("com.unitrading.chart.pine.CommunityPhase2Test")
    args(rootProject.file("extensions/cloud-layout/v5/tests/pine_bridge.py").absolutePath)
    providers.gradleProperty("pineCommunitySamples").orNull?.let { args(rootProject.file(it).absolutePath) }
}

tasks.register<JavaExec>("pineV6Coverage") {
    group = "verification"
    description = "Extract native Pine signatures and execute local API coverage probes"
    dependsOn("desktopTestClasses")
    classpath = files(desktopTestCompilation.output.allOutputs, desktopTestCompilation.runtimeDependencyFiles)
    mainClass.set("com.unitrading.chart.pine.PineV6CoverageAudit")
    workingDir(rootDir)
}
tasks.register<JavaExec>("pineTaGolden") {
    group = "verification"
    description = "Export Pine TA reference scripts or compare a TradingView CSV"
    dependsOn("desktopTestClasses")
    classpath = files(desktopTestCompilation.output.allOutputs, desktopTestCompilation.runtimeDependencyFiles)
    mainClass.set("com.unitrading.chart.pine.PineTaTradingViewAudit")
    workingDir(rootDir)
}

tasks.register<JavaExec>("pineProductionBenchmark") {
    group = "verification"
    description = "Measure the Pine interpreter with the fixed Phase 3E workloads."
    dependsOn("desktopTestClasses")
    classpath = files(desktopTestCompilation.output.allOutputs, desktopTestCompilation.runtimeDependencyFiles)
    mainClass.set("com.unitrading.chart.pine.PineProductionBenchmark")
    jvmArgs("-Xms256m", "-Xmx768m", "-XX:+UseG1GC")
}
tasks.register<JavaExec>("tradovateReadOnlyLoginProbe") {
    group = "verification"
    description = "Explicit Demo-only browser login diagnostic; all order routes are blocked."
    dependsOn("desktopTestClasses", stageTradovateLoginHost)
    classpath = files(desktopTestCompilation.output.allOutputs, desktopTestCompilation.runtimeDependencyFiles)
    mainClass.set("com.unitrading.TradovateReadOnlyProbeKt")
    args(when {
        providers.gradleProperty("probeDailyDiagnostic").orNull == "true" -> "--demo-daily-diagnostic-read-only"
        providers.gradleProperty("probeSavedContinuous").orNull == "true" -> "--demo-continuous-read-only"
        providers.gradleProperty("probeChartHistory").orNull == "true" -> "--demo-chart-history-read-only"
        providers.gradleProperty("probeSecondBars").orNull == "true" -> "--demo-second-bars-read-only"
        providers.gradleProperty("probeHistoryPreload").orNull == "true" -> "--demo-history-preload-read-only"
        else -> "--demo-read-only"
    })
    systemProperty("file.encoding", "UTF-8")
    systemProperty("sun.stdout.encoding", "UTF-8")
    systemProperty("sun.stderr.encoding", "UTF-8")
    systemProperty("compose.application.resources.dir", desktopAppResources.get().asFile.absolutePath)
    doFirst {
        check(isWindows && providers.gradleProperty("confirmTradovateReadOnly").orNull == "true") {
            "This Windows-only diagnostic requires -PconfirmTradovateReadOnly=true and never permits orders."
        }
    }
}

tasks.register<JavaExec>("tradovateReadOnlyCapacityProbe") {
    group = "verification"
    description = "Saved Demo session capacity and slider diagnostic; all trading writes are blocked."
    dependsOn("desktopTestClasses")
    classpath = files(desktopTestCompilation.output.allOutputs, desktopTestCompilation.runtimeDependencyFiles)
    mainClass.set("com.unitrading.TradovateCapacityReadOnlyProbeKt")
    args("--saved-demo-read-only")
    systemProperty("file.encoding", "UTF-8")
    doFirst {
        check(isWindows && providers.gradleProperty("confirmTradovateReadOnly").orNull == "true") {
            "Requires -PconfirmTradovateReadOnly=true; only saved Demo credentials and read-only routes are allowed."
        }
    }
}

tasks.matching { it.name in setOf("run", "prepareAppResources", "createDistributable", "packageMsi", "packageExe", "packageDmg") }.configureEach { dependsOn(stageTradovateLoginHost) }
// Compose copies app resources byte by byte, so the packaged login host loses its executable bit.
val packagedMacLoginHost = layout.buildDirectory.file("compose/binaries/main/app/UniTrading.app/Contents/app/resources/tradovate-login/1.1.1/UniTrading.TradovateLogin")
if (isMac) tasks.matching { it.name == "createDistributable" }.configureEach {
    doLast {
        val host = packagedMacLoginHost.get().asFile
        check(host.setExecutable(true, false)) { "Cannot make $host executable" }
    }
}

compose.desktop {
    application {
        mainClass = "com.unitrading.MainKt"
        // The JVM reads this setting at startup, before an application class may initialize networking.
        jvmArgs("-Djava.net.useSystemProxies=true")
        nativeDistributions {
            appResourcesRootDir.set(layout.buildDirectory.dir("appResources"))
            targetFormats(TargetFormat.Msi, TargetFormat.Dmg, TargetFormat.Deb)
            packageName = "UniTrading"
            packageVersion = "2.2.1"
            // jlink keeps only listed modules; `suggestRuntimeModules` lists what the jars need beyond the defaults.
            modules("java.instrument", "java.management", "jdk.management", "jdk.unsupported")
            windows { iconFile.set(project.file("icons/unitrading.ico")) }
            macOS {
                bundleID = "com.unitrading.desktop"
                iconFile.set(project.file("icons/unitrading.icns"))
                minimumSystemVersion = "13.0"
            }
        }
    }
}

apply(from = rootProject.file("gradle/desktop-run.gradle.kts"))

// Both desktop launchers must ship the complete community bridge.
if (isWindows || isMac) {
    val appDirectory = layout.buildDirectory.dir(if (isMac) "compose/binaries/main/app/UniTrading.app/Contents/app"
        else "compose/binaries/main/app/UniTrading/app")
    tasks.matching { it.name == "createDistributable" }.configureEach {
        if (isWindows) dependsOn(":community-desktop:test")
        doLast {
            val root = appDirectory.get().asFile
            val missing = mutableSetOf("Community", "Layouts", "Live", "Session", "Tab", "Snapshot", "Picker", "Look")
            val config = root.resolve("UniTrading.cfg").readText()
            root.listFiles().orEmpty().filter { it.extension == "jar" && it.name in config }.forEach { jar ->
                ZipFile(jar).use { zip ->
                    missing.removeAll { zip.getEntry("com/unitrading/license/$it.class") != null }
                }
            }
            check(missing.isEmpty()) { "Community client missing from desktop launcher classpath: $missing" }
        }
    }
}
