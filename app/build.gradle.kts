import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

// Signing material is machine-local and never committed. local.properties is
// gitignored. See "Release signing" at the bottom of this file for the exact
// keytool command -- the keystore is NOT generated automatically, because its
// password is yours to choose and to keep.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val releaseStorePath: String? = localProps.getProperty("release.storeFile")
val hasReleaseKeystore = releaseStorePath != null && rootProject.file(releaseStorePath).exists()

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
        // restricting to arm64-v8a keeps that at 0.61 MiB rather than 2.4 MiB.
        ndk { abiFilters += "arm64-v8a" }
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = rootProject.file(releaseStorePath!!)
                storePassword = localProps.getProperty("release.storePassword")
                keyAlias = localProps.getProperty("release.keyAlias")
                keyPassword = localProps.getProperty("release.keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            // Debug installs as a SEPARATE app from release.
            //
            // Android refuses to replace an installed package with one signed
            // by a different certificate -- it fails and requires an uninstall,
            // which would wipe userdata.db and take the user's bookmarks and
            // flashcards with it. Giving debug its own applicationId means the
            // two can never collide, so that migration simply never happens.
            //
            // Cost: two installed apps, so two extracted copies of the 64.69 MiB
            // dictionary (~180 MiB during development rather than ~90 MiB).
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
            // With no keystore configured, a release build is UNSIGNED and will
            // not install. That is the correct failure: silently falling back to
            // the debug certificate is how the incompatible-signature trap gets
            // set in the first place.
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures { compose = true }

    // Q6: the dictionary asset is generated output and lives in build/, not in
    // src/. src/ stays something only a human writes to, and `clean` actually
    // cleans.
    sourceSets {
        getByName("main") {
            assets.srcDir(layout.buildDirectory.dir("generated/dictionaryAsset"))
        }
    }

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

    // userdata.db only. Whether the DICTIONARY is Room or raw SQLite is still
    // open -- see PLAN section 5.3. Both drivers are present so that decision
    // needs no dependency change.
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // FTS5 comes from here, not from the device. Verified: the 2.7.1 AAR is
    // built with ENABLE_FTS5 and is SQLite 3.50.1.
    implementation(libs.sqlite.bundled)
    implementation(libs.sqlite.ktx)

    implementation(libs.hilt.android)
    implementation(libs.hilt.navigation.compose)
    ksp(libs.hilt.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.room.testing)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}

// ---------------------------------------------------------------------------
// The dictionary asset.
//
// package_db.sh produces dist/dictionary.db: checkpointed, journal_mode=DELETE,
// VACUUMed, user_version=1, verified. This task stages it into build/generated
// so it is picked up as an asset.
//
// It deliberately does NOT run package_db.sh. Packaging is a separate gated
// step that should fail loudly on its own terms, not silently inside an
// assemble. It also warns rather than failing when the file is absent, so a
// missing asset during Gate 0 stays distinguishable from a real build error.
// ---------------------------------------------------------------------------
val packagedDb = rootProject.layout.projectDirectory.file("dist/dictionary.db")

val stageDictionaryAsset by tasks.registering(Copy::class) {
    description = "Stages the packaged dictionary.db as a generated asset."
    group = "build"
    from(packagedDb)
    into(layout.buildDirectory.dir("generated/dictionaryAsset"))
    onlyIf {
        val present = packagedDb.asFile.exists()
        if (!present) {
            logger.warn(
                "dictionary.db not found at ${packagedDb.asFile}. " +
                    "Run ./package_db.sh first, or the app starts with no dictionary."
            )
        }
        present
    }
}

tasks.named("preBuild") { dependsOn(stageDictionaryAsset) }

// ---------------------------------------------------------------------------
// Release signing -- run this ONCE, by hand, then fill in local.properties:
//
//   keytool -genkeypair -v \
//     -keystore german-dictionary-release.jks \
//     -alias german-dictionary -keyalg RSA -keysize 4096 -validity 10000
//
//   # local.properties (gitignored):
//   release.storeFile=german-dictionary-release.jks
//   release.storePassword=<yours>
//   release.keyAlias=german-dictionary
//   release.keyPassword=<yours>
//
// Back the .jks up somewhere durable. Losing it means the installed app can
// never be upgraded in place again -- only uninstalled and reinstalled, which
// destroys userdata.db.
// ---------------------------------------------------------------------------
