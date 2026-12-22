plugins { `java-library` }

// A normal JVM dependency of desktopMain, never an Android or iOS dependency.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
sourceSets.named("main") {
    java.setSrcDirs(listOf("v5"))
    java.include("*.java")
}
tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release.set(17)
}
dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:${libs.versions.serialization.get()}")
    implementation("net.java.dev.jna:jna-platform:5.14.0")
    testImplementation("junit:junit:4.13.2")
}
