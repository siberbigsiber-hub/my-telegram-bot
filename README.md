# PckApk

Android workspace containing two apps: **PckApk**, which merges Godot PCK files into an Android template APK, and **CrashSniffer**, a root-only diagnostic logger for virtual devices. PckApk can add Mono/C# assemblies to `.mono/assemblies/Release/`; later PCKs replace earlier matching paths.

## Project layout

```text
PckApk/
├── .github/workflows/build.yml
├── settings.gradle.kts
├── build.gradle.kts
├── gradle.properties
├── app/                         # PckApk
│   └── src/main/...
└── crashsniffer/                # CrashSniffer
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        ├── java/com/example/crashsniffer/
        │   ├── MainActivity.kt
        │   └── LoggerService.kt
        └── res/...
```

## Build

Open the project in Android Studio with Android SDK 35 installed and run `./gradlew :app:assembleDebug :crashsniffer:assembleDebug` (or `gradlew.bat` on Windows). GitHub Actions uploads separate `PckApk-debug` and `CrashSniffer-debug` artifacts.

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

## CrashSniffer

CrashSniffer is a separate Android app module (`:crashsniffer`) for rooted virtual devices. It requires the user to grant root access, records logcat to a filtered log and a full unfiltered log, can optionally force-stop and launch the selected app, and attempts to append a matching recent tombstone. It does **not** clear device logs or change logcat buffer sizes. The full log can contain private data from other apps; the app shows a warning before capture, stores the files in its private app directory, and only exports them when the user explicitly shares or copies them. It cannot read tombstones or capture protected logs without working root access.
