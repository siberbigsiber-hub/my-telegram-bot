# PckApk

Android app that embeds a selected Godot PCK into a selected Godot Android template APK, writes an `assets/_cl_` command-line file containing `--main-pack`, and signs the result with a locally generated AndroidKeyStore key.

## Project layout

```text
PckApk/
├── .github/workflows/build.yml
├── settings.gradle.kts
├── build.gradle.kts
├── gradle.properties
└── app/
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        ├── java/com/example/pckapk/
        │   ├── MainActivity.kt
        │   └── ApkBuilder.kt
        └── res/
            ├── layout/activity_main.xml
            └── values/
```

## Build

Open the project in Android Studio with Android SDK 35 installed and run `./gradlew :app:assembleDebug` (or `gradlew.bat :app:assembleDebug` on Windows). The GitHub Actions workflow also builds the debug APK and publishes it as the `PckApk-debug` artifact.

## Use

1. Select the matching Godot Android template APK and the main `.pck`.
2. Select an output location and wait for signing to finish.
3. Install the resulting APK on a test device.

The APK is rewritten and then signed with a key stored in this app's AndroidKeyStore. Its signing identity is different from the original template; installed copies signed by another key cannot be updated in place. Clearing app data or uninstalling PckApk may make this locally generated signing key unavailable.

## Compatibility notes

- The selected APK must be a valid Godot Android template from the same Godot version used to export the game.
- The tool writes `assets/main.pck` and `assets/_cl_` with `--main-pack` arguments. It does not change the app package ID, binary manifest, SDK declarations, or game permissions.
- ZIP entries that were stored remain stored. Their data alignment is maintained at 4 bytes, or 16 bytes for native `.so` files; the resulting APK is signed with APK Signature Schemes v1, v2, and v3.
- Additional sidecar packs are not added; the UI selects one main pack.
- This does not make a desktop-only Godot project mobile-compatible. Mobile export settings, platform-specific assets, and touch controls may still be needed.
