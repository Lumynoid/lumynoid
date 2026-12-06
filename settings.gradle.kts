pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google {
            content {
                includeGroupByRegex("""androidx(\..*)?""")
                includeGroupByRegex("""com\.android(\..*)?""")
                includeGroupByRegex("""com\.google\.android(\..*)?""")
                includeGroupByRegex("""com\.google\.testing\.platform(\..*)?""")
            }
        }
        mavenCentral()
    }
}

rootProject.name = "lumynoid"

include(":core", ":llm", ":data", ":userland", ":scheduler", ":app")
include(":userland-check")
project(":userland-check").projectDir = file("tools/userland-check")
