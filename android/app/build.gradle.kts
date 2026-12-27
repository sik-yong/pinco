plugins {
    id("com.android.application") version "9.1.0"
}

android {
    namespace = "io.pinco.poc"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.pinco.android"
        minSdk = 34
        targetSdk = 36
        versionCode = 2
        versionName = "0.2.0"
    }
}
