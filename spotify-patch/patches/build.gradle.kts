import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    /*
     * Local builds compile and test against `:spotify-patch:revanced-api-stub` so the project
     * works offline without GitHub Packages credentials.
     *
     * To swap to the official ReVanced Patcher v21 artifact (`app.revanced:revanced-patcher:21.0.0`):
     * 1. Add the ReVanced GitHub Packages repository in root `settings.gradle.kts`
     *    (under `dependencyResolutionManagement.repositories`):
     *      maven {
     *          url = uri("https://maven.pkg.github.com/revanced/registry")
     *          credentials {
     *              username = providers.gradleProperty("gpr.user").orNull ?: System.getenv("GITHUB_ACTOR")
     *              password = providers.gradleProperty("gpr.key").orNull ?: System.getenv("GITHUB_TOKEN")
     *          }
     *      }
     * 2. Replace `compileOnly(project(":spotify-patch:revanced-api-stub"))` and
     *    `testImplementation(project(":spotify-patch:revanced-api-stub"))` below with:
     *      compileOnly("app.revanced:revanced-patcher:21.0.0")
     *      testImplementation("app.revanced:revanced-patcher:21.0.0")
     */
    compileOnly(project(":spotify-patch:revanced-api-stub"))
    testImplementation(project(":spotify-patch:revanced-api-stub"))

    implementation(libs.smali.dexlib2)

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.mockk)
}

tasks.test {
    useJUnitPlatform()
}
