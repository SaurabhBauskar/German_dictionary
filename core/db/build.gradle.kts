plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "com.langenscheidt.deen.core.db"
    compileSdk = 35

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core:model"))

    // userdata.db only. Whether the DICTIONARY is Room or raw SQLite is
    // decided by the Gate 0.2 spike -- see PLAN section 5.3. Both drivers are
    // present so that decision can be made without a dependency change.
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // FTS5 comes from here, not from the device. Verified: the 2.7.1 AAR is
    // built with ENABLE_FTS5 and is SQLite 3.50.1.
    implementation(libs.sqlite.bundled)
    implementation(libs.sqlite.ktx)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    testImplementation(libs.room.testing)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
}
