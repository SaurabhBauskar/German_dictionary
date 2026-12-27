// The read-only dictionary data source. Pure Kotlin/JVM on purpose.
//
// Split out of :app for one concrete payoff: its tests run on the desktop
// against the REAL packaged dictionary.db - search ranking, the 82-way
// resolution of "ging", suppressed-entry exclusion - with no device, emulator
// or Robolectric. androidx.sqlite is Kotlin Multiplatform, so the same code
// runs on the bundled driver's -jvm variant here and its -android variant in
// the app; Gradle module metadata picks the right one for each consumer.
//
// Decision 2: this is raw androidx.sqlite, NOT Room. See Claude.md.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// Tests run against the PACKAGED copy that package_db.sh writes to dist/, not
// the working database: it is what actually ships (journal_mode=DELETE,
// user_version=1, VACUUMed). They skip when it is absent.
tasks.withType<Test>().configureEach {
    systemProperty("dictionary.packaged", rootProject.file("dist/dictionary.db").absolutePath)
    // RelinkTest builds small dictionaries of its own from the real schema.
    val schema = rootProject.file("schema.sql")
    inputs.file(schema)
    systemProperty("dictionary.schema", schema.absolutePath)
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = true
    }
}

dependencies {
    api(project(":core:model"))
    implementation(libs.sqlite.bundled)

    testImplementation(libs.junit)
}
