pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
    }
}
@Suppress("UnstableApiUsage")
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()

        // ApkSignerCompat (Adevium) and other GitHub-hosted artifacts.
        maven {
            url = uri("https://jitpack.io")
        }
    }
}
rootProject.name = "AlchemiconForge"
include(":app")
