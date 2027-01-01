import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
}

kotlin {
    jvmToolchain(17)
}

// The app runs this module on Android 8.0 (API 26), where most Java 9+ APIs are missing, and
// lint does not check it. Compiling the main sources against the Java 8 API makes such a call
// a build error. This is not a full API 26 check: Java 8 updates and Android can differ, as
// with the ALPN calls in TlsTransport.kt, which compile here but need API 29.
tasks.compileJava {
    options.release.set(8)
}
tasks.compileKotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_1_8)
        freeCompilerArgs.add("-Xjdk-release=8")
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.79")

    testImplementation(platform("org.junit:junit-bom:5.11.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
    }
}
