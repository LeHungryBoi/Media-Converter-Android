plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
// Shared release key (same keystore as VoltChime). Locally the values come from the user-level
// Gradle properties in GRADLE_USER_HOME/gradle.properties; in CI they come from repository
// secrets passed as environment variables. Never put the keystore or passwords in this repo.
val releaseKeystorePath: String? =
    providers.gradleProperty("VOLTCHIME_KEYSTORE_PATH").orNull
        ?: providers.environmentVariable("VOLTCHIME_KEYSTORE_PATH").orNull
val releaseStorePassword: String? =
    providers.gradleProperty("VOLTCHIME_STORE_PASSWORD").orNull
        ?: providers.environmentVariable("VOLTCHIME_STORE_PASSWORD").orNull
val releaseKeyPassword: String? =
    providers.gradleProperty("VOLTCHIME_KEY_PASSWORD").orNull
        ?: providers.environmentVariable("VOLTCHIME_KEY_PASSWORD").orNull
        ?: releaseStorePassword
val releaseKeyAlias: String =
    providers.gradleProperty("VOLTCHIME_KEY_ALIAS").orNull
        ?: providers.environmentVariable("VOLTCHIME_KEY_ALIAS").orNull
        ?: "upload"
val hasReleaseSigning = !releaseKeystorePath.isNullOrBlank() && !releaseStorePassword.isNullOrBlank()

// CI injects the GitHub Actions run number so the APK version always matches its build.
val configuredVersionCode = providers.gradleProperty("appVersionCode").orNull?.toIntOrNull() ?: 1
val configuredVersionName = providers.gradleProperty("appVersionName").orNull ?: "1.0.1"

android {
    namespace = "com.lehungryboi.mediaconverter"
    buildFeatures { buildConfig = true }
    compileSdk = 36
    defaultConfig {
        applicationId = "com.lehungryboi.mediaconverter"
        minSdk = 26
        targetSdk = 36
        versionCode = configuredVersionCode
        versionName = configuredVersionName
    }
    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystorePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.10.00"))
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.documentfile:documentfile:1.1.0")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("dev.ffmpegkit-maintained:ffmpeg-kit-full:8.1.9")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
