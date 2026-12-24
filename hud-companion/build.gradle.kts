plugins {
    id("com.android.application")
}

android {
    namespace = "com.carlink.hudcompanion"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.<OWNERAPPID>.carplayfull.hud"
        minSdk = 29
        targetSdk = 36
        versionCode = 3
        versionName = "1.2"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":cluster-icons"))
}
