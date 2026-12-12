<div align="center">

<br />

<img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher_round.png" alt="XR Patcher Logo" width="104" height="104" />

# XR Patcher

**On-device Android APK patcher for OpenXR support, optical hand tracking, gyroscope head tracking, and curved split-screen VR optics.**

<p>
  <img src="https://img.shields.io/badge/Platform-Android%207.0%2B%20(API%2024--36)-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Android API 24-36" />
  <img src="https://img.shields.io/badge/Kotlin-2.x-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white" alt="Kotlin" />
  <img src="https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4?style=for-the-badge&logo=jetpackcompose&logoColor=white" alt="Jetpack Compose" />
  <img src="https://img.shields.io/badge/OpenXR-VR%20Bridge-000000?style=for-the-badge&logo=openxr&logoColor=white" alt="OpenXR" />
  <img src="https://img.shields.io/badge/APK%20Signer-v1%20%2B%20v2%20RSA--2048-2B5C8F?style=for-the-badge&logo=letsencrypt&logoColor=white" alt="APK v1+v2 Signer" />
</p>

<!-- Interactive Quick-Jump Navigation Buttons -->
<p>
  <a href="#-features"><img src="https://img.shields.io/badge/Features-2B5C8F?style=flat-square&logo=sparkles&logoColor=white" alt="Features" /></a>
  <a href="#-patching-pipeline"><img src="https://img.shields.io/badge/Pipeline-2F7377?style=flat-square&logo=blueprint&logoColor=white" alt="Pipeline" /></a>
  <a href="#-vr-optics--preview"><img src="https://img.shields.io/badge/VR%20Optics-2E7D5B?style=flat-square&logo=oculus&logoColor=white" alt="VR Optics" /></a>
  <a href="#-android-permissions"><img src="https://img.shields.io/badge/Permissions-475569?style=flat-square&logo=shield&logoColor=white" alt="Permissions" /></a>
  <a href="#-build--install"><img src="https://img.shields.io/badge/Build%20%26%20Run-1A202C?style=flat-square&logo=gradle&logoColor=white" alt="Build and Run" /></a>
  <a href="#-faq--troubleshooting"><img src="https://img.shields.io/badge/FAQ-64748B?style=flat-square&logo=readthedocs&logoColor=white" alt="FAQ" /></a>
</p>

<br />

<a href="app-debug.apk">
  <img src="https://img.shields.io/badge/Download_Debug_APK-app--debug.apk-2E7D5B?style=for-the-badge&logo=android&logoColor=white" alt="Download Debug APK" />
</a>
&nbsp;
<a href="#-build--install">
  <img src="https://img.shields.io/badge/Build_From_Source-Gradle_Kotlin_DSL-2B5C8F?style=for-the-badge&logo=gradle&logoColor=white" alt="Build From Source" />
</a>

</div>

---

## ✨ Features

| Module | Capability | Implementation |
| :--- | :--- | :--- |
| 📦 **Universal APK & Split Bundle Inspector** | Zero-permission `.apk`, `.apks`, and `.xapk` import via Storage Access Framework (`OpenDocument`) | Detects `Unity (IL2CPP/Mono)`, `Unreal Engine 4/5`, `Godot`, `Meta Quest / OpenXR`, `Cocos2d`, `Flutter` & native ABIs |
| 🧩 **Split APK Auto-Merger** | Merges multi-APK game bundles (`base.apk` + ABI native `.so` + asset packs) into one standalone APK | Automatically picks the matching device ABI, strips `isSplitRequired` / `com.android.vending.splits*` flags & warns on missing native splits |
| 🎮 **Game-Safe Universal & Meta VR Patcher** | Engine-aware binary `AndroidManifest.xml` (AXML) surgical patcher | Skips crashing GearVR `vr_only` flags in Game-Safe mode, injects boolean `unityplayer.SkipPermissionsDialog`, relaxes strict Quest `required="true"` features/libraries & adds missing phone `LAUNCHER` icons |
| ✋ **Hand Tracking (V2)** | Injects `XR_EXT_hand_tracking` metadata & `CAMERA` / `HAND_TRACKING` flags | Configurable frequency (`30Hz`, `60Hz`, `90Hz V2`) + pinch-to-click input mapping |
| 🧭 **Gyroscope Head Tracking** | High-sampling-rate sensor fusion config & live hardware preview | Supports `3DoF` rotation and `6DoF` neck-model fusion, sensitivity scaling & yaw drift correction |
| 🥽 **Curved Split-Screen Optics** | Dual side-by-side stereo lens profile + bundled OpenGL ES 3.0 barrel distortion shader | Tunable Brown-Conrady curvature (`k1`, `k2`), IPD (`54–74 mm`), FOV (`72–118°`) & chromatic aberration fix |
| 🔐 **Streaming v1 + v2 Signer** | Pure-Kotlin 64 KB streaming ZIP writer, 4B/16KB `zipalign`, and RSA-2048 signer | Preserves uncompressed `.pak`/`.assets`/`.ress`/`.unity3d`/`.pck` game packs & 16 KB aligned `.so` libs with RFC 72-byte JAR manifest wrapping |
| 📲 **Direct Installer & Vault** | Built-in `FileProvider` package installer launcher, SAF export & manifest diff viewer | Keeps a local history of signed APKs with SHA-256 certificate fingerprints |

