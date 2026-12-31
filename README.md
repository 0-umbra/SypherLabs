# Sypher Labs — Intelligence Workspace (`v0.2.0`)

**Sypher Labs** (`labs.sypher.app`) is an independent, native Android AI platform built with Kotlin, Jetpack Compose, and Material 3 under a strictly monochrome visual language.

> **Status (`v0.2.0` Phase 2 — Hardened OpenAI-Compatible Integration):** Sypher Labs connects end-to-end to real **OpenAI-compatible** HTTP/HTTPS REST + Server-Sent Events (SSE) providers (`/v1/models` and `/v1/chat/completions`), seals API credentials with **Android Keystore AES-256-GCM**, enforces strict endpoint/SSRF/redirect/response-size protections, and persists multi-turn chat history locally. Proprietary non-OpenAI provider protocols, autonomous agent execution, and on-device `local://` runtimes remain intentionally deferred to Phases 3 and 4 without fake adapters.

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
   - Cleartext `http://` URLs are accepted **only** for Android's explicitly permitted loopback hosts (`http://localhost`, `http://127.0.0.1`, or `http://10.0.2.2`) on non-`CLOUD_API` connections. All other hosts—including private LAN IPs—require `https://`.
4. Choose an authentication mode and enter your credential if required.
5. Tap **Save**, then tap **Test Connection**. A connection transitions to **Verified** only after a real authenticated `GET /models` call succeeds.
6. Select an active model from **Discover** or the **Chat** header picker and begin chatting.

---

## Supported Authentication Modes

| Mode | Wire Header | Notes |
| :--- | :--- | :--- |
| **Bearer Token (Keystore)** | `Authorization: Bearer <secret>` | Default for OpenAI-compatible cloud and proxy endpoints. |
| **API Key Header (Keystore)** | `<custom-header>: <secret>` | Supports provider-specific headers (e.g., `x-api-key`, `api-key`). Reserved hop-by-hop headers and control/non-ASCII secret characters are rejected. |
| **No Credential** | *(None)* | Intended for local loopback servers (e.g., `http://127.0.0.1:11434/v1`) without authentication. |

---

## How Credential Encryption Works

- **AndroidKeyStore Master Key:** `AndroidKeystoreCredentialVault` generates a 256-bit AES-GCM key (`sypher_labs_vault_master_v1`) inside `AndroidKeyStore` (`PURPOSE_ENCRYPT | PURPOSE_DECRYPT`, randomized IV enforcement). Hardware TEE/StrongBox backing depends on device support and is not separately attested in `v0.2.0`.
- **Encrypted Storage Only:** Only the Base64 randomized IV and AES-GCM ciphertext (with 128-bit authentication tag) are written to a dedicated Jetpack DataStore (`sypher_credential_vault`), excluded from Android cloud backup and device transfers (`allowBackup="false"` and `xml/backup_rules.xml` / `xml/data_extraction_rules.xml`). Raw API keys are never persisted in preferences or displayed back in the UI after saving.
- **Record Integrity Binding:** Each encrypted record binds its `connectionId` as GCM Additional Authenticated Data (AAD), preventing ciphertext swapping across connections and detecting tampering via `AEADBadTagException`.
- **Scoped Access & Buffer Wiping:** Vault inputs and reads use `CharArray` and `ByteArray` buffers (`withCredential`) that are overwritten with zeros inside `finally` blocks immediately after encryption or HTTP header construction.
- **Fail-Closed Invalid Key & Integrity Handling:** `credentialStatus()` authenticates the AES-256-GCM ciphertext, IV, authentication tag, and `connectionId` AAD against the Keystore key (wiping transient decrypted bytes immediately without creating `CharArray`/`String` values). Missing, tampered, malformed, AAD-mismatched, or permanently invalidated Keystore records report `INVALIDATED` / `KEYSTORE_INVALIDATED` and fail closed with zero plaintext fallback.

---

## Response-Size & Streaming Safety Limits

All network payloads are read using bounded chunked readers (`GatewayResponseLimits`) and bounded SSE line/event scanning (`SseStreamParser`) to prevent memory exhaustion:

| Boundary | Hard Limit | Behavior When Exceeded |
| :--- | :--- | :--- |
| **Model Catalogue JSON (`/models`)** | `2 MiB` (`2,097,152` bytes) | Fails immediately with non-retryable `GatewayFailure.ResponseTooLarge` |
| **Chat Completion JSON (`/chat/completions`)** | `1 MiB` (`1,048,576` bytes) | Fails immediately with non-retryable `GatewayFailure.ResponseTooLarge` |
| **HTTP Error Response Body** | `64 KiB` (`65,536` bytes) | Fails immediately with `GatewayFailure.ResponseTooLarge` |
| **Single SSE Line** | `64 KiB` (`65,536` bytes) | Terminates stream with `GatewayFailure.ResponseTooLarge` before buffering full line |
| **Single SSE Event (`data:` buffer)** | `256 KiB` (`262,144` bytes) | Terminates stream with `GatewayFailure.ResponseTooLarge` |
| **Accumulated Streaming Assistant Output** | `1 MiB` (`1,048,576` bytes / chars) | Terminates stream cleanly and persists failed assistant turn (`retryable = false`) |
| **Total SSE Wire Stream** | `4 MiB` (`4,194,304` bytes) | Terminates stream with `GatewayFailure.ResponseTooLarge` |

---

## Model Discovery Behaviour

