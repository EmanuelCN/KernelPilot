import java.io.OutputStream
import java.util.Properties
import java.util.zip.ZipFile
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
        versionCode = 7
        versionName = "1.5.1"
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

// Host JNI tests can load a local build without packaging it for Android.
providers.gradleProperty("batteryHostLibDir").orNull?.let { dir ->
    val library = file(dir).resolve(System.mapLibraryName("kernelpilot_battery"))
    tasks.withType<Test>().configureEach {
        inputs.file(library)
        systemProperty("java.library.path", library.parent)
        systemProperty("kernelpilot.test.batteryJni", "true")
    }
}

abstract class BuildNative @Inject constructor(
    private val exec: ExecOperations,
) : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val source: RegularFileProperty

    @get:Input
    abstract val binaryName: Property<String>

    @get:Input
    abstract val extraArgs: ListProperty<String>

    @get:Input
    abstract val toolchainVersion: Property<String>

    @get:Internal
    abstract val ndk: DirectoryProperty

    @get:OutputDirectory
    abstract val libraries: DirectoryProperty

    @TaskAction
    fun compile() {
        val prebuilt = ndk.dir("toolchains/llvm/prebuilt").get().asFile
        val hostDir = prebuilt.listFiles()?.singleOrNull()
            ?: error("No host LLVM toolchain in the Android NDK at " + prebuilt)
        val bin = hostDir.resolve("bin")
        val ndkClang = bin.resolve("clang++.exe").takeIf { it.isFile } ?: bin.resolve("clang++")
        val useNdkClang = runCatching {
            exec.exec {
                commandLine(ndkClang, "--version")
                isIgnoreExitValue = true
                standardOutput = OutputStream.nullOutputStream()
                errorOutput = OutputStream.nullOutputStream()
            }.exitValue == 0
        }.getOrDefault(false)
        val sysroot = hostDir.resolve("sysroot")
        val resourceDir = hostDir.resolve("lib/clang").listFiles()?.firstOrNull { it.isDirectory }
        val systemClang = File("/usr/bin/clang++")
        val targets = mapOf(
            "arm64-v8a" to "aarch64", "armeabi-v7a" to "armv7a",
            "x86" to "i686", "x86_64" to "x86_64",
        )
        val outputName = binaryName.get()
        val extras = extraArgs.get()
        for ((abi, target) in targets) {
            val out = libraries.file("$abi/$outputName").get().asFile
            out.parentFile.mkdirs()
            val args = ArrayList<Any>()
            if (useNdkClang) {
                args.add(ndkClang)
            } else {
                check(systemClang.isFile && resourceDir != null) {
                    "NDK clang++ cannot execute in this environment and no fallback /usr/bin/clang++ was found"
                }
                args.addAll(listOf(
                    systemClang,
                    "--sysroot=${sysroot.absolutePath}",
                    "-isystem", sysroot.resolve("usr/include/c++/v1").absolutePath,
                    "-resource-dir", resourceDir.absolutePath,
                    "-fuse-ld=lld",
                    "-stdlib=libc++",
                ))
            }
            args.addAll(listOf(
                "--target=$target-linux-android24", "-std=c++17", "-O2",
                "-Wall", "-Wextra", "-Werror", "-static-libstdc++",
                "-Wl,-z,max-page-size=16384", source.get().asFile,
            ))
            if ("-shared" !in extras) args.addAll(listOf("-fPIE", "-pie"))
            args.addAll(extras)
            args.addAll(listOf("-o", out))
            exec.exec { commandLine(args) }
        }
    }
}

val buildBatteryMonitor = tasks.register<BuildNative>("buildBatteryMonitor") {
    source.set(layout.projectDirectory.file("src/main/cpp/battery_monitor.cpp"))
    binaryName.set("libkernelpilot_battery.so")
    extraArgs.set(listOf("-fPIC", "-shared", "-fvisibility=hidden", "-fno-exceptions", "-fno-rtti"))
    ndk.set(androidComponents.sdkComponents.ndkDirectory)
    toolchainVersion.set(android.ndkVersion)
    libraries.set(layout.buildDirectory.dir("generated/batteryMonitor"))
}

val buildMonitorWorker = tasks.register<BuildNative>("buildMonitorWorker") {
    source.set(layout.projectDirectory.file("src/main/cpp/monitor_worker.cpp"))
    binaryName.set("libkernelpilot_monitor.so")
    extraArgs.set(emptyList())
    ndk.set(androidComponents.sdkComponents.ndkDirectory)
    toolchainVersion.set(android.ndkVersion)
    libraries.set(layout.buildDirectory.dir("generated/monitorWorker"))
}

val buildBootctlHelper = tasks.register<BuildNative>("buildBootctlHelper") {
    source.set(layout.projectDirectory.file("src/main/cpp/bootctl_aidl.cpp"))
    binaryName.set("libkernelpilot_bootctl.so")
    extraArgs.set(listOf("-ldl"))
    ndk.set(androidComponents.sdkComponents.ndkDirectory)
    toolchainVersion.set(android.ndkVersion)
    libraries.set(layout.buildDirectory.dir("generated/bootctlHelper"))
}

val buildGedHelper = tasks.register<BuildNative>("buildGedHelper") {
    source.set(layout.projectDirectory.file("src/main/cpp/ged_ioctl.cpp"))
    binaryName.set("libkernelpilot_ged.so")
    extraArgs.set(emptyList())
    ndk.set(androidComponents.sdkComponents.ndkDirectory)
    toolchainVersion.set(android.ndkVersion)
    libraries.set(layout.buildDirectory.dir("generated/gedHelper"))
}

androidComponents.onVariants { variant ->
    variant.sources.jniLibs?.addGeneratedSourceDirectory(buildBatteryMonitor, BuildNative::libraries)
    variant.sources.jniLibs?.addGeneratedSourceDirectory(buildMonitorWorker, BuildNative::libraries)
    variant.sources.jniLibs?.addGeneratedSourceDirectory(buildBootctlHelper, BuildNative::libraries)
    variant.sources.jniLibs?.addGeneratedSourceDirectory(buildGedHelper, BuildNative::libraries)
}

// AGP packages the AndroidX profile in assets/dexopt and generates device-specific
// dex metadata from the same optimized DEX files. Also embed the Android 12+ profile
// where ART can find it during a standalone APK install.
@CacheableTask
abstract class EmbedArtProfile : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val profileOutputs: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val assets: DirectoryProperty

    @TaskAction
    fun embed() {
        val profile = profileOutputs.asFileTree.files.filter { it.extension == "dm" }.mapNotNull { dm ->
            ZipFile(dm).use { zip ->
                val entry = zip.getEntry("primary.prof") ?: return@use null
                zip.getInputStream(entry).use { it.readBytes() }.takeIf { bytes ->
                    bytes.size > 8 && String(bytes, 0, 8, Charsets.US_ASCII) == "pro\u0000015\u0000"
                }
            }
        }.singleOrNull() ?: error("Expected one ART v015 baseline profile in AGP dex metadata")

        val output = assets.file("art-profile/baseline.prof").get().asFile
        output.parentFile.mkdirs()
        output.writeBytes(profile)
    }
}

androidComponents.onVariants(androidComponents.selector().withBuildType("release")) { variant ->
    val variantName = variant.name.replaceFirstChar { it.uppercase() }
    val embed = tasks.register<EmbedArtProfile>("embed${variantName}ArtProfile") {
        profileOutputs.from(tasks.named("compile${variantName}ArtProfile"))
    }
    variant.sources.assets?.addGeneratedSourceDirectory(embed, EmbedArtProfile::assets)
}
