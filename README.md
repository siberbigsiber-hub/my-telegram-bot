# PckApk

Android workspace containing two apps: **PckApk**, which extracts Godot PCK/EXE resources directly into an Android template APK, and **CrashSniffer**, a root-only diagnostic logger for virtual devices. PckApk can add Mono/C# assemblies to `.mono/assemblies/Release/`; later packs replace earlier matching paths.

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
2. Select multiple `.pck` or `.exe` files, or a folder containing packs. Reorder entries if needed; later packs replace earlier files with matching paths.
3. Optionally select the game's `Game_DLLs` folder. Select the Android `monodroid` folder; it is required and must contain `Mono.Android.dll` (copy it from `bcl/godot_android_ext` if needed).
4. Build and sign. The APK is saved to the Android `Download` folder.
5. Choose **Install application** to launch Android's package installer.

The APK is rewritten and then signed with a key stored in this app's AndroidKeyStore. Its signing identity is different from the original template; installed copies signed by another key cannot be updated in place. Clearing app data or uninstalling PckApk may make this locally generated signing key unavailable.

## Compatibility notes

- The selected APK must be a valid Godot Android template from the same Godot version used to export the game. The tool does not change the app package ID, binary manifest, SDK declarations, or game permissions.
- Compatible, unencrypted PCK formats 1–3 are extracted into `assets/`, preserving paths such as `.import` and `.mono`. Embedded Windows executables are supported when their final 12-byte footer contains the PCK size and `GDPC` magic. Every extracted file is verified against its indexed MD5; the build fails on a mismatch.
- All `assets/` ZIP entries are stored without compression and aligned to 4 bytes; native `.so` entries retain 16 KiB alignment. The resulting APK is signed with APK Signature Schemes v1, v2, and v3.
- Encrypted and sparse PCKs are rejected. `assets/project.binary` must exist after extraction, and builds above 64,000 ZIP entries are rejected for safety.
- DLLs from the selected `Game_DLLs` folder and extracted `.mono/assemblies/Release/` resources are flattened into `assets/.mono/assemblies/Release/`. All DLLs in `monodroid` are added, with its same-named DLLs taking precedence. This does not make desktop-only C# assemblies Android-compatible.
- This does not make a desktop-only Godot project mobile-compatible. Mobile export settings, platform-specific assets, and touch controls may still be needed.

## CrashSniffer

CrashSniffer is a separate Android app module (`:crashsniffer`) for rooted virtual devices. It requires the user to grant root access, records logcat to a filtered log and a full unfiltered log, can optionally force-stop and launch the selected app, and attempts to append a matching recent tombstone. It does **not** clear device logs or change logcat buffer sizes. The full log can contain private data from other apps; the app shows a warning before capture, stores the files in its private app directory, and only exports them when the user explicitly shares or copies them. It cannot read tombstones or capture protected logs without working root access.
