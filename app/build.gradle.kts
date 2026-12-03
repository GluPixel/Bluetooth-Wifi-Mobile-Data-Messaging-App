plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// GitHub Actions sets these. Locally they fall back to harmless defaults.
val buildNumber = (System.getenv("BUILD_NUMBER") ?: "1").toIntOrNull() ?: 1
val repoSlug = System.getenv("GITHUB_REPOSITORY") ?: ""

android {
    namespace = "com.example.meshchat"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.example.meshchat"
        minSdk = 26
        targetSdk = 34
        versionCode = buildNumber
        versionName = "build $buildNumber"
        manifestPlaceholders["repo"] = repoSlug
    }
    // One fixed signing key, so every new build can install OVER the old one (updates keep your data).
    signingConfigs {
        create("meshchat") {
            storeFile = file("meshchat.keystore")
            storeType = "pkcs12"
            storePassword = "meshchat123"
            keyAlias = "meshchat"
            keyPassword = "meshchat123"
        }
    }
    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("meshchat") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
