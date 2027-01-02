# Phase 17 — Moto E13 Physical-Device Acceptance Support & Guide (`v0.5.0`)

> **Acceptance Status:** **`BLOCKED (Physical Moto E13 Results Required)`** — Phase 17 separates model download/import eligibility from runtime execution compatibility on top of `develop @ de964209bafe0ab78cca1f402796a5570fd1a5de`, while physical Moto E13 testing has **not** yet been completed on real hardware. Never lower runtime hardware gates (`3584 MB` RAM minimum / Android Go `isLowRamDevice` block / 64-bit ABI), delete user data/models/credentials, or treat emulator passes as physical-device sign-off.

---

## 1. Prior Verified `develop` Baseline (Use Latest Phase 17 CI Artifact for Testing)

- **Phase 17 Base (`develop` HEAD):** `de964209bafe0ab78cca1f402796a5570fd1a5de` (Merge PR #17; builds on code baseline `f0754604acb1a3b95276a5895fd64994e69f7509`)
- **`main` HEAD:** `9ebd35f3e77b9a24a253dccfc4334fdd83dd84c9` (completely untouched)
- **Prior Android CI Reference (`53287419146` on `f0754604`):** `success` (`suites=22 tests=208 failures=0 lint_errors=0`, emulator `files=1 tests=3 failures=0`; Phase 17 adds updated CI verification on the Phase 17 PR / merged `develop` run)

### Prior Reference Debug APK Artifact (`develop @ f0754604`)
> When testing **Phase 17** on Moto E13, download `sypher-labs-v0.5.0-debug-apk` from the **Phase 17 PR or post-merge `develop` `Android CI` run** and match the SHA-256 printed in that run's `Build & Verify Debug APK` log (`Verify APK Metadata & Signing`).
| Property | Verified Value |
| --- | --- |
| **Workflow Run** | `53287419146` (`Android CI` -> `Build & Verify Debug APK`) |
| **Artifact Name / ID** | `sypher-labs-v0.5.0-debug-apk` (`18461202631`) |
| **Artifact Zip Digest** | `sha256:9cc24714085bbfdbe67c925e8b4556e75da3d00d4fa34554ec56e03ea380787b` (`51,874,621` bytes) |
| **Extracted APK File** | `app-debug.apk` (`85,355,296` bytes / ~`81.40 MiB`) |
| **APK SHA-256** | `108f4b755ca2b0df400c7da7640f236c2a43677354c209cf211249ae3c43e887` |
| **Package ID & Version** | `labs.sypher.app` · `versionName = "0.5.0"` · `versionCode = 5` (`minSdk = 26`, `targetSdk = 35`) |
| **Build Defaults & Signing** | `SYPHER_CLOUD_BASE_URL` unset (`""`); signed with ephemeral GitHub Actions debug keystore (no release keystore synthesized) |

---

## 2. Safe APK Integrity & Signing Guidance

### 2.1 On-Device Safety Rules (No PC or ADB)
1. **Verify the exact APK checksum locally on the phone (recommended):**
   - After unzipping `sypher-labs-v0.5.0-debug-apk.zip`, confirm `app-debug.apk` is **exactly `85,355,296` bytes** and its SHA-256 matches **`108f4b755ca2b0df400c7da7640f236c2a43677354c209cf211249ae3c43e887`** using an offline Android hash/file utility (never upload the APK to third-party websites).
   - Note: Without a PC (`apksigner`) or an offline APK inspector app, Android does not display the raw X.509 signing certificate SHA-256 before installation — **Android's built-in Package Installer performs that cryptographic check automatically when you tap Install**.
2. **Understand how Android Package Installer protects your existing data:**
   - **No previous install:** Prompt reads *"Do you want to install this app?"* -> Safe **fresh install**.
   - **Previous install with MATCHING signing certificate (`versionCode <= 5`):** Prompt reads *"Do you want to update this app?"* -> Safe **in-place update** preserving preferences, BYOK profiles, Keystore credentials, agent blueprints, and downloaded models (`WorkspaceDataMigrator` `v1..v6 -> v7`).
   - **Previous install with DIFFERENT signing certificate:** CI debug APKs are signed by each GitHub Actions runner's ephemeral `~/.android/debug.keystore`, so they usually **do not** share a signer with a locally built APK or a different CI run's APK. Android refuses the update with *"App not installed as package conflicts with an existing package."*
   - **Critical rule on conflict:** **Do NOT tap Uninstall** if you have saved BYOK connections, credentials, chat history, or `.litertlm` bundles on the device — uninstalling wipes app-private data and Android Keystore keys. Stop and keep the existing install intact, or test on a separate device/user profile.

### 2.2 Optional Pre-Install Verification With PC + ADB (When Available)
Run these **only** if a workstation with `adb`, `apksigner`, and `aapt2` is connected:
```bash
# 1. Verify ZIP/APK SHA-256 and signing certificate fingerprint locally
sha256sum app-debug.apk
apksigner verify --verbose --print-certs app-debug.apk
aapt2 dump badging app-debug.apk | head -n 3

# 2. If labs.sypher.app is already installed, inspect installed version and signer BEFORE installing
adb shell dumpsys package labs.sypher.app | grep -E "versionCode|versionName|signatures|SigningDetails"

# 3. In-place update ONLY if signer certificates match and installed versionCode <= 5:
adb install -r app-debug.apk
# Never run `adb uninstall` during acceptance testing if existing user data exists.
```

---

## 3. Phone-Only Checks vs. ADB-Required Checks

| Verification Item | Phone-Only (No PC / No ADB) | Requires PC + ADB |
| --- | --- | --- |
| Exact APK SHA-256 check before install | Yes (via offline on-device hash app / Termux `sha256sum`) | Yes (`sha256sum app-debug.apk`) |
| X.509 signing certificate SHA-256 inspection before install | Partial — Package Installer enforces match silently (refuses on mismatch) | Yes (`apksigner verify --print-certs` vs `dumpsys package`) |
| Fresh install / conflict-safe refusal / in-place update prompt | Yes (Android Package Installer UI) | Yes (`adb install -r`) |
| App package ID & version (`labs.sypher.app`, `0.5.0 (build 5)`) | Yes (**Settings -> Application**) | Yes (`aapt2` / `dumpsys package`) |
| Startup, 5-tab navigation, Settings back button, Light/Dark theme | Yes (directly in Sypher Labs UI) | Optional (automated/recording) |
| Phase 17 download/runtime separation (`Unsupported Device`, pre-download requirements + warning, storage-gated `Download` / `Import .litertlm`, post-download `Downloaded · Cannot Run`, disabled `Use in Chat` & `AUTO`/`CPU`/`GPU` chips) | Yes (**Connections -> LiteRT-LM Runtime** + **Chat** + **Settings -> On-Device Runtime**) | Optional (`getprop ro.config.low_ram` for exact Go flag check) |
| Guest/Cloud unconfigured honesty, `Free-Only Billing Guard`, BYOK separation | Yes (**Account** chip, **Connections**, **Settings**, **Chat**) | — |
| Foreground return RAM/storage telemetry refresh | Yes (switch to Chrome/Settings, return to Sypher Labs -> **Connections**) | — |
| Memory pressure handling | Partial — real multi-app switching survival on phone | Yes for deterministic `adb shell am send-trim-memory labs.sypher.app RUNNING_CRITICAL` / `COMPLETE` |
| System `logcat` audit (zero crashes, zero leaked keys/tokens/chats) | **No** (not directly observable without ADB/root) | **Yes** (`adb logcat -d`) |
| Post-update / post-restart data preservation | Yes (**Settings -> Application -> Saved Workspace Items**, theme, drafts, blueprints) | Yes (disk file verification under app sandbox via `run-as` debuggable check) |

---

## 4. Simple Android-Only Manual Test Procedure (Moto E13, No PC / No ADB)

> **Target Device:** Motorola Moto E13 (Android 13 Go edition, `arm64-v8a`, 2 GB or 4 GB RAM).
>
> **Ground Rules:** Do **not** create external accounts, enter API keys or credentials, configure billing, send external AI requests, uninstall existing data on a package conflict, or change Android developer memory overrides.

### Step 1: Download & Unzip on Phone
1. Open Chrome (or your phone browser) and sign in to GitHub to access `0-umbra/SypherLabs` -> **Actions** -> the latest **Phase 17 PR or `develop` `Android CI` workflow run**.
2. Tap artifact **`sypher-labs-v0.5.0-debug-apk`** to download `sypher-labs-v0.5.0-debug-apk.zip`.
3. Open **Files by Google** -> **Downloads** -> tap `sypher-labs-v0.5.0-debug-apk.zip` -> **Extract**.
4. Confirm `app-debug.apk` extracted cleanly and *(recommended if you have an offline checksum app)* compute SHA-256 of `app-debug.apk` and confirm it matches the **`Verify APK Metadata & Signing`** SHA-256 logged in that CI run.

### Step 2: Safe Install or In-Place Update
1. Tap `app-debug.apk` in **Files by Google** (grant *Install unknown apps* for Files if prompted).
2. Observe Android's installer prompt:
   - If it says **"Install"** (fresh install) or **"Update"** (matching signer): tap **Install / Update** and wait for completion.
   - If it says **"App not installed as package conflicts with an existing package"**: **STOP — do NOT tap Uninstall** if you have saved models, keys, or chats you want to keep. Record **"BLOCKED / Signer Conflict"** in the Results Template.
3. Tap **Open** once installation succeeds.

### Step 3: Verify Startup, Identity & Navigation
1. Confirm the app opens directly to **Dashboard** (`Sypher Labs`) without freezing or crashing.
2. Tap the **gear icon** (top-right) to open **Settings**, scroll to **Application**, and verify:
   - **Application:** `Sypher Labs`
   - **Package ID:** `labs.sypher.app`
   - **Version:** `0.5.0 (build 5)`
   - Record **Saved Workspace Items** if testing an in-place update.
3. Under **Settings -> Appearance**, toggle **Light** and **Dark** themes and verify all text stays legible in strict monochrome.
4. Tap the top-left **back arrow** to leave Settings, then tap every bottom tab: **Dashboard**, **Discover**, **Chat**, **Agents**, **Connections**. Verify no clipped text or unreachable buttons.

### Step 4: Verify Phase 17 Download vs. Runtime Separation (Moto E13 Must Block Execution Only)
1. Open **Connections** and scroll to **On-Device Models (.litertlm)** -> **LiteRT-LM Runtime**.
2. Record the monospace hardware readout (`ABI`, `RAM` total/free, `free` disk, CPU/OpenCL line).
3. Verify **all** of the following on Moto E13 (Android 13 Go or `< 3584 MB` RAM):
   - Status pill reads **`Unsupported Device`**.
   - Runtime card clearly states why on-device **execution** is disabled **and** confirms downloads remain storage-permitted (`Sypher Cloud and BYOK connections remain available below`).
   - **`AUTO`**, **`CPU`**, and **`GPU`** runtime chips inside **LiteRT-LM Runtime** remain **disabled**.
   - Each curated model (`Qwen3 0.6B INT4`, `Qwen3 0.6B INT8`, `Qwen 2.5 1.5B Instruct`) shows pre-download **`Requirements:`** (approximate size, required RAM, ABI, runtime version) plus **`Warning — Will Not Run on This Device`**.
   - When sufficient storage is free, **`Download`** and **`Import .litertlm`** are **enabled** (if storage is below the model size + safety margin, **`Download`** is disabled with **`Storage Blocked`** and an explanation).
   - *(Optional if you choose to test a download over Wi-Fi)* After downloading completes and SHA-256 passes, the card displays **`Downloaded · Cannot Run`** while **`Use in Chat`** stays **disabled**, **`Preload`** stays hidden, and the downloaded file stays listed after force-closing and reopening the app.
   - Open **Settings -> On-Device Runtime** and confirm it shows **`Downloaded Bundles`** and **`Execution Support: Unsupported Device (Blocked)`**.
4. Tap the **Chat** tab and verify the empty state still displays **`Local AI Unavailable on This Device`** with working **`Open Connections`** and **`Sypher Cloud Setup`** buttons (even if a `.litertlm` model has been downloaded). Confirm tapping **`Open Connections`** jumps cleanly to **Connections**.

### Step 5: Verify Guest / Cloud / Free-Only Guard Honesty
1. Tap the top-right **`Guest`** chip (or **Sypher Cloud Setup** on Chat).
2. Confirm the dialog shows **Guest** and **`Gateway Not Configured`** (since `SYPHER_CLOUD_BASE_URL` is unset in CI builds) rather than pretending an AI cloud backend is connected. Tap **Close**.
3. Open **Settings -> Workspace** and confirm **`Free-Only Billing Guard`** is **ON** by default.
4. Go back to **Connections**, scroll to **Free & OAuth Presets**, and tap **`Pollinations OAuth`**:
   - Confirm it opens the connection dialog with an inline error notice (`"Free-Only Billing Guard is active. Pollinations BYOP can spend paid Pollen and is excluded from FREE_ONLY mode."`) and does **not** launch a browser OAuth flow while Free-Only Guard is active. Tap **Cancel**.
5. Still on **Connections** (while local inference remains disabled above), verify **Cloud & BYOK connection UI availability without entering credentials or sending requests**:
   - Confirm **`Add Endpoint`** (and **`Add Connection`** + **`Quick-Start Templates`**: `Anthropic Claude`, `Google Gemini`, `OpenAI-Compatible`, `Self-Hosted Loopback`, `Custom Base URL` when no saved endpoints exist, or **`Add`** when saved endpoints exist) and **`Free & OAuth Presets`** (`OpenRouter Free`, `Groq Free`, `Gemini Free`) remain enabled and accessible.
   - Tap **`OpenRouter Free`** (or **`Add Endpoint`**) to verify the **`New Provider Connection`** form opens cleanly with `Billing Policy` defaulting to **`Free Only`**, then tap **`Cancel`** without creating an account, entering any key/credential, configuring billing, or sending any test/chat request.

### Step 6: Verify Backgrounding, Real Memory Pressure & Data Preservation
1. Note the `MB free` RAM value in **Connections -> LiteRT-LM Runtime**.
2. Press the Android **Home** button, open two or three normal apps (e.g., Chrome, Settings, YouTube), then return to **Sypher Labs** via Recents.
3. Verify **Sypher Labs** resumes cleanly without crashing and refreshes the **Connections -> LiteRT-LM Runtime** RAM/storage readout.
4. Force-close Sypher Labs from Recents (swipe away — do **not** clear app storage), reopen it, and confirm your **Theme**, **Settings toggles**, **Free-Only Billing Guard**, and any **saved BYOK connection drafts or Agent blueprints** are still intact.

---

## 5. Phase 16 Readiness & Acceptance Matrix

| Check Area | Verification Layer | Status | Notes |
| --- | --- | --- | --- |
| Backend unit, security, Postgres `001`–`004`, `FREE_ONLY` guard | Backend CI (`53287419098`) | **PASS** | Ran on `f0754604acb1a3b95276a5895fd64994e69f7509`; mocked upstream providers & Postgres 16 container. |
| Android unit, Robolectric UI, native JVM `LiteRT-LM` smoke, Lint, Debug APK (`v0.5.0` / `5`) | Android CI (`53287419146`, `165023933792`) | **PASS** | `suites=22 tests=208 failures=0 lint_errors=0`; APK SHA-256 `108f4b755ca2b0df400c7da7640f236c2a43677354c209cf211249ae3c43e887`. |
| Native `LiteRT-LM` Android instrumentation (`Engine`, streaming, mid-stream cancel) | Android Emulator (`x86_64` API 35, `165023934059`) | **PASS** | `files=1 tests=3 failures=0` on x86_64 emulator; **not** a substitute for ARM64 physical hardware. |
| Moto E13 fresh install / in-place update data preservation | Physical Moto E13 (`arm64-v8a`, Android 13 Go) | **BLOCKED** | Awaiting real-device execution (Phone-Only Steps 1–2 or ADB pre-check). |
| Moto E13 startup, navigation, Light/Dark theme, `0.5.0 (build 5)` identity | Physical Moto E13 | **BLOCKED** | Awaiting real-device results (Phone-Only Step 3). |
| Moto E13 download/runtime separation (`Unsupported Device`, storage-gated `Download`/`Import .litertlm` with requirements + warning, blocked execution) | Physical Moto E13 | **BLOCKED** | Phase 17 logic verified in Robolectric & `MockWebServer` repo tests (`isLowRamDevice = true`, `2048 MB`); real-device Moto E13 results awaiting physical test (Phone-Only Step 4). |
| Moto E13 Guest/Cloud honesty, `Free-Only Billing Guard`, Chat fallback actions | Physical Moto E13 | **BLOCKED** | Awaiting real-device results (Phone-Only Step 5). |
| Moto E13 background/foreground RAM refresh & app-switching memory survival | Physical Moto E13 | **BLOCKED** | Awaiting real-device results (Phone-Only Step 6). |
| Synthetic `send-trim-memory` injection & `adb logcat` secret/crash audit | PC + ADB connected to Moto E13 | **BLOCKED** | Requires PC + ADB; cannot be completed on phone alone. |
| On-device `.litertlm` download, SAF import & OpenCL GPU->CPU fallback | Physical `arm64-v8a` device (`>= 4 GB` non-Go) | **BLOCKED** | Blocked on Moto E13 Go by design (`isLowRamDevice` / `< 3584 MB`); requires eligible non-Go ARM64 device. |
| Live Sypher Cloud E2E (`OPENROUTER_API_KEY`, Render/Neon) & release keystore signing | External infra / keys | **BLOCKED** | Out of scope; no paid accounts, deployments, or release keystore in repo. |

---

## 6. Moto E13 Acceptance Results Template

Copy and fill out the template below once physical Moto E13 testing is performed:

```markdown
### Moto E13 Physical-Device Test Results
- **Tester / Date (UTC):**
- **Device Model / Android Version / RAM Variant:** Motorola Moto E13 / Android 13 (Go edition) / [2 GB | 4 GB]
- **Artifact / Commit Tested:** `sypher-labs-v0.5.0-debug-apk` (`<CI run / commit>`)
- **Verified APK SHA-256 on Device/Host:** `<expected SHA-256 from CI run>` [Match / Mismatch]
- **Install Path:** [Fresh Install | In-Place Update | Conflict Refused (Data Kept) | PC+ADB]
- **Pre-Existing Data Present Before Test?:** [None | Existing BYOK/Blueprints/Models — describe]

| Category | Checks | Result (`PASS` / `FAIL` / `BLOCKED`) | Observed Details / Screenshots / Exact Text |
| --- | --- | --- | --- |
| **Startup** | Cold launch without crash/ANR; Settings -> Application shows `labs.sypher.app`, `0.5.0 (build 5)` | | |
| **Navigation** | All 5 tabs (`Dashboard`, `Discover`, `Chat`, `Agents`, `Connections`), Settings back arrow, Light/Dark theme readability, no clipped buttons | | |
| **Hardware & Download Gating** | Connections -> `LiteRT-LM Runtime` readout (`ABI`, RAM total/free, disk); `Unsupported Device` pill; `AUTO`/`CPU`/`GPU` chips disabled; requirements + non-runnable warning visible; `Download`/`Import .litertlm` storage-gated; *(if downloaded)* `Downloaded · Cannot Run` with disabled `Use in Chat`; Settings shows `Unsupported Device (Blocked)` | | |
| **Chat** | Chat shows honest unavailable panel (`Local AI Unavailable on This Device` / `Open Connections` / `Sypher Cloud Setup`); Guest chip shows `Gateway Not Configured`; `Free-Only Billing Guard` blocks Pollinations OAuth; **Connections** still exposes Cloud/BYOK options (`Add Endpoint` / `Quick-Start Templates` / `Free & OAuth Presets`, opening and cancelling `OpenRouter Free` with `Free Only` default without entering credentials or sending requests) | | |
| **Memory Handling** | Home -> open heavy apps -> return to Sypher Labs updates RAM/storage readout; multi-app switching survives without crash; *(if ADB used)* `send-trim-memory` + `logcat` clean | | |
| **Data Preservation** | Swipe-close & reopen (or in-place update) preserves theme, settings toggles, agent blueprints, BYOK drafts, and any existing files/models | | |

- **ADB Used?:** [No (Phone-Only) | Yes — attach `ro.config.low_ram` and `logcat` summary with secrets redacted]
- **Defects / Follow-Ups Found:**
- **Overall Physical Moto E13 Verdict:** `BLOCKED` / `PASS` / `FAIL`
```
