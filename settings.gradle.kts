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
        google()
        mavenCentral()
    }
}

rootProject.name = "QunCang"

include(
    ":app",
    ":core-telegram-api",
    ":core-telegram-tdlib",
    ":tdlib-runtime",
    ":core-integrity",
    ":core-jobs",
    ":core-storage",
    ":core-export",
)
