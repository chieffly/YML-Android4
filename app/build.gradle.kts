import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

val local = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
}
fun setting(key: String) = local.getProperty(key) ?: System.getenv(key)

android {
    namespace = "com.korenskoy.yandexmusic"
    compileSdk = 36

    defaultConfig {
        applicationId = "YandexMusicLite.OzoBro"
        minSdk = 18
        targetSdk = 36
        val buildNumber = System.getenv("YML_BUILD_NUMBER")?.toIntOrNull() ?: 0
        versionCode = 1000 + buildNumber
        versionName = "2.0.$buildNumber"
        val salt = setting("YANDEX_SALT").orEmpty().trim().removeSurrounding("\"")
        val saltLiteral = salt.replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "YANDEX_SALT", "\"$saltLiteral\"")
    }

    val signingFile = rootProject.file(setting("KEYSTORE_FILE") ?: "release.keystore")
    val storeSecret = setting("KEYSTORE_PASSWORD")
    val alias = setting("KEY_ALIAS")
    val keySecret = setting("KEY_PASSWORD")
    val hasSigning = signingFile.isFile && listOf(storeSecret, alias, keySecret).none { it.isNullOrBlank() }
    val apkSigning = if (hasSigning) {
        signingConfigs.create("personal") {
            storeFile = signingFile
            storePassword = storeSecret
            keyAlias = alias
            keyPassword = keySecret
            enableV1Signing = true
            enableV2Signing = true
        }
    } else {
        signingConfigs.getByName("debug")
    }
    buildTypes.configureEach {
        signingConfig = apkSigning
    }

    buildFeatures.buildConfig = true
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
}

kotlin {
    compilerOptions.jvmTarget = JvmTarget.JVM_1_8
}

dependencies {
    // Retrofit 2.7 and OkHttp 3.13 raised their Android minimum to API 21.
    implementation(libs.retrofit)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
}
