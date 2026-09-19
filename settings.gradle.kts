// Module layout follows docs/PLAN-phases-3-8.md section 2.1.
//
// Four library modules is heavier than a one-person app needs, with one
// justification: :core:ui compiles without :app, which is what makes the
// Rule 1 test (every German word tappable) cheap to run on the JVM.
// Do not split further.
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
include(":core:db")
include(":core:data")
include(":core:ui")
