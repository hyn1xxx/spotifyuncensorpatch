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
        gradlePluginPortal()
    }
}

rootProject.name = "spotify-uncensor"

val optionalModules = listOf(
    ":overlay-core" to "overlay-core",
    ":test-harness" to "test-harness",
    ":spotify-patch:revanced-api-stub" to "spotify-patch/revanced-api-stub",
    ":spotify-patch:patches" to "spotify-patch/patches",
    ":spotify-patch:integrations" to "spotify-patch/integrations",
    ":spotify-patch:apk-patcher-cli" to "spotify-patch/apk-patcher-cli"
)

for ((projectPath, dirPath) in optionalModules) {
    if (file("$dirPath/build.gradle.kts").exists()) {
        include(projectPath)
    }
}
