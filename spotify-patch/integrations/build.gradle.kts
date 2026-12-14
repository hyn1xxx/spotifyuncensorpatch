import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import org.gradle.api.attributes.Attribute
import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.shadow)
}

android {
    namespace = "dev.spotifyuncensor.integrations"
    compileSdk = 35

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all {
            it.useJUnitPlatform()
        }
    }
}

dependencies {
    implementation(project(":overlay-core"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    compileOnly(libs.media3.exoplayer)
    compileOnly(libs.media3.datasource.okhttp)
    compileOnly(libs.media3.database)

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.org.json)
    testImplementation(libs.media3.exoplayer)
    testImplementation(libs.media3.datasource.okhttp)
    testImplementation(libs.media3.database)
}

val releaseClassesAttribute = Attribute.of("artifactType", String::class.java)

val relocateIntegrationsJar = tasks.register<ShadowJar>("relocateIntegrationsJar") {
    group = "build"
    description = "Packages release integrations + overlay-core + runtime dependencies with relocated third-party packages."
    dependsOn("assembleRelease", "bundleLibRuntimeToJarRelease")

    archiveBaseName.set("spotify-uncensor-integrations")
    archiveClassifier.set("relocated")
    archiveVersion.set("")

    val bundleJarProvider = layout.buildDirectory.file(
        "intermediates/runtime_library_classes_jar/release/bundleLibRuntimeToJarRelease/classes.jar",
    )
    val projectConfigs = project.configurations
    val runtimeClassJars = project.provider {
        projectConfigs.getByName("releaseRuntimeClasspath").incoming.artifactView {
            attributes {
                attribute(releaseClassesAttribute, "android-classes-jar")
            }
        }.files
    }

    from(bundleJarProvider.map { zipTree(it.asFile) })
    from(runtimeClassJars)

    // Exclude Android framework stubs, multi-release metadata, module descriptors, and signatures.
    exclude(
        "android/**",
        "dalvik/**",
        "java/**",
        "javax/**",
        "META-INF/*.SF",
        "META-INF/*.DSA",
        "META-INF/*.RSA",
        "META-INF/MANIFEST.MF",
        "META-INF/LICENSE*",
        "META-INF/NOTICE*",
        "META-INF/versions/**",
        "**/module-info.class",
    )

    // Relocate all third-party packages into dev.spotifyuncensor.shaded.* to eliminate DEX collisions.
    relocate("kotlinx.coroutines", "dev.spotifyuncensor.shaded.kotlinx.coroutines")
    relocate("_COROUTINE", "dev.spotifyuncensor.shaded._COROUTINE")
    relocate("okhttp3", "dev.spotifyuncensor.shaded.okhttp3")
    relocate("okio", "dev.spotifyuncensor.shaded.okio")
    relocate("kotlin", "dev.spotifyuncensor.shaded.kotlin")
    relocate("androidx.media3", "dev.spotifyuncensor.shaded.androidx.media3")
    relocate("androidx.core", "dev.spotifyuncensor.shaded.androidx.core")
    relocate("androidx.collection", "dev.spotifyuncensor.shaded.androidx.collection")
    relocate("androidx.concurrent", "dev.spotifyuncensor.shaded.androidx.concurrent")
    relocate("androidx.lifecycle", "dev.spotifyuncensor.shaded.androidx.lifecycle")
    relocate("androidx.arch", "dev.spotifyuncensor.shaded.androidx.arch")
    relocate("androidx.annotation", "dev.spotifyuncensor.shaded.androidx.annotation")
    relocate("androidx.versionedparcelable", "dev.spotifyuncensor.shaded.androidx.versionedparcelable")
    relocate("androidx.exifinterface", "dev.spotifyuncensor.shaded.androidx.exifinterface")
    relocate("com.google.common", "dev.spotifyuncensor.shaded.com.google.common")
    relocate("com.google.thirdparty", "dev.spotifyuncensor.shaded.com.google.thirdparty")
    relocate("org.jetbrains.annotations", "dev.spotifyuncensor.shaded.org.jetbrains.annotations")
    relocate("org.intellij", "dev.spotifyuncensor.shaded.org.intellij")

    mergeServiceFiles()
}

val rveDexOutputDir = layout.buildDirectory.dir("rve-dex")

val compileRveDex = tasks.register<Exec>("compileRveDex") {
    group = "build"
    description = "Compiles the relocated integrations JAR into release DEX files via Android SDK d8."
    dependsOn(relocateIntegrationsJar)

    val relocatedJar = relocateIntegrationsJar.flatMap { it.archiveFile }
    inputs.file(relocatedJar)
    outputs.dir(rveDexOutputDir)

    val isWindows = System.getProperty("os.name").lowercase().contains("win")
    val d8Name = if (isWindows) "d8.bat" else "d8"

    fun readLocalSdkDir(): File? {
        val localProps = rootProject.file("local.properties")
        if (!localProps.isFile) return null
        val props = Properties()
        localProps.inputStream().use { props.load(it) }
        return props.getProperty("sdk.dir")?.takeIf { it.isNotBlank() }?.let(::File)
    }

    fun parseNumericParts(name: String): List<Int> =
        Regex("\\d+").findAll(name).map { it.value.toIntOrNull() ?: 0 }.toList()

    fun compareDescByNumericParts(a: File, b: File): Int {
        val pa = parseNumericParts(a.name)
        val pb = parseNumericParts(b.name)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return vb.compareTo(va)
        }
        return b.name.compareTo(a.name)
    }

    fun resolveSdkDir(): File? {
        val candidates = listOfNotNull(
            runCatching { android.sdkDirectory }.getOrNull(),
            System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }?.let(::File),
            System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }?.let(::File),
            readLocalSdkDir(),
            rootProject.file(".toolchain/android-sdk"),
        )
        return candidates.firstOrNull { it.isDirectory }
    }

    fun resolveD8Executable(sdkDir: File): File? {
        val preferred = File(sdkDir, "build-tools/35.0.0/$d8Name")
        if (preferred.isFile) return preferred
        val buildToolsRoot = File(sdkDir, "build-tools")
        return buildToolsRoot.listFiles()
            ?.filter { it.isDirectory }
            ?.sortedWith(::compareDescByNumericParts)
            ?.map { File(it, d8Name) }
            ?.firstOrNull { it.isFile }
    }

    fun resolveAndroidJar(sdkDir: File): File? {
        val preferred = File(sdkDir, "platforms/android-35/android.jar")
        if (preferred.isFile) return preferred
        val platformsRoot = File(sdkDir, "platforms")
        return platformsRoot.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("android-") }
            ?.sortedWith(::compareDescByNumericParts)
            ?.map { File(it, "android.jar") }
            ?.firstOrNull { it.isFile }
    }

    doFirst {
        val sdkDir = resolveSdkDir()
            ?: error("Android SDK not found. Set ANDROID_HOME / ANDROID_SDK_ROOT, configure local.properties sdk.dir, or use .toolchain/android-sdk.")
        val d8Executable = resolveD8Executable(sdkDir)
            ?: error("Missing $d8Name binary under ${File(sdkDir, "build-tools").absolutePath} (install build-tools;35.0.0 or newer).")
        val androidJar = resolveAndroidJar(sdkDir)
            ?: error("Missing android.jar under ${File(sdkDir, "platforms").absolutePath} (install platforms;android-35 or compatible).")

        val outDir = rveDexOutputDir.get().asFile
        if (outDir.exists()) {
            outDir.deleteRecursively()
        }
        outDir.mkdirs()

        val argsList = listOf(
            "--release",
            "--min-api",
            "26",
            "--lib",
            androidJar.absolutePath,
            "--output",
            outDir.absolutePath,
            relocatedJar.get().asFile.absolutePath,
        )
        if (isWindows) {
            commandLine(listOf("cmd", "/c", d8Executable.absolutePath) + argsList)
        } else {
            commandLine(listOf(d8Executable.absolutePath) + argsList)
        }
    }
}

tasks.register<Zip>("packageRveDex") {
    group = "build"
    description = "Packages compiled RVE DEX bytecode into build/libs/spotify-uncensor.rve."
    dependsOn(relocateIntegrationsJar, compileRveDex)

    from(rveDexOutputDir)
    include("classes*.dex")
    archiveFileName.set("spotify-uncensor.rve")
    destinationDirectory.set(layout.buildDirectory.dir("libs"))
}
