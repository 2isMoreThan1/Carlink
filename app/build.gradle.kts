plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jlleitschuh.gradle.ktlint")
    id("io.gitlab.arturbosch.detekt")
    id("com.google.gms.google-services")
    id("com.google.firebase.crashlytics")
}

android {
    namespace = "com.carlink"
    compileSdk = 36
    useLibrary("android.car", false)

    // Owner identity for the cluster icon ContentProvider hook (issue #6).
    // A FORK changes ONLY ownerApplicationId below — applicationId and the play-flavor
    // cluster icon authority both follow it automatically.
    val ownerApplicationId = "com.<OWNERAPPID>.carplayfull"
    val gmClusterIconAuthority =
        "com.google.android.apps.automotive.templates.host.ClusterIconContentProvider"

// ###############################################
// ###############################################
// ###############################################

    defaultConfig {
        applicationId = ownerApplicationId
        minSdk = 29
        targetSdk = 36
        versionCode = 199
        versionName = "1.0.0"

// ###############################################
// ###############################################
// ###############################################

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    // GM Info 3.7 reads custom maneuver artwork via this provider. A sideload build
    // owns the GM authority directly. A Play build can use the separate HUD companion
    // unless it already owns the GM authority, as zeno.carlink does.
    flavorDimensions += "distribution"

    productFlavors {
        create("sideload") {
            dimension = "distribution"
            manifestPlaceholders["clusterIconAuthority"] = gmClusterIconAuthority
        }
        create("play") {
            dimension = "distribution"
            manifestPlaceholders["clusterIconAuthority"] =
                if (ownerApplicationId == "zeno.carlink") {
                    gmClusterIconAuthority
                } else {
                    "$ownerApplicationId.ClusterIconContentProvider"
                }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true // Enable BuildConfig generation for debug checks
        aidl = true // INaviVideoSink / INaviVideoSource for ClusterHomeDisplay AltVideo (0x2C)
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    lint {
        // Suppress DiscouragedApi warning for scheduleAtFixedRate usage.
        // Tested alternatives (coroutines, scheduleWithFixedDelay) caused issues
        // with microphone timing - Timer.scheduleAtFixedRate works reliably.
        // See documents/revisions.txt [19], [21] for history.
        disable += "DiscouragedApi"
        disable += "Instantiatable" // CarAppActivity from app-automotive AAR — false positive
        disable += "InvalidUsesTagAttribute" // "navigation" is valid for Car App Library nav apps
    }
}

// Drop playDebug — Play Console rejects debuggable bundles, and there is no
// reason to build/install/run a debug variant tied to the play flavor. Result:
// Build Variants panel and the Generate Signed Bundle / APK wizard show only
// sideloadDebug, sideloadRelease, playRelease.
androidComponents {
    beforeVariants(selector().withName("playDebug")) { variant ->
        variant.enable = false
    }
}

// Kotlin compiler: report deprecations and unchecked casts as warnings
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        freeCompilerArgs.addAll("-opt-in=kotlin.RequiresOptIn")
        allWarningsAsErrors.set(false) // report but don't fail — tighten later
    }
}

ktlint {
    android.set(true)
    outputToConsole.set(true)
    ignoreFailures.set(true) // report only on first run — fix incrementally
}

detekt {
    // Use the bundled rules so this runs on a fresh checkout.
    ignoreFailures = true // report existing findings without failing the build
}

dependencies {
    implementation(project(":cluster-icons"))

    // Kotlin
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // AndroidX Core
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.fragment:fragment-ktx:1.9.0")

    // DataStore for preferences persistence
    implementation("androidx.datastore:datastore-preferences:1.2.1")

    // DocumentFile for SAF file operations (capture recording)
    implementation("androidx.documentfile:documentfile:1.1.0")

    // Compose BOM
    implementation(platform("androidx.compose:compose-bom:2026.03.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // MediaSession for AAOS integration — Media3 1.10.0 (latest stable, 2026-03-26).
    // media3-session supersedes legacy androidx.media:media (MediaSessionCompat, deprecated
    // in androidx.media 1.8.0-alpha01). GM AAOS observers use platform android.media.session.*
    // APIs which Media3 auto-registers under the hood for backwards compatibility, so the
    // GMCarMediaService → ClusterService → cluster pipeline keeps working.
    // media3-common provides Player / SimpleBasePlayer / MediaItem / MediaMetadata.
    // media3-exoplayer is intentionally NOT included: this app does not decode/play audio
    // locally — the connected phone plays over USB; we only mirror metadata + forward commands.
    val media3Version = "1.10.0"
    implementation("androidx.media3:media3-session:$media3Version")
    implementation("androidx.media3:media3-common:$media3Version")

    // Car App Library for AAOS cluster navigation (Templates Host)
    implementation("androidx.car.app:app:1.7.0")
    implementation("androidx.car.app:app-automotive:1.7.0")

    // Firebase
    implementation(platform("com.google.firebase:firebase-bom:34.19.0"))
    implementation("com.google.firebase:firebase-crashlytics")
    implementation("com.google.firebase:firebase-analytics")

    // JVM unit tests (Robolectric-based)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.7.0")

    // Compose preview tooling for debug builds
    debugImplementation("androidx.compose.ui:ui-tooling")
}
