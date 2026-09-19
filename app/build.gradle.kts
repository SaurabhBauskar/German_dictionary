plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "com.langenscheidt.deen"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.langenscheidt.deen"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // One device, one ABI. Bundled SQLite ships a native library per ABI;
        // restricting to arm64-v8a keeps that cost at 0.61 MiB rather than
        // 2.4 MiB for all four. The S25 Ultra is arm64-v8a.
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        debug {
            // The self-test / diagnostics surface is debug-only.
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Sideloaded APKs must be signed. Point this at a real keystore
            // before the first install; a debug-signed release will install
            // but cannot be upgraded in place by a differently-signed build.
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures { compose = true }

    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:data"))
    implementation(project(":core:ui"))
    implementation(project(":core:db"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.vm)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.navigation)
    implementation(libs.androidx.datastore)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.hilt.android)
    implementation(libs.hilt.navigation.compose)
    ksp(libs.hilt.compiler)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}

// ---------------------------------------------------------------------------
// The dictionary asset.
//
// package_db.sh produces build/dictionary.db: checkpointed, journal_mode=DELETE,
// VACUUMed, user_version=1, and verified. This task copies that output into the
// APK's assets. It deliberately does NOT run package_db.sh -- packaging is a
// separate, gated step and should fail loudly on its own terms, not silently
// inside an assemble.
//
// If the file is absent the build still succeeds and the app reports a missing
// asset on the Diagnostics screen, which is the correct behaviour: a build
// failure here would be indistinguishable from a real problem during Gate 0.
// ---------------------------------------------------------------------------
val packagedDb = rootProject.layout.projectDirectory.file("dist/dictionary.db")

val copyDictionaryAsset by tasks.registering(Copy::class) {
    description = "Copies the packaged dictionary.db into app assets."
    group = "build"
    from(packagedDb)
    into(layout.projectDirectory.dir("src/main/assets"))
    onlyIf {
        val present = packagedDb.asFile.exists()
        if (!present) {
            logger.warn(
                "dictionary.db not found at ${packagedDb.asFile}. " +
                "Run ./package_db.sh first, or the app will start with no dictionary."
            )
        }
        present
    }
}

tasks.named("preBuild") { dependsOn(copyDictionaryAsset) }
