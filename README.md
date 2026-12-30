# PckApk

Android app that merges one or more Godot PCK files into a selected Godot Android template APK, can add Godot Mono/C# assemblies to `.mono/assemblies/Release/`, writes an `assets/_cl_` command-line file containing `--main-pack`, and signs the result with a locally generated AndroidKeyStore key. Later packs in the list replace earlier files with matching paths.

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
        │   ├── ApkBuilder.kt
        │   ├── PckMerger.kt
        │   └── MonoAssemblies.kt
        └── res/
            ├── layout/activity_main.xml
            ├── values/
            └── values-night/
```

## Build

Open the project in Android Studio with Android SDK 35 installed and run `./gradlew :app:assembleDebug` (or `gradlew.bat :app:assembleDebug` on Windows). The GitHub Actions workflow also builds the debug APK and publishes it as the `PckApk-debug` artifact.

## Use

1. Select the matching Godot Android template APK.
2. Select multiple `.pck` files or a folder of packs. Reorder entries if needed; later packs replace earlier files with matching paths.
3. Optionally select the game's Mono data folder and the Android `monodroid` BCL folder. The latter is recommended for C# games.
4. Build and sign. The APK is saved to the Android `Download` folder.
5. Choose **Install application** to launch Android's package installer.

The APK is rewritten and then signed with a key stored in this app's AndroidKeyStore. Its signing identity is different from the original template; installed copies signed by another key cannot be updated in place. Clearing app data or uninstalling PckApk may make this locally generated signing key unavailable.

## Compatibility notes

- The selected APK must be a valid Godot Android template from the same Godot version used to export the game.
- The tool merges compatible, unencrypted PCK formats 1–3, then writes the merged archive as `assets/main.pck` and supplies `--main-pack` through `assets/_cl_`. It does not change the app package ID, binary manifest, SDK declarations, or game permissions.
- ZIP entries that were stored remain stored. Their data alignment is maintained at 4 bytes, or 16 KiB for native `.so` files; the resulting APK is signed with APK Signature Schemes v1, v2, and v3.
- Encrypted, sparse, mixed-format, and mixed Godot-major PCK sets are rejected rather than silently altered.
- Mono support expects `GodotSharp.dll` and `mscorlib.dll`; the selected Android BCL folder must include `mscorlib.dll`. `Mono.Android.dll` is recommended and a warning is shown if it is absent. This does not make desktop-only C# assemblies Android-compatible.
- This does not make a desktop-only Godot project mobile-compatible. Mobile export settings, platform-specific assets, and touch controls may still be needed.
