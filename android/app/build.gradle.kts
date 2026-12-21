import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.gms.google-services")
}

val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val hasReleaseKeystore = keystoreProps.getProperty("storeFile") != null

fun prop(name: String, default: String): String =
    (project.findProperty(name) as String?)?.trim()?.takeIf { it.isNotEmpty() } ?: default

// Escape for BuildConfig string literals.
fun q(v: String): String = "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "dev.pocketfinder"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.pocketfinder"
        minSdk = 26
        targetSdk = 36
        versionCode = 5
        versionName = "1.0.4"

        buildConfigField("String", "PF_BACKEND_URL", q(prop("PF_BACKEND_URL", "https://pocketfinder.example.com")))
        buildConfigField("String", "PF_COMMAND_PUBKEY_B64", q(prop("PF_COMMAND_PUBKEY_B64", "")))
        buildConfigField("String", "PF_ACQUIRE_TIMEOUT_MS", q(prop("PF_ACQUIRE_TIMEOUT_MS", "30000")))
        buildConfigField("String", "PF_TARGET_ACCURACY_M", q(prop("PF_TARGET_ACCURACY_M", "10")))
        buildConfigField("String", "PF_MAX_FIX_AGE_MS", q(prop("PF_MAX_FIX_AGE_MS", "600000")))
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // Size: remove unused code + resources.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Sign with the private release key when configured, else the debug key so
            // a local release build is still installable for measurement/testing.
            signingConfig = if (hasReleaseKeystore) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
            isDebuggable = false
        }
        debug {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        buildConfig = true
        // No Compose, no ViewBinding, no DataBinding, no BuildConfig extras.
    }

    dependenciesInfo {
        // Do not embed the (bloat) dependency metadata block in the APK.
        includeInApk = false
        includeInBundle = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/*.kotlin_module",
                "META-INF/*.version",
                "META-INF/*.properties",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "kotlin/**",
                "DebugProbesKt.bin"
            )
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    // Only what the app actually calls:
    //  - firebase-messaging: push delivery (pulls firebase-common/installations, play-services-cloud-messaging)
    //  - play-services-location: Fused Location Provider
    implementation("com.google.firebase:firebase-messaging:24.1.2")
    implementation("com.google.android.gms:play-services-location:21.4.0")
}
