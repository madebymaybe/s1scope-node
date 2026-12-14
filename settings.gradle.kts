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
rootProject.name = "OlaTelemetryService"
include(":app")

// Shared JVM record-format/protocol code (see ../s1scope-protocol).
includeBuild("../s1scope-protocol")