- **Real Endpoint Introspection Only:** Sypher Labs queries `GET /models` (or `/v1/models`) on verified OpenAI-compatible endpoints and parses returned `id`, `name`, `owned_by`, and optional `context_length` fields.
- **Zero Fabricated Models:** No hardcoded or placeholder model lists are displayed. If no connection is verified yet, **Discover** honestly explains how to configure and verify an endpoint.
- **Status Reset on Edit:** Modifying an endpoint's URL, gateway type, authentication scheme, or credential resets its status to `Draft · Unverified` and clears cached models until re-verified.

---

## Network Security & Known Limitations

### Enforced Protections
- **Strict HTTPS Default & Cleartext Parity:** `res/xml/network_security_config.xml` sets `cleartextTrafficPermitted="false"` globally (system CAs only) and allows cleartext HTTP solely for `localhost`, `127.0.0.1`, and `10.0.2.2`. `EndpointValidator` and `ProviderHttpClientFactory` enforce the exact same rule, pairing `ConnectionSpec.MODERN_TLS` for HTTPS endpoints with `ConnectionSpec.CLEARTEXT` strictly for permitted loopback endpoints.
- **Strict URL & IP Parsing:** Rejects embedded `user:pass@` URL credentials, query strings, fragments, trailing host dots, IPv6 zone IDs (`%`), obfuscated IP encodings (hex/octal/integer), path traversal segments (`.`, `..`), backslashes, private-LAN/remote HTTP, link-local/cloud metadata (`169.254.0.0/16`, `fe80::/10`), multicast, CGNAT (`100.64.0.0/10`), IPv4-mapped/NAT64 literals, and unspecified addresses (`0.0.0.0`, `::`).
- **No Redirect Credential Leaks:** Automatic HTTP redirects (`followRedirects`, `followSslRedirects`) are disabled; 3xx responses fail immediately with `GatewayFailure.SecurityBlocked` before following any `Location` header.
- **SSRF & DNS Rebinding Guard:** `SsrfGuardedDns` verifies that queried hostnames match the configured endpoint host, pins all configured loopback endpoints (`localhost`, `127.0.0.1`, `[::1]`, `10.0.2.2` over **both** `http://` and `https://`) strictly to loopback/emulator-bridge addresses (`loopbackOnly`), preserves private-LAN HTTPS (`HTTPS_LOCAL_OR_LAN`), and rejects loopback, private, CGNAT, link-local, multicast, or unspecified resolutions on remote endpoints.
- **Sanitized Error Output:** Zero `Log.*` or HTTP header/body loggers exist in production code, and provider error messages strip control characters and redact `Bearer` tokens before reaching the UI or persisted chat records.
- **Non-Cancellable Terminal Turn Persistence:** Interrupted or user-cancelled streaming turns persist accurate `COMPLETED`, `FAILED`, or `CANCELLED` records via `NonCancellable` DataStore transactions.

### Honest Remaining Security & Feature Limitations (`v0.2.0`)
- **Unavoidable JVM / Kotlin `String` Allocations:** While `AndroidKeystoreCredentialVault`, `FoundationConnectionRepository`, and `ConnectionsViewModel` wipe `CharArray` and `ByteArray` buffers after use, Jetpack Compose `OutlinedTextField` state in the Connection Editor and OkHttp's `Request.Builder.header(name, value)` API require immutable `String` values that stay in JVM heap memory until garbage-collected.
- **Unverified Keystore Hardware Backing / Biometric Gating:** Key generation uses `AndroidKeyStore` without StrongBox fallback/attestation checks (`KeyInfo.getSecurityLevel`) or `setUserAuthenticationRequired` biometric prompts.
- **System CA Trust Without Certificate Pinning:** TLS validates against Android system trust anchors; user-added CAs and custom certificate pinning are not configured.
- **Unencrypted Chat & Config Metadata:** Conversation history, agent blueprints, and non-secret connection profiles are stored in app-private Preferences DataStore (excluded from cloud backup/device transfer), not encrypted via AES-GCM.
- **OpenAI-Compatible Endpoints Only:** Proprietary non-OpenAI APIs (e.g., native Anthropic Messages or Gemini REST) require Phase 3 adapters or an OpenAI-compatible gateway.
- **Agent Execution & On-Device Runtime:** Agent workflow execution, tool calling, and `local://` on-device inference remain deferred to Phase 4.

---

## Automated Tests & Verification

CI runs `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon --stacktrace` covering:
- **`EndpointValidatorTest`** — URL normalization, cleartext parity (`localhost`/`127.0.0.1`/`10.0.2.2` vs LAN/remote HTTP), pure-Kotlin IPv4/IPv6 parsing, obfuscated IP/zone-ID/path-traversal rejection, private/metadata/CGNAT/NAT64 blocking, and DNS `loopbackOnly` guards.
- **`AndroidKeystoreCredentialVaultTest`** — AES-256-GCM round-trip, distinct random IVs, `connectionId` AAD enforcement, tampered/truncated ciphertext rejection, malformed record handling, missing/invalidated key fail-closed behavior, and `CharArray` zeroing (using a JVM test `KeyMaterialProvider`).
- **`SseStreamParserTest` & `OpenAiCompatibleGatewayTest`** — `MockWebServer` `/models` and SSE `/chat/completions`, redirect blocking, SSRF DNS rebinding, `ConnectionSpec` verification, bearer redaction/error sanitization, bounded response-size rejections (`ResponseTooLarge`), split-byte chunked SSE parsing, and coroutine socket cancellation.
- **`DataStorePersistenceTest`**, **`Phase2RepositoriesAndViewModelsTest`**, & **`Phase2UiSmokeTest`** — Real DataStore persistence/corruption resilience, `NonCancellable` cancelled-turn persistence, runaway buffer limits, reactive ViewModel coordination, and Robolectric Compose UI smoke tests.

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
