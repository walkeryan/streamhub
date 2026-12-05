pluginManagement {
    includeBuild("build-logic")
    repositories {
        google()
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

rootProject.name = "streamhub-tv"

include(":app")
include(":core:ui", ":core:data", ":core:player")
// Browsing is the web app, shown by the shell (app), or natively (feature:browse) when "Native browsing" is on.
include(":feature:onboarding", ":feature:player", ":feature:browse")
