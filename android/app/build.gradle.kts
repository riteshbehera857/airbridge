import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Updates from the paired Mac need a version that rises with every build, from any branch:
// seconds since 2026-01-01T00:00:00Z. SOURCE_DATE_EPOCH or -Pairbridge.versionCode pin it.
val buildSeconds = providers.environmentVariable("SOURCE_DATE_EPOCH")
    .map { it.toLong() }
    .getOrElse(System.currentTimeMillis() / 1000)
val buildVersionCode = providers.gradleProperty("airbridge.versionCode")
    .map { it.toInt() }
    .getOrElse((buildSeconds - 1_767_225_600).coerceAtLeast(1).toInt())
val buildVersionName = "0.1.0-" + DateTimeFormatter.ofPattern("yyyyMMdd.HHmm")
    .withZone(ZoneOffset.UTC)
    .format(Instant.ofEpochSecond(buildSeconds))

// -Pairbridge.updater=false leaves out installing updates and the permissions it needs.
val updater = providers.gradleProperty("airbridge.updater").map { it.toBoolean() }.getOrElse(true)

android {
    namespace = "dev.airbridge.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.airbridge.app"
        minSdk = 26
        targetSdk = 35
        versionCode = buildVersionCode
        versionName = buildVersionName
    }

    sourceSets {
        getByName("main").kotlin.srcDir(if (updater) "src/updater/kotlin" else "src/noupdater/kotlin")
        if (updater) {
            getByName("debug").manifest.srcFile("src/updater/AndroidManifest.xml")
            getByName("release").manifest.srcFile("src/updater/AndroidManifest.xml")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
}

dependencies {
    implementation(project(":protocol-core"))

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")

    val camerax = "1.4.1"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    // FOSS QR decoding: Apache-2.0, no Play Services or ML Kit.
    implementation("com.google.zxing:core:3.5.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // FOSS WebSocket client for the blind relay (PROTOCOL §16.1): Apache-2.0.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
