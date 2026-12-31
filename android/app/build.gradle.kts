import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// local.properties 의 carnokey.pskHex 값을 읽어 BuildConfig 에 주입합니다.
// 미설정 시 테스트용 기본 키(secrets.example.h 와 동일)로 폴백됩니다.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use(::load)
}
val pskHexFromLocal: String = localProps.getProperty("carnokey.pskHex")?.trim().orEmpty()
val defaultTestPskHex = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
val effectivePskHex = if (pskHexFromLocal.length == 64) pskHexFromLocal else defaultTestPskHex
val usingTestKey = pskHexFromLocal.length != 64

android {
    namespace = "com.carnokey.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.carnokey.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"

        buildConfigField("String", "CARNOKEY_PSK_HEX", "\"$effectivePskHex\"")
        buildConfigField("boolean", "USING_TEST_PSK", "$usingTestKey")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.11.00")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
