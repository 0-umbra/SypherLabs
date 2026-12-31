# Sypher Labs — Intelligence Workspace (`v0.2.0`)

**Sypher Labs** (`labs.sypher.app`) is an independent, native Android AI platform built with Kotlin, Jetpack Compose, and Material 3 under a strictly monochrome visual language.

> **Status (`v0.2.0` Phase 2 — Real OpenAI-Compatible Integration):** Sypher Labs now connects end-to-end to real **OpenAI-compatible** HTTP/HTTPS REST + Server-Sent Events (SSE) providers (`/v1/models` and `/v1/chat/completions`), seals API credentials with **Android Keystore AES-256-GCM**, enforces strict network/SSRF/redirect protections, and persists multi-turn chat history locally. Proprietary non-OpenAI provider protocols, autonomous agent execution, and on-device `local://` runtimes remain intentionally deferred to Phases 3 and 4 without fake adapters.

---

## Product Identity

| Property | Value |
| :--- | :--- |
| **App Name** | Sypher Labs |
| **Descriptor** | Intelligence Workspace |
| **Package / Application ID** | `labs.sypher.app` |
| **Version** | `0.2.0` (`versionCode = 2`) |
| **Visual Language** | Strictly monochrome (black, white, neutral grayscale) with Light & Dark themes |

---

## Implemented Screens (`v0.2.0`)

1. **Dashboard** — Workspace overview, verified connection & discovered model readiness metrics, interactive onboarding checklist, module shortcuts, and honest architecture roadmap.
2. **Discover** — Live `/v1/models` catalogue across verified connections with search, category filters, and one-tap active model selection.
3. **Chat** — Persistent multi-turn streaming SSE chat connected to the active verified connection and model, with live token rendering, immediate mid-stream cancellation, typed error diagnostics, safe turn retry, and strict unverified-provider blocking.
4. **Agents** — Blueprint authoring foundation for reusable system directives, execution modes, and reasoning presets (live agent execution remains Phase 4).
5. **Connections** — Provider connection manager with OpenAI-compatible endpoint validation, custom header auth, masked Keystore API-key entry (never re-displayed after saving), `Test Connection` live probing, discovered model previews, and active connection switching.
6. **Settings** — Persisted theme selection (`System` / `Light` / `Dark`), workspace density & technical-detail toggles, Android Keystore posture overview, full workspace reset, and release scope info.

---

## Configuring an OpenAI-Compatible Endpoint

1. Open **Connections** and tap **Add Connection** (or choose a quick-start template).
2. Select the gateway type (**OpenAI-Compat**, **Custom URL**, **Cloud API**, or **Self-Hosted**).
3. Enter a **Display Name** and **Base URL**:
   - Standard OpenAI-compatible URLs ending in a path (such as `https://api.example.com/v1` or `https://openrouter.ai/api/v1`) append `/models` and `/chat/completions`.
   - Root URLs without a path (such as `https://api.example.com`) append `/v1/models` and `/v1/chat/completions`.
4. Choose an authentication mode and enter your credential if required.
5. Tap **Save**, then tap **Test Connection**. A connection transitions to **Verified** only after a real authenticated `GET /models` call succeeds.
6. Select an active model from **Discover** or the **Chat** header picker and begin chatting.

---

## Supported Authentication Modes

| Mode | Wire Header | Notes |
| :--- | :--- | :--- |
| **Bearer Token (Keystore)** | `Authorization: Bearer <secret>` | Default for OpenAI-compatible cloud and proxy endpoints. |
| **API Key Header (Keystore)** | `<custom-header>: <secret>` | Supports provider-specific headers (e.g., `x-api-key`, `api-key`). Reserved hop-by-hop headers are rejected. |
| **No Credential** | *(None)* | Intended for isolated loopback servers (e.g., `http://127.0.0.1:11434/v1`) without authentication. |

---

## How Credential Encryption Works

