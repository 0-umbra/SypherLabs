# Phase 15 — Moto E13 Acceptance Checklist & Product Readiness (`v0.5.0`)

> **Scope Boundary:** This document strictly separates **CI/Unit/Robolectric/x86_64 Emulator** verification from **Physical Moto E13 Device Acceptance**. Physical Moto E13 acceptance remains **`BLOCKED (Physical Device Required)`** until executed on real Moto E13 hardware.

---

## 1. Post-Merge Baseline & APK Artifact Verification

All baseline checks ran on `develop` merge commit `e2aa62951429c46a0733018db937c1c09928ee4a` (PR #15 merged `2027-01-02T10:17:06Z`):

- **Post-Merge Backend CI (`53283515567`):** `success`
  - `Sypher Cloud Gateway Tests & Security Checks` (`165011442974`): `success`
  - `Sypher Cloud PostgreSQL Integration Tests` (`165011442669`): `success`
- **Post-Merge Android CI (`53283515548`):** `success`
  - `Build & Verify Debug APK` (`165011442991`): `success` (`suites=22 tests=205 failures=0 errors=0 skipped=0 lint_errors=0 lint_warnings=4`)
  - `Android Emulator Instrumentation (litertlm-android x86_64)` (`165011442799`): `success` (`files=1 tests=3 failures=0 errors=0 skipped=0`)
- **Debug APK Artifact (`sypher-labs-v0.5.0-debug-apk`):**
  - GitHub Artifact ID: `18459982917` (zip digest `sha256:8e8901d128f560664b32cffd480830583814a8f8f73474bfd42a1c178df063d0`)
  - APK File: `app-debug.apk` (`85,355,296` bytes)
  - APK SHA-256: `74b11b87adfb9ab781a7c9270b2940100a0657f122b917de3a9aeb021f198b14`
  - Verified Package Metadata (`aapt2` / `apksigner` in CI):
    - Package ID: `labs.sypher.app`
    - `versionName`: `0.5.0`
    - `versionCode`: `5`
    - `minSdk`: `26`, `targetSdk`: `35`
    - `SYPHER_CLOUD_BASE_URL`: unset at build time (`""`; runtime override & BYOK supported)

> **Note on Phase 15 PR Commit:** The minimal readiness fixes added on `arena/d85f4fef-sypherlabs` will produce an updated debug APK artifact on the PR's Android CI run; verify its matching `apk_sha256` from that CI run before sideloading if testing the Phase 15 PR build directly.

### In-Place Update Compatibility (`adb install -r`) — DO NOT ASSUME COMPATIBILITY
- **Signing Identity Facts:** CI debug builds are signed with the **ephemeral GitHub Actions runner debug keystore** (`~/.android/debug.keystore`) and do **not** synthesize or embed a release keystore. Additionally, certificate X.509 details could not be extracted locally because artifact blob redirects are outside the sandbox network allowlist.
- **In-Place Update Rule:** Android permits `adb install -r` **only** when the target APK's signing certificate matches the existing installation's signing certificate AND `versionCode` is `>=` the installed build (`versionCode = 5`). Because ephemeral CI debug runners do not guarantee the same `~/.android/debug.keystore` across local laptops or separate CI runs, **in-place update without uninstalling is NOT guaranteed**.
- **Pre-Install Verification Command (Operator Workstation):**
  ```bash
  # 1. Verify APK integrity and print its signer SHA-256 certificate
  sha256sum app-debug.apk
  apksigner verify --print-certs app-debug.apk

  # 2. Check existing installation on Moto E13 (if installed) BEFORE touching data
  adb shell dumpsys package labs.sypher.app | grep -E "versionCode|versionName|signatures|SigningDetails"
  ```
  - **Only** run `adb install -r app-debug.apk` if the signer certificate matches **and** installed `versionCode <= 5`.
  - If certificates differ, Android will reject with `INSTALL_FAILED_UPDATE_INCOMPATIBLE` without touching existing data; **do not uninstall** if you need to preserve existing local models/Keystore data on that device (back up non-Keystore artifacts or test on a separate/clean profile instead).

---

## 2. Moto E13 Physical-Device Acceptance Checklist

**Target Device Profile:** Motorola Moto E13 (`Android 13 Go edition`, `arm64-v8a`, Mali GPU / Unisoc T606, 2 GB or 4 GB RAM variant).  
**Non-Negotiable Safety Rules:**
- **Never** delete existing user models or app data during acceptance testing.
- **Never** lower hardware requirements (`MIN_LOCAL_DEVICE_RAM_MB = 3584L` or `ActivityManager.isLowRamDevice` block) to force an unsupported device to pass local inference.
- **Never** silently replace or corrupt valid models, expose credentials/private user data in `adb logcat`, or require a release signing-key replacement.

### Checklist

1. **Install / Update & Data Preservation**
   - [ ] Verify APK SHA-256 and signer fingerprint (`apksigner verify --print-certs`).
   - [ ] **Fresh install** (`adb install app-debug.apk` on clean state) launches cleanly without crash.
   - [ ] **In-place update** (only if existing install shares identical signing cert, `adb install -r`): verify existing preferences, BYOK profiles, Keystore credentials, agent blueprints, and valid `.litertlm` records remain intact (`WorkspaceDataMigrator` `v1..v6 -> v7`).
2. **Startup, Navigation, Guest/Account Separation & Chat UI**
   - [ ] Cold launch completes smoothly with zero ANR or crash (`logcat` clean of uncaught exceptions, secrets, API keys, or JWTs).
   - [ ] Monochrome Light/Dark theme, bottom navigation (`Dashboard`, `Discover`, `Chat`, `Agents`, `Connections`), and `Settings` back navigation render without clipping or inaccessible controls.
   - [ ] Guest Mode vs Signed-In account isolation: Guest chats display temporary-session notice; switching/signing out clears account caches cleanly; no Guest data persists into account history without explicit approval.
3. **Hardware Compatibility & RAM/Storage Gating (Critical on Moto E13)**
   - [ ] Open **Connections -> LiteRT-LM Runtime**: confirm genuine hardware telemetry (`ABI: arm64-v8a`, RAM total/free MB, free disk MB, OpenCL GPU status).
   - [ ] On Android 13 Go (`isLowRamDevice == true`) or `< 3584 MB` RAM variant: confirm pill displays **`Unsupported Device`**, exact hardware blocker explanation appears alongside **`Sypher Cloud and BYOK connections remain available below`**, and **`Download`**, **`Import .litertlm`**, and **`AUTO`/`CPU`/`GPU`** accelerator chips are **disabled** (fail-closed, not lowered).
   - [ ] Confirm **Chat** shows **`Local AI Unavailable on This Device`** with clear explanation and functional **`Open Connections`** / **`Sypher Cloud Setup`** actions.
   - [ ] Confirm **BYOK** (e.g., OpenRouter Free / Gemini Free / Claude / Self-Hosted) and **Sypher Cloud** (when configured) remain selectable and operational on the same device.
4. **Model Catalog, Download, Import, Integrity Verification & Recovery**
   - [ ] *(On eligible `>= 4 GB` non-Go profile if applicable; otherwise verify blocked state on Moto E13 Go)*: catalog displays curated `Apache-2.0` bundles with sizes, context length, peak RAM, and license/source attribution.
   - [ ] Corrupted/missing bundle test (never corrupting a valid user bundle; test with an isolated non-user fixture or pre-flight check): confirm `Corrupted / Missing` card in **Connections** with **`Remove Damaged Bundle`** and confirm **Chat** shows **`Open Connections`** (never a broken `"Retry Local Engine"` action).
5. **CPU/GPU Fallback & Graceful Runtime Failure**
   - [ ] *(If testing on an eligible `>= 4 GB` non-Go ARM64 device)*: verify `AUTO` falls back cleanly from OpenCL GPU to CPU without crashing if OpenCL fails, and runtime init failure surfaces **`Init Failed`** + functional **`Retry Local Engine`**.
6. **Backgrounding, Foreground Return & Memory-Pressure Lifecycle**
   - [ ] Background app (`Home`), switch to other apps, then return (`ON_RESUME`): verify **Connections** hardware RAM/disk telemetry updates (`refreshHardwareStatus()`).
   - [ ] Dispatch memory trim (`adb shell am send-trim-memory labs.sypher.app RUNNING_CRITICAL` or OS memory pressure / `onLowMemory()`): verify app survives cleanly without crash and unloads any loaded local `Engine`.
7. **Clear Explanations & Honest Free-AI Claims**
   - [ ] Verify unconfigured Sypher Cloud (`SYPHER_CLOUD_BASE_URL` empty) honestly states no cloud URL is configured rather than faking AI responses.
   - [ ] Verify `Free-Only Billing Guard` blocks Pollinations OAuth BYOP upfront when `FREE_ONLY` is active, and `Discover` accurately distinguishes `Free · $0.00`, `Free · Asserted`, `Pollen BYOP`, `Verified Catalog`, and `Unverified Custom Import`.

---

## 3. Product Readiness Audit — Defects Found & Minimal Fixes (`Phase 15`)

| # | Defect & Evidence | Impact | Minimal Fix Applied |
| --- | --- | --- | --- |
| **1** | **Broken CTA on corrupted local bundles (`ChatModels.kt`, `SypherWorkspaceCoordinator.kt:329/506`, `ChatScreen.kt:558`)**: `corruptedModels` emitted `ChatUnavailableReason.LOCAL_INIT_FAILED`, causing `ChatScreen` to render `"Retry Local Engine"`, which called `warmupLocalModel()` -> always failed because `corruptedModels` are excluded from `installedModels`. | Users with a damaged/missing `.litertlm` file hit a dead-end `"Retry Local Engine"` button instead of being directed to remove/re-download in Connections. | Added `ChatUnavailableReason.LOCAL_CORRUPTED`, mapped `corruptedModels` to `LOCAL_CORRUPTED`, and rendered primary `"Open Connections"` action in `ChatScreen` (keeping `"Retry Local Engine"` strictly for runtime `LOCAL_INIT_FAILED`). |
| **2** | **Missing `onLowMemory()` forwarding & stale foreground RAM/disk telemetry (`SypherApplication.kt`, `MainActivity.kt`, `LocalModelRepository.kt`, `DefaultLocalModelRepository.kt`)**: `SypherApplication` only overrode `onTrimMemory`, not `onLowMemory()`, and returning to foreground (`ON_RESUME`) did not re-sample `hardwareProfile()` or disk presence if no download mutated state. | On Android Go / low-RAM devices, `onLowMemory()` would skip native engine unloading, and freeing RAM/storage externally left stale telemetry until another emission occurred. | Forwarded `SypherApplication.onLowMemory()` to `TRIM_MEMORY_COMPLETE`; added `refreshHardwareStatus()` on `LocalModelRepository` -> `store.notifyDiskStateChanged()` invoked from `MainActivity.onResume()`. |
| **3** | **Interactive local controls & raw technical label on unsupported devices (`ConnectionsScreen.kt:755, 825, 860`)**: `Import .litertlm` button and `AUTO`/`CPU`/`GPU` `FilterChip`s remained enabled on unsupported 2 GB / Android Go devices, `lowMemory` notice contained backticks (`` `lowMemory` ``), and blocker text didn't explicitly note Cloud/BYOK remained available right below. | Users on Moto E13 could open SAF file picker or toggle accelerator chips for a disabled runtime, or wonder if the entire app was unusable. | Disabled `Import .litertlm` and runtime backend `FilterChip`s when `!hw.isHardwareCapable`, clarified Cloud/BYOK remains available below the blocker, and replaced `` `lowMemory` `` with plain English. |

---

## 4. Phase 15 Acceptance Matrix (`PASS` / `FAIL` / `BLOCKED`)

| Check Area | Verification Layer | Status | Notes |
| --- | --- | --- | --- |
| Backend unit, security, PostgreSQL (`001`–`004`), `FREE_ONLY` guard | Backend CI (`53283515567`) | **PASS** | Ran on `e2aa62951429c46a0733018db937c1c09928ee4a`; mocked upstream providers + Postgres 16 container. |
| Android unit, Robolectric UI, native JVM `LiteRT-LM` smoke, Lint, Debug APK build (`v0.5.0` / `5`) | Android CI (`53283515548`, `165011442991`) | **PASS** | `suites=22 tests=205 failures=0 lint_errors=0`; APK SHA-256 `74b11b87adfb9ab781a7c9270b2940100a0657f122b917de3a9aeb021f198b14`. |
| Native `LiteRT-LM` Android instrumentation (`Engine` + streaming + mid-stream cancel) | Android Emulator (`x86_64` API 35, `165011442799`) | **PASS** | 3 instrumentation tests passed on x86_64 emulator; **not** a substitute for ARM64 physical hardware. |
| Phase 15 minimal fixes (`LOCAL_CORRUPTED` recovery, unsupported Go/2 GB UI gating, foreground hardware refresh) | Android CI (`arena/d85f4fef-sypherlabs` PR) | **Pending PR CI** | Unit & Robolectric tests added; await PR CI verification on latest commit. |
| Moto E13 physical-device install / in-place update (`labs.sypher.app`) | Physical Moto E13 (`arm64-v8a`, Android 13 Go) | **BLOCKED** | Requires physical Moto E13 hardware + ADB signer cert check before `adb install -r`. |
| Moto E13 startup, navigation, guest/account separation, memory trim / `onLowMemory` lifecycle | Physical Moto E13 | **BLOCKED** | Physical device not attached in cloud CI sandbox. |
| Moto E13 RAM/Android Go hardware gating + BYOK/Cloud fallback UX | Physical Moto E13 | **BLOCKED** | Logic verified in Robolectric (`isLowRamDevice = true`, `2048 MB`); real device OS flags require Moto E13 test. |
| Physical-device `.litertlm` download, SAF import, OpenCL GPU->CPU fallback | Physical `arm64-v8a` device (`>= 4 GB` non-Go) | **BLOCKED** | Blocked on Moto E13 Go by design (`< 3584 MB` / `isLowRamDevice`); OpenCL fallback requires real Mali/Adreno ARM64 device. |
| Live Sypher Cloud E2E (`OPENROUTER_API_KEY`, Render/Neon) & release keystore signing | External infra / keys | **BLOCKED** | Out of scope for Phase 15 debug readiness; no paid accounts or release keystore in repo. |
