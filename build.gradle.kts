plugins {
    alias(libs.plugins.android.library) apply false
    // Declared here so AGP's built-in Kotlin uses this KGP instead of its bundled one.
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
