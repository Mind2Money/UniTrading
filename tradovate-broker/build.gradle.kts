import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.multiplatform.library)
}
kotlin {
    jvm("desktop") { compilerOptions.jvmTarget.set(JvmTarget.JVM_17) }
    android {
        namespace = "com.unitrading.broker.tradovate"
        compileSdk = 37
        minSdk = 26
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }
    iosArm64()
    iosSimulatorArm64()
    jvmToolchain(21)
    sourceSets {
        commonMain.dependencies {
            api(project(":broker-api"))
            implementation(libs.datetime)
            implementation("io.ktor:ktor-client-core:3.1.0")
            implementation("io.ktor:ktor-client-websockets:3.1.0")
        }
        // CIO opens its own sockets and does not consult the JVM's system ProxySelector. OkHttp
        // uses that selector for HTTPS requests and WebSocket handshakes, including reconnects.
        getByName("desktopMain").dependencies { implementation("io.ktor:ktor-client-okhttp:3.1.0") }
        androidMain.dependencies { implementation("io.ktor:ktor-client-okhttp:3.1.0") }
        iosMain.dependencies { implementation("io.ktor:ktor-client-darwin:3.1.0") }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.coroutines.test)
        }
    }
}

// Expose the simulated wire to cross-module JVM regressions only.
val desktopTestFixturesJar by tasks.registering(Jar::class) {
    dependsOn("desktopTestClasses")
    archiveClassifier.set("desktop-test-fixtures")
    from(kotlin.targets.getByName("desktop").compilations.getByName("test").output.allOutputs)
}
configurations.create("desktopTestFixtures") {
    isCanBeResolved = false
    outgoing.artifact(desktopTestFixturesJar)
}
