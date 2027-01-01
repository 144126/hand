import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Test builds take their keys from local.properties (never committed). Release builds never carry
// a key, so the APK is safe to publish: the app asks for them on first run.
val local = Properties().apply { rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use(::load) }
val keys = listOf("BRAIN_URL", "BRAIN_KEY", "GEMINI_KEY", "PHONIC_KEY", "OWNER")
// F-Droid builds update through F-Droid, so they never download an APK themselves.
val fdroidBuild = project.hasProperty("fdroid")
val signing = Properties().apply { file("${System.getProperty("user.home")}/.config/hand/signing.properties").takeIf { it.exists() }?.inputStream()?.use(::load) }

android {
    namespace = "me.red9.hand"
    compileSdk = 35

    defaultConfig {
        applicationId = "me.red9.hand"
        minSdk = 33
        targetSdk = 35
        versionCode = 11
        versionName = "1.10"
        for (k in keys) buildConfigField("String", k, "\"\"")
        buildConfigField("boolean", "FDROID", "$fdroidBuild")
    }
    signingConfigs {
        if (!signing.isEmpty) create("release") {
            storeFile = file(signing.getProperty("file")); storePassword = signing.getProperty("password")
            keyAlias = signing.getProperty("alias"); keyPassword = signing.getProperty("password")
        }
    }
    buildTypes {
        debug { if (project.hasProperty("real")) signingConfig = signingConfigs.findByName("release") // goes over the installed app on a real phone, nothing is lost
            if (project.hasProperty("mini")) { isMinifyEnabled = true; proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro") } // as small and quick as a release, but with the test hooks
            for (k in keys) buildConfigField("String", k, "\"${local.getProperty(k, "")}\"") }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = true }
    packaging { jniLibs { useLegacyPackaging = true; keepDebugSymbols += "**/*.so" } } // unpacked, so Claude Code can be started from there
    lint { checkReleaseBuilds = false }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
