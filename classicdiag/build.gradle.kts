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
    // Bring in exact current production protocol and encoder at compile time.
    sourceSets["main"].java.srcDir(layout.buildDirectory.dir("generated/productionSources").get().asFile)
}
val productionSources = tasks.register<Sync>("copyProductionHidSources") {
    from(rootProject.file("app/src/main/java")) {
        include("com/patchself/codexmacro/protocol/CodexProtocol.kt",
            "com/patchself/codexmacro/bluetooth/HidUnicodeText.kt")
    }
    into(layout.buildDirectory.dir("generated/productionSources"))
}
tasks.named("preBuild") { dependsOn(productionSources) }

dependencies { implementation(libs.kotlinx.serialization.json) }