- **Hardware/OS Master Key:** `AndroidKeystoreCredentialVault` generates a 256-bit AES-GCM key (`sypher_labs_vault_master_v1`) confined inside `AndroidKeyStore` (`PURPOSE_ENCRYPT | PURPOSE_DECRYPT`, randomized IV required).
- **Encrypted Storage Only:** Only the Base64 IV and AES-GCM ciphertext are written to a dedicated Jetpack DataStore (`sypher_credential_vault`), excluded from Android cloud backup and device transfers (`allowBackup="false"` and `xml/backup_rules.xml` / `xml/data_extraction_rules.xml`). Raw API keys are never persisted in preferences or displayed back in the UI after saving.
- **Record Integrity Binding:** Each encrypted record binds its `connectionId` as GCM Additional Authenticated Data (AAD), preventing ciphertext transplantation across connections.
- **Scoped Access & Memory Zeroisation:** Secrets enter and leave the vault strictly via `CharArray` buffers (`withCredential`) and are wiped (`\u0000`) inside `finally` blocks immediately after building HTTP headers.
- **Fail-Closed Invalid Key Handling:** If Android Keystore keys are missing or permanently invalidated (for example, after lock-screen changes), the vault reports `KEYSTORE_INVALIDATED` / `Invalidated` and never falls back to plaintext storage.

---

## Model Discovery Behaviour

- **Real Endpoint Introspection Only:** Sypher Labs queries `GET /models` (or `/v1/models`) on verified OpenAI-compatible endpoints and parses returned `id`, `name`, `owned_by`, and optional `context_length` fields.
- **Zero Fabricated Models:** No hardcoded or placeholder model lists are displayed. If no connection is verified yet, **Discover** honestly explains how to configure and verify an endpoint.
- **Status Reset on Edit:** Modifying an endpoint's URL, gateway type, authentication scheme, or credential resets its status to `Draft · Unverified` and clears cached models until re-verified.

---

## Network Security & Known Limitations

### Enforced Protections
- **Strict HTTPS Default:** `res/xml/network_security_config.xml` sets `cleartextTrafficPermitted="false"` globally and trusts system certificates only.
- **Loopback vs. Private LAN Separation:** `network_security_config.xml` allows cleartext HTTP only for explicit loopback/emulator hosts (`localhost`, `127.0.0.1`, `10.0.2.2`).
- **Blocked Credentials Over Non-Loopback HTTP:** Sending Bearer or custom-header credentials over non-loopback `http://` URLs is blocked at both validation and request-execution layers.
- **No Redirect Credential Leaks:** Automatic HTTP redirects (`followRedirects`, `followSslRedirects`) are disabled; 3xx responses fail immediately with `SecurityBlocked`.
- **SSRF & DNS Rebinding Guard:** `SsrfGuardedDns` verifies that resolved hostnames match the configured endpoint host, always blocks link-local (`169.254.0.0/16`, `fe80::/10`), multicast, and `0.0.0.0`, and blocks loopback/private IP resolution for remote hostnames.
- **Redacted Logging:** No HTTP header or request-body logger is attached, and error messages sanitize provider payloads without exposing credentials.

### Current Limitations (`v0.2.0`)
- **OpenAI-Compatible Endpoints Only:** Not every AI provider is supported. Only endpoints implementing OpenAI-compatible `/v1/models` and `/v1/chat/completions` (REST + SSE) are supported in Phase 2. Proprietary non-OpenAI schemas (e.g., native Anthropic Messages API or native Gemini REST API) require an OpenAI-compatible gateway or Phase 3 adapters.
- **Android LAN Cleartext Restriction:** Because Android's `network_security_config.xml` enforces strict cleartext blocking for arbitrary runtime IP addresses, direct `http://192.168.x.x` LAN servers without TLS are rejected by the OS socket policy unless fronted by HTTPS (reverse proxy / Tailscale) or accessed over loopback/ADB reverse (`http://127.0.0.1:<port>`).
- **Agent Execution & On-Device Runtime:** Agent blueprint execution, tool calling, and `local://` on-device inference remain deferred to Phase 4.

---

## Technology Stack & Building

- **Kotlin:** `2.1.21` (`kotlinx-serialization-json` `1.8.1`)
- **UI:** Jetpack Compose + Material 3 (`androidx.compose:compose-bom:2025.05.00`)
- **Networking:** OkHttp `4.12.0` (`MockWebServer` `4.12.0` for tests)
- **Build System:** Gradle `8.11.1`, AGP `8.10.1`, JDK `17`, Android SDK `compileSdk 35` / `targetSdk 35` / `minSdk 26`

```bash
./gradlew --version
./gradlew testDebugUnitTest
./gradlew lintDebug
./gradlew assembleDebug
```

Debug APK path: `app/build/outputs/apk/debug/app-debug.apk`
