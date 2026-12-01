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

## Android API checks

Use `./gradlew :app:lintDebug` to check API compatibility. It reports
the API 26 process call in the ADB battery-statistics fallback. See
[Battery monitoring and attribution][battery] for the current limits.

[battery]: KERNEL_COMPATIBILITY.md#battery-monitoring-and-attribution

## Recording instrumentation

The recording persistence test runs on an Android device or emulator.

```sh
./gradlew :app:connectedDebugAndroidTest
```
