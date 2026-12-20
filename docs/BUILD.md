# Build and install

Use JDK 17 or newer and install Android SDK platform `android-37.2`
with SDK Build Tools `37.0.0` and Android NDK `28.2.13676358`. Set `ANDROID_HOME` or set `sdk.dir` in
a local `local.properties` file. The Gradle wrapper and version catalog
pin the toolchain and dependencies. Windows builds use `gradlew.bat`.

```sh
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```

The debug APK is written to
`app/build/outputs/apk/debug/app-debug.apk` and uses the
`io.github.kernelpilot.debug` application ID. Install an APK with
Android's package installer or run `adb install -r <path-to-apk>` with
USB debugging enabled.

## Battery JNI tests

On Linux with a JDK and a C++17 compiler, include the native gauge and
accounting tests in the host suite with the following commands. Without
a host library these tests are skipped.

```sh
battery_lib=$(mktemp -d)
c++ -std=c++17 -O2 -shared -fPIC -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
  app/src/main/cpp/battery_monitor.cpp -o "$battery_lib/libkernelpilot_battery.so"
./gradlew -PbatteryHostLibDir="$battery_lib" :app:testDebugUnitTest
```

## Release signing

For a signed release, create a local `keystore.properties` at the
project root and configure these properties.

```properties
storeFile=release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Relative keystore paths resolve from the project root. Keep the
keystore and properties file out of Git. Use the same signing key as
the installed release for an in-place update.

```sh
./gradlew :app:assembleRelease
apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk
```

The signed release APK uses the `io.github.kernelpilot` application ID.
Without a signing configuration, Gradle produces an unsigned release build.

## Baseline profiles on release installs

Distribute the single signed APK. The release build keeps the AndroidX
profile and metadata in `assets/dexopt/` and embeds the matching ART v015
profile in `assets/art-profile/baseline.prof` before signing. Both come
from the same optimized DEX files.

* Android 15 and later can use the embedded profile during an ordinary
  APK install or update.
* On Android 9 through 14, KernelPilot's updater stages the new APK and
  matching dex metadata in one install session. It uses v010 on Android
  9 through 11 and v015 on Android 12 through 14. Android still asks for
  confirmation. A missing or incompatible profile leaves the normal APK
  installation available.
* Android 7 through 8.1 and older installers that only pass the APK to
  Android rely on AndroidX ProfileInstaller after launch. Compilation can
  wait for background optimization.

The device's ART policy determines whether compilation runs at install
time. On devices with ART Service, check `adb shell pm art dump io.github.kernelpilot`
immediately after installation. Look for `status=speed-profile` and an
install reason on the primary ABI.

## Android API checks

Run `./gradlew :app:lintDebug :app:lintRelease` to check both variants
for API compatibility and other Android lint errors. The release build
alone runs only the vital checks.

## Recording instrumentation

The recording persistence test runs on an Android device or emulator.

```sh
./gradlew :app:connectedDebugAndroidTest
```
