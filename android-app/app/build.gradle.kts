import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) {
        f.inputStream().use { load(it) }
    }
}

val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) {
        f.inputStream().use { load(it) }
    }
}

val cleanReleaseDefaults = project.hasProperty("cleanRelease")

fun prop(key: String, fallback: String): String {
    if (cleanReleaseDefaults) return fallback
    return (localProps.getProperty(key) ?: fallback)
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
}

android {
    namespace = "com.snapquiz.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.snapquiz.app"
        minSdk = 29
        targetSdk = 35
        versionCode = 11
        versionName = "1.5.1"

        buildConfigField("String", "DEFAULT_SERVER_URL", "\"${prop("snapquiz.defaultUrl", "http://YOUR_SERVER_IP:18765")}\"")
        buildConfigField("String", "DEFAULT_API_TOKEN", "\"${prop("snapquiz.defaultToken", "")}\"")
        buildConfigField("String", "DEFAULT_MODEL", "\"${prop("snapquiz.defaultModel", "gemini-4-neon-medium")}\"")
        buildConfigField("String", "DEFAULT_BRIDGE_GROUP", "\"${prop("snapquiz.defaultBridgeGroup", "")}\"")
        buildConfigField("String", "DEFAULT_BRIDGE_MODE", "\"${prop("snapquiz.defaultBridgeMode", "append")}\"")
    }

    signingConfigs {
        create("release") {
            val sf = keystoreProps.getProperty("storeFile")
            if (!sf.isNullOrBlank()) {
                storeFile = rootProject.file(sf)
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            val relSigning = signingConfigs.getByName("release")
            if (relSigning.storeFile?.exists() == true) {
                signingConfig = relSigning
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
        buildConfig = true
    }

    lint {
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
