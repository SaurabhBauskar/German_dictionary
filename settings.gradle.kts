// Two modules, not five.
//
// docs/PLAN-phases-3-8.md section 2.1 specified :app plus four core modules.
// That was over-engineered and is deliberately overruled here -- see the
// Amendment in that section. Three of the four (db, data, ui) had no stated
// benefit that survived scrutiny: Rule 1 is enforced by the GermanText value
// class, which works inside one module, so the boundary was not what made it
// structural.
//
// :core:model stays, for a concrete reason: it is pure Kotlin/JVM, so the
// normalizeHeadword-parity tests -- the load-bearing contract in this whole
// project -- run with no Android toolchain at all.
//
// Split further when there is code that justifies a seam, not before.
pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "GermanDictionary"

include(":app")
include(":core:model")
// Read-only dictionary data source. Split out because its tests run on the
// JVM against the real packaged database - see its build file.
include(":core:dictionary")
