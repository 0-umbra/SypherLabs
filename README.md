# Sypher Labs — Intelligence Workspace (`v0.1.0`)

**Sypher Labs** (`labs.sypher.app`) is an independent, native Android AI platform built with Kotlin, Jetpack Compose, and Material 3 under a strictly monochrome visual language.

> **Status (`v0.1.0` Foundation):** This release delivers the verified Android application shell, responsive monochrome UI, six core screens, local non-secret configuration drafting, and clean provider gateway boundaries. Live inference, model catalogue syncing, streaming responses, and Android Keystore credential storage are **not active yet** and are intentionally scheduled for Phase 2 without mock or fabricated integrations.

---

## Product Identity

| Property | Value |
| :--- | :--- |
| **App Name** | Sypher Labs |
| **Descriptor** | Intelligence Workspace |
| **Package / Application ID** | `labs.sypher.app` |
| **Version** | `0.1.0` (`versionCode = 1`) |
| **Visual Language** | Strictly monochrome (black, white, neutral grayscale) with Light & Dark themes |

---

## Implemented Screens (`v0.1.0`)

1. **Dashboard** — Workspace overview, readiness metrics, interactive getting-started checklist, module shortcuts, and honest architecture roadmap.
2. **Discover** — Interactive filter/search shell with an honest unlinked/empty state explaining that live model catalogue integration arrives in Phase 2.
3. **Chat** — Responsive prompt-drafting workspace with IME-aware composer, starter templates, and an explicit unavailable-provider guard until a real provider is connected.
4. **Agents** — Blueprint authoring foundation allowing creation, validation, editing, duplication, and deletion of agent directives while honestly blocking live execution.
5. **Connections** — Non-secret provider endpoint configuration manager supporting OpenAI-compatible APIs, custom base URLs, cloud endpoints, self-hosted LAN servers, and on-device runtime placeholders, backed by `EndpointValidator` and explicit Keystore posture notices.
6. **Settings** — Persisted theme selection (`System` / `Light` / `Dark`), workspace density & technical-detail toggles, security posture overview, workspace reset, and release info.

---

## Technology Stack

- **Language:** Kotlin `2.1.21`
- **UI:** Jetpack Compose + Material 3 (`androidx.compose:compose-bom:2025.05.00`)
- **Build System:** Gradle `8.11.1` (Kotlin DSL + Version Catalog)
- **Android Gradle Plugin:** `8.10.1`
- **SDK Levels:** `compileSdk 35`, `targetSdk 35`, `minSdk 26`
- **JVM Target:** JDK `17`
- **Persistence:** Jetpack DataStore Preferences (strictly non-secret workspace preferences and draft metadata)

---

## Building Locally

### Prerequisites

- **JDK 17** (`JAVA_HOME` configured)
- **Android SDK 35** (`platforms;android-35` and `build-tools;35.0.0`, with `ANDROID_HOME` / `ANDROID_SDK_ROOT` or `local.properties`)
- Network access to Google Maven and Maven Central on first dependency resolution

### Commands

```bash
# Verify Gradle 8.11.1 wrapper
./gradlew --version

# Run JVM unit tests
./gradlew testDebugUnitTest

# Run Android Lint checks
./gradlew lintDebug

# Build the debug APK
./gradlew assembleDebug
```

The debug APK is generated at:
`app/build/outputs/apk/debug/app-debug.apk`

---

## Current Limitations (`v0.1.0`)

- **No Live Network Inference:** `Sypher Labs v0.1.0` does not declare `INTERNET` permissions or send live HTTP/SSE requests.
- **No Plaintext Credentials:** API key entry and storage are intentionally disabled until Phase 2 implements hardware-backed **Android Keystore** sealing (`CredentialVault`).
- **No Fabricated Data:** No placeholder model cards, fake connection checks, or simulated AI responses exist anywhere in the codebase.

---

## Documentation & CI

- **Architecture:** [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)
- **Roadmap:** [`docs/ROADMAP.md`](docs/ROADMAP.md)
- **GitHub Actions CI:** [`.github/workflows/android-ci.yml`](.github/workflows/android-ci.yml) — runs unit tests, lint, and debug APK assembly on JDK 17 + Android SDK 35 + Gradle 8.11.1 and uploads the debug APK artifact.