---

## 🔄 Patching Pipeline

```mermaid
flowchart LR
    A[📂 Import APK / XAPK / APKS\nSAF OpenDocument] --> B[🧩 Inspect & Merge Splits\nUnity / Unreal / Meta VR]
    B --> C[🧬 Patch Binary XML\nSafe AXML + Relax VR Reqs]
    C --> D[🎨 Inject VR Assets\nvr_profile.json + GLSL Shader]
    D --> E[⚡ Stream & Align\n4B Packs / 16KB Native .so]
    E --> F[🔐 Sign APK\nv1 JAR + v2 APK Sig Block 42]
    F --> G[✅ Verify & Install\nFileProvider → PackageInstaller]
```

<details>
<summary><b>🔬 Click to inspect what gets injected into AndroidManifest.xml</b></summary>

When all VR modules are enabled, `BinaryXmlPatcher.kt` surgically appends missing entries (skipping any duplicates already present in the target APK):

```xml
<!-- Permissions -->
<uses-permission android:name="org.khronos.openxr.permission.OPENXR" />
<uses-permission android:name="org.khronos.openxr.permission.OPENXR_SYSTEM" />
<uses-permission android:name="com.oculus.permission.HAND_TRACKING" />
<uses-permission android:name="android.permission.CAMERA" />
<uses-permission android:name="android.permission.HIGH_SAMPLING_RATE_SENSORS" />

<!-- Optional Hardware Features (required="false") -->
<uses-feature android:name="android.hardware.vr.headtracking" android:required="false" />
<uses-feature android:name="oculus.software.handtracking" android:required="false" />
<uses-feature android:name="android.hardware.camera" android:required="false" />
<uses-feature android:name="android.hardware.sensor.gyroscope" android:required="false" />
<uses-feature android:name="android.hardware.sensor.accelerometer" android:required="false" />

<!-- Application VR Meta-Data -->
<meta-data android:name="com.oculus.supportedDevices" android:value="all" />
<meta-data android:name="com.oculus.vr.focusaware" android:value="true" />
<meta-data android:name="com.samsung.android.vr.application.mode" android:value="vr_only" />
<meta-data android:name="com.oculus.handtracking.frequency" android:value="HIGH" />
<meta-data android:name="com.oculus.handtracking.version" android:value="V2.0" />
<meta-data android:name="openxr.patcher.stereo_mode" android:value="side_by_side_curved" />
<meta-data android:name="openxr.patcher.curvature_k1" android:value="0.240" />
<meta-data android:name="openxr.patcher.curvature_k2" android:value="0.180" />
<meta-data android:name="openxr.patcher.ipd_mm" android:value="63.0" />
<meta-data android:name="openxr.patcher.fov_deg" android:value="96" />
```

</details>

<details>
<summary><b>🧪 Click to view the injected GLSL ES 3.0 Curved Split-Screen Shader</b></summary>

Each patched APK with split-screen optics enabled receives `assets/openxr_patch/sbs_barrel_distortion.glsl`, `assets/openxr_patch/vr_profile.json`, and `assets/openxr_patch/openxr_runtime_layer.json`:

```glsl
#version 300 es
precision highp float;

uniform sampler2D uSourceFrame;
in vec2 vTexCoord;
out vec4 fragColor;

vec2 distortLens(vec2 p, float scale) {
    float r2 = dot(p, p);
    float factor = 1.0 + (K1 * r2) + (K2 * r2 * r2);
    return p * factor * scale;
}
```

</details>

---

## 🥽 VR Optics & Preview

Use the **VR Preview** tab inside the app to calibrate lens curvature and head tracking before patching:

| Preset | Curvature `k1` | Edge Curve `k2` | IPD | Field of View | Best For |
| :--- | :---: | :---: | :---: | :---: | :--- |
| **Standard** | `0.22` | `0.22` | `63.0 mm` | `90°` | Google Cardboard & standard phone VR viewers |
| **Comfort** | `0.16` | `0.12` | `64.0 mm` | `100°` | Low-distortion wide aspheric lenses |
| **Wide** | `0.32` | `0.24` | `65.0 mm` | `110°` | High-curvature wide-FOV phone headsets |

- **Live Gyroscope Fusion**: Reads `TYPE_GAME_ROTATION_VECTOR` / `TYPE_ROTATION_VECTOR` / `TYPE_GYROSCOPE` in real time (with touch-drag look fallback when testing on devices without a gyro).
- **Fullscreen VR View**: Expand into a distraction-free dual-eye split-screen preview to check IPD and lens warp inside a headset.
- **Calm Light & Dark Mode**: Switch smoothly between soft mineral light and calm charcoal dark themes from the top bar.

