// Root build file. Plugins are declared here and applied in the modules.
//
// kotlin-android is deliberately ABSENT: :app uses AGP 9's built-in Kotlin, and
// applying the kotlin-android plugin alongside it is rejected outright. See the
// constraint matrix at the top of gradle/libs.versions.toml.
// android-library is absent because no library module exists -- :core:model is
// a pure kotlin-jvm module.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.jvm)          apply false
    alias(libs.plugins.kotlin.compose)      apply false
    alias(libs.plugins.ksp)                 apply false
    alias(libs.plugins.hilt)                apply false
}
