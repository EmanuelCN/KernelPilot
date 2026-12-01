import java.util.Properties
import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

// A release uses an explicitly configured signing identity (see docs/BUILD.md).
val keystoreProps = rootProject.file("keystore.properties").takeIf { it.isFile }?.let { file ->
    Properties().apply { file.inputStream().use { load(it) } }
}

fun Properties.signingProperty(name: String): String =
    requireNotNull(getProperty(name)?.takeIf { it.isNotBlank() }) { "Missing $name in keystore.properties" }

android {
    namespace = "io.github.kernelpilot"
    ndkVersion = "28.2.13676358"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "io.github.kernelpilot"
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "1.0.0"
        testInstrumentationRunner = "io.github.kernelpilot.RecordingsInstrumentation"
    }

    signingConfigs {
        if (keystoreProps != null) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.signingProperty("storeFile"))
                storePassword = keystoreProps.signingProperty("storePassword")
                keyAlias = keystoreProps.signingProperty("keyAlias")
                keyPassword = keystoreProps.signingProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        // The worker is an executable PIE installed by PackageManager alongside app libraries.
        jniLibs.useLegacyPackaging = true
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "DebugProbesKt.bin")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion")
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        optIn.addAll(
            "androidx.compose.material3.ExperimentalMaterial3Api",
            "androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
        )
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons.extended)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.viewmodel.navigation3)
    implementation(libs.navigation3.runtime)
    implementation(libs.navigation3.ui)
    implementation(libs.core.ktx)
    implementation(libs.datastore.preferences)
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation(libs.libsu.core)
    implementation(libs.profileinstaller)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}

abstract class BuildMonitorWorker @Inject constructor(
    private val exec: ExecOperations,
) : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val source: RegularFileProperty

    @get:Input
    abstract val toolchainVersion: Property<String>

    @get:Internal
    abstract val ndk: DirectoryProperty

    @get:OutputDirectory
    abstract val libraries: DirectoryProperty

    @TaskAction
    fun compile() {
        val prebuilt = ndk.dir("toolchains/llvm/prebuilt").get().asFile
        val bin = prebuilt.listFiles()?.singleOrNull()?.resolve("bin")
            ?: error("No host LLVM toolchain in the Android NDK at " + prebuilt)
        val clang = bin.resolve("clang++.exe").takeIf { it.isFile } ?: bin.resolve("clang++")
        val targets = mapOf(
            "arm64-v8a" to "aarch64", "armeabi-v7a" to "armv7a",
            "x86" to "i686", "x86_64" to "x86_64",
        )
        for ((abi, target) in targets) {
            val worker = libraries.file("$abi/libkernelpilot_monitor.so").get().asFile
            worker.parentFile.mkdirs()
            exec.exec {
                commandLine(clang, "--target=$target-linux-android24", "-std=c++17", "-O2",
                    "-Wall", "-Wextra", "-Werror", "-fPIE", "-pie", "-static-libstdc++",
                    "-Wl,-z,max-page-size=16384", source.get().asFile, "-o", worker)
            }
        }
    }
}

val buildMonitorWorker = tasks.register<BuildMonitorWorker>("buildMonitorWorker") {
    source.set(layout.projectDirectory.file("src/main/cpp/monitor_worker.cpp"))
    ndk.set(androidComponents.sdkComponents.ndkDirectory)
    toolchainVersion.set(android.ndkVersion)
    libraries.set(layout.buildDirectory.dir("generated/monitorWorker"))
}

androidComponents.onVariants { variant ->
    variant.sources.jniLibs?.addGeneratedSourceDirectory(buildMonitorWorker, BuildMonitorWorker::libraries)
}