---

## 🛡️ Android Permissions

XR Patcher follows least-privilege Android permission practices (no broad storage permissions required):

| Permission | Type | Why It Is Needed |
| :--- | :--- | :--- |
| `REQUEST_INSTALL_PACKAGES` | Special App Access | Opens the Android Package Installer for your patched & signed APKs |
| `CAMERA` | Runtime (Optional) | Optical hand-tracking calibration & passthrough readiness |
| `HIGH_SAMPLING_RATE_SENSORS` | Install-time (API 31+) | Low-latency >200 Hz gyroscope sampling for head tracking |
| `VIBRATE` | Install-time | Subtle confirmation feedback |

---

## 🛠️ Build & Install

### Prerequisites
- **Android Studio** (Ladybug or newer) or **JDK 17+**
- **Android SDK 36** (auto-resolved by Gradle)

### Build Commands

```bash
# Build debug APK (automatically copies app-debug.apk to the project root via copyDebugApk)
./gradlew :app:assembleDebug

# Run unit tests (verifies BinaryXmlPatcher, streaming ApkSigner, zipalign & apksigner)
./gradlew :app:testDebugUnitTest
```

> **Note:** `app/build.gradle.kts` includes a configuration-cache-safe `copyDebugApk` post-build task finalized by `assembleDebug`, so every debug build automatically places a fresh `app-debug.apk` in the repository root.

---

## 🗂️ Project Architecture

<details>
<summary><b>📁 Click to explore source file structure</b></summary>

```text
app/src/main/java/com/example/
├── MainActivity.kt                  # Adaptive Material 3 shell (NavigationBar / NavigationRail)
├── model/
│   └── PatchModels.kt               # Domain models for VR config, APK inspection, diffs & telemetry
├── patcher/
│   ├── BinaryXmlPatcher.kt          # Pure-Kotlin Android binary XML (AXML) parser & surgical patcher
│   ├── ApkSigner.kt                 # Streaming 64KB ZIP writer, 4B/16KB zipalign & v1+v2 RSA-2048 signer
│   └── ApkPatcherEngine.kt          # End-to-end inspection, manifest patching, shader injection & verification
├── data/
│   └── PatchedApkRepository.kt      # DataStore preferences & local patched APK vault index
├── system/
│   ├── PermissionAndInstallManager.kt # Permission readiness & FileProvider PackageInstaller launcher
│   └── GyroSensorController.kt      # Hardware SensorManager rotation vector & gyroscope telemetry
└── ui/
    ├── XrPatcherViewModel.kt        # Unidirectional StateFlow ViewModel
    ├── components/
    │   └── StereoLensCanvas.kt      # Real-time Brown-Conrady barrel curvature stereo renderer
    ├── screens/
    │   ├── PatcherScreen.kt         # 3-step APK patcher workflow
    │   ├── VrPreviewScreen.kt       # Live VR optics & sensor sandbox + Fullscreen VR mode
    │   └── LibraryScreen.kt         # Permissions checklist, patched APK vault & manifest diff modal
    └── theme/
        ├── Color.kt                 # Calm Mineral Light & Soft Charcoal Dark palettes
        ├── Type.kt                  # Plus Jakarta Sans + JetBrains Mono typography
        └── Theme.kt                 # Material 3 color schemes & shapes
```

</details>

---

## ❓ FAQ & Troubleshooting

<details>
<summary><b>Why does Android say a patched APK conflicts with an existing package?</b></summary>

Every modified APK must be re-signed with a new cryptographic key (your device's local RSA-2048 key stored privately inside XR Patcher). Android does not allow installing an app over an existing installation signed by a different key. Uninstall the original app first (or tap **"Uninstall original copy first"** inside XR Patcher), then tap **Install Patched APK**.

</details>

<details>
<summary><b>Can XR Patcher handle large Unity or Unreal game APKs (100 MB+)?</b></summary>

Yes. Both the APK patcher and the v1+v2 signer stream archive entries directly in 64 KB chunks without loading the full APK into RAM, and automatically spill compressed entries over 2 MiB to a temporary scratch file on disk. Native `.so` libraries are preserved uncompressed and 16 KB page-aligned for Android 15/16 compatibility, and `resources.arsc` is strictly 4-byte aligned.

</details>

<details>
<summary><b>Why does Android ask me to enable "Allow from this source"?</b></summary>

Android requires explicit user approval before any app can invoke the system installer for an `.apk` file. Tapping **Grant** in the Library tab (or **Open Settings** when prompted) takes you directly to XR Patcher's system toggle, and installation resumes automatically when you return.

</details>

---

<div align="center">

<sub>Built with Kotlin, Jetpack Compose & Material 3</sub>

<p>
  <a href="#xr-patcher"><img src="https://img.shields.io/badge/Back_to_Top-%E2%86%91-2B5C8F?style=flat-square" alt="Back to Top" /></a>
</p>

</div>
