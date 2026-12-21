plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.alex.dailyart"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.alex.dailyart"
        minSdk = 31
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    // CI passes a signing key through environment variables (see .github/workflows/build.yml),
    // so APKs published in Releases are always signed with the same key and can be updated in place.
    // Without those variables (local builds, forks) Gradle falls back to the standard Android debug key.
    val ciKeystore: String? = System.getenv("SIGNING_KEYSTORE_FILE")
    if (ciKeystore != null) {
        signingConfigs {
            getByName("debug") {
                storeFile = file(ciKeystore)
                storeType = "pkcs12"
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS") ?: "dailyart"
                keyPassword = System.getenv("SIGNING_STORE_PASSWORD")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}
