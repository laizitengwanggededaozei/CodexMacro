plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.patchself.codexmacro.classicdiag"
    compileSdk { version = release(37) }
    defaultConfig {
        applicationId = "com.patchself.codexmacro.classicdiag"
        minSdk = 28
        targetSdk = 37
        versionCode = 1
        versionName = "0.1-classic-diagnostic"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies { implementation(libs.kotlinx.serialization.json) }
