// Pure JVM on purpose. GermanText (Rule 1) and StableKey (ADR-001) are plain
// data with no Android dependency, so the tests that matter most run fastest.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    testImplementation(libs.junit)
    // Data-contract tests run against the real dictionary.db on the desktop;
    // xerial's build bundles FTS5. See PLAN section 6.2.
    testImplementation(libs.sqlite.jdbc)
}
