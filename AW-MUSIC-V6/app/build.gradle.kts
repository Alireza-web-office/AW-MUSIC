plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ir.alirezaweb.awmusic"
    compileSdk = 35

    defaultConfig {
        applicationId = "ir.alirezaweb.awmusic"
        minSdk = 23
        targetSdk = 35
        versionCode = 10
        versionName = "6.1.0"
    }

    val store = System.getenv("AW_KEYSTORE")
    if (store != null) {
        signingConfigs.create("release") {
            storeFile = file(store)
            storePassword = System.getenv("AW_PASSWORD")
            keyAlias = "aw"
            keyPassword = System.getenv("AW_PASSWORD")
        }
        buildTypes.getByName("release") { signingConfig = signingConfigs.getByName("release") }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions { jvmTarget = "17" }
}
