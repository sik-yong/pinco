plugins {
    id("com.android.application") version "9.1.0"
}

android {
    namespace = "io.pinco.poc"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.pinco.poc"
        minSdk = 34
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }
}
