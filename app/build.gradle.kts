import java.util.Properties
import java.security.MessageDigest
import java.net.URI

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val localProperties = Properties().apply {
    val localPropertiesFile = rootProject.file("local.properties")
    if (localPropertiesFile.exists()) {
        localPropertiesFile.inputStream().use(::load)
    }
}

val hasReleaseSigning = listOf(
    "ALIAS_NAME",
    "ALIAS_PASSWORD",
    "KEY_PASSWORD",
    "KEY_PATH",
).all { !localProperties.getProperty(it).isNullOrBlank() }

android {
    namespace = "com.patchself.codexmacro"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.patchself.codexmacro"
        minSdk = 28
        targetSdk = 37
        // 4 was shipped in beta.1 and beta.2. Never reuse a published code.
        versionCode = providers.gradleProperty("codexMacroFixtureVersionCode").orNull?.toInt() ?: 6
        versionName = "0.3.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = rootProject.file(localProperties.getProperty("KEY_PATH"))
                storePassword = localProperties.getProperty("KEY_PASSWORD")
                keyAlias = localProperties.getProperty("ALIAS_NAME")
                keyPassword = localProperties.getProperty("ALIAS_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            optimization {
                enable = false
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
}

// Public, fixed Sherpa runtime; model weights are downloaded only after selection.
// Keep the AAR as a build artifact, not a committed binary or mutable JitPack ref.
val sherpaAar = layout.buildDirectory.file("verified-deps/sherpa-onnx-static-link-onnxruntime-2.0.3.aar")
val fetchSherpaRuntime = tasks.register("fetchSherpaRuntime") {
    val hash = "7744a3a8f08f017d59c2d8ed8d9b700345561f5abe9f4e06dc6eaef3a0b977b4"
    inputs.property("sha256", hash)
    outputs.file(sherpaAar)
    doLast {
        val target = sherpaAar.get().asFile
        fun digest(file: File): String = file.inputStream().buffered().use { input ->
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
            md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        if (target.isFile && digest(target) == hash) return@doLast
        target.parentFile.mkdirs()
        val temporary = File(target.parentFile, target.name + ".part")
        try {
            val connection = URI("https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/" +
                target.name).toURL().openConnection()
            connection.connectTimeout = 15000
            connection.readTimeout = 60000
            connection.getInputStream().buffered().use { input ->
                temporary.outputStream().buffered().use { output ->
                    val buffer = ByteArray(65536)
                    var count = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        count += n
                        check(count <= 45L * 1024 * 1024) { "Sherpa AAR exceeds allowed size" }
                        output.write(buffer, 0, n)
                    }
                }
            }
            check(digest(temporary) == hash) { "Sherpa AAR SHA-256 mismatch" }
            check(temporary.renameTo(target)) { "Cannot publish verified Sherpa AAR" }
        } finally { temporary.delete() }
    }
}

dependencies {
    implementation(files(sherpaAar).builtBy(fetchSherpaRuntime))
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
