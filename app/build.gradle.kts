import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun localProp(key: String): String =
    (localProps.getProperty(key) ?: "").replace("\\", "\\\\").replace("\"", "\\\"")

android {
    namespace = "dev.takt.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.takt.app"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"

        buildConfigField("String", "DEFAULT_SCALE_NAME", "\"${localProp("takt.scale.name")}\"")
        buildConfigField("String", "DEFAULT_SCALE_MAC", "\"${localProp("takt.scale.mac")}\"")
        buildConfigField("String", "DEFAULT_SCALE_BIND_KEY", "\"${localProp("takt.scale.bindkey")}\"")
        buildConfigField("String", "DEFAULT_SCALE_LOGIN_TOKEN", "\"${localProp("takt.scale.token")}\"")
        buildConfigField("String", "DEFAULT_REDMI_NAME", "\"${localProp("takt.redmi.name")}\"")
        buildConfigField("String", "DEFAULT_REDMI_MAC", "\"${localProp("takt.redmi.mac")}\"")
        buildConfigField("String", "DEFAULT_REDMI_AUTH_KEY", "\"${localProp("takt.redmi.authkey")}\"")
        buildConfigField("String", "DEFAULT_OMRON_NAME", "\"${localProp("takt.omron.name")}\"")
        buildConfigField("String", "DEFAULT_OMRON_MAC", "\"${localProp("takt.omron.mac")}\"")
        buildConfigField("String", "DEFAULT_OMRON_KEY", "\"${localProp("takt.omron.key")}\"")
        buildConfigField("String", "DEFAULT_WEATHER_CITY", "\"${localProp("takt.weather.city")}\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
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

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.01.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.10.0")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:2.8.6")

    // Coroutines & Serialization
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // Room local-first SQLite database
    val roomVersion = "2.6.1"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // Encrypted local preferences (API keys & device auth keys)
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // Networking for DeepSeek / OpenAI / Claude / Gemini APIs
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // BouncyCastle for Xiaomi AES-128-CCM (32-bit MAC) auth & V1 BLE encryption
    implementation("org.bouncycastle:bcprov-jdk18on:1.79")

    // Unit testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
