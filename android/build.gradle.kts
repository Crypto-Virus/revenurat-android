plugins {
    alias(libs.plugins.android.library)
}

// Apps include this build (includeBuild) and depend on "com.revenurat.kit:android".
group = "com.revenurat.kit"

android {
    namespace = "com.revenurat.kit.android"
    compileSdk = libs.versions.compileSdk.get().toInt()
    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":core"))
    implementation(libs.billing)
    implementation(libs.datastore.preferences)
    implementation(libs.lifecycle.process)
    implementation(libs.coroutines.android)
}
