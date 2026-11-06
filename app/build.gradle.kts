import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing material, kept out of the repository: either a
// keystore.properties next to settings.gradle.kts, or the matching FFS_
// environment variables. Without either the release APK comes out unsigned.
val signingProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

fun signingSetting(key: String, variable: String): String? =
    (signingProperties.getProperty(key) ?: System.getenv(variable))?.takeIf { it.isNotBlank() }

val releaseStore = signingSetting("storeFile", "FFS_STORE_FILE")
val releaseStorePassword = signingSetting("storePassword", "FFS_STORE_PASSWORD")
val releaseKeyAlias = signingSetting("keyAlias", "FFS_KEY_ALIAS")
val releaseKeyPassword = signingSetting("keyPassword", "FFS_KEY_PASSWORD") ?: releaseStorePassword
val canSignRelease = releaseStore != null &&
    releaseStorePassword != null &&
    releaseKeyAlias != null &&
    releaseKeyPassword != null

android {
    namespace = "pl.mwgo.ffsync"
    compileSdk = 36

    defaultConfig {
        applicationId = "pl.mwgo.ffsync"
        minSdk = 28
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
    }

    buildFeatures {
        viewBinding = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    signingConfigs {
        if (canSignRelease) {
            create("release") {
                storeFile = rootProject.file(releaseStore!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (canSignRelease) signingConfig = signingConfigs.getByName("release")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.1.0")
    implementation("androidx.security:security-crypto:1.1.0")
    // The editor's copies keep the lens and ISO, which the platform's ExifInterface cannot write.
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // The camera's films: HEVC with 24-bit PCM sound in MOV, which the platform's player may refuse whole.
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")

    testImplementation("junit:junit:4.13.2")
    // android.jar ships stubbed org.json classes, so unit tests need a real one.
    testImplementation("org.json:json:20250107")
}
