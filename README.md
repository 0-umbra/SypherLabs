# Sypher Labs — Intelligence Workspace (`v0.3.0`)

**Sypher Labs** (`labs.sypher.app`) is an independent, native Android AI platform built with Kotlin, Jetpack Compose, and Material 3 under a strictly monochrome visual language.

> **Status (`v0.3.0` Phase 3 — Native Multi-Provider Support):** Sypher Labs integrates natively with **Anthropic Claude** (`/v1/models` and `/v1/messages`), **Google Gemini** (`/v1beta/models`, `:generateContent`, and `:streamGenerateContent?alt=sse`), and **OpenAI-compatible** HTTP/HTTPS REST + SSE providers (`/v1/models` and `/v1/chat/completions`). All API credentials are encrypted with **Android Keystore AES-256-GCM**, network paths enforce SSRF/redirect/cleartext/response-size limits, and multi-turn chat persists locally with per-turn token usage metadata. Autonomous agent execution, workflow automation, Model Battle, and on-device `local://` runtimes remain intentionally deferred to Phase 4 without fake adapters.

---

## Product Identity

| Property | Value |
| :--- | :--- |
| **App Name** | Sypher Labs |
| **Descriptor** | Intelligence Workspace |
| **Package / Application ID** | `labs.sypher.app` |
| **Version** | `0.3.0` (`versionCode = 3`) |
| **Visual Language** | Strictly monochrome (black, white, neutral grayscale) with Light & Dark themes |

---

## Supported AI Providers (`v0.3.0`)

| Provider | Discovery Endpoint | Chat / Generation Endpoint | Default Keystore Auth Header | Extras & Telemetry |
| :--- | :--- | :--- | :--- | :--- |
| **Anthropic Claude** | `GET /v1/models` | `POST /v1/messages` (SSE & JSON) | `x-api-key` (or Bearer) + `anthropic-version: 2023-06-01` | Top-level `system` instructions, alternating multi-turn collapsing, merged `input_tokens` + `output_tokens` usage telemetry |
| **Google Gemini** | `GET /v1beta/models` | `POST /v1beta/models/{model}:streamGenerateContent?alt=sse` & `:generateContent` | `x-goog-api-key` (or Bearer) — **never** `?key=` in URL | `systemInstruction`, `user`/`model` turn mapping, `generateContent` capability filter, `thought` part exclusion, `usageMetadata` telemetry |
| **OpenAI-Compatible / Custom / Cloud / Self-Hosted** | `GET /v1/models` | `POST /v1/chat/completions` (SSE & JSON) | `Authorization: Bearer` or custom header (or No Credential on loopback) | System/user/assistant roles, `usage` parsing when emitted by endpoint, self-hosted loopback support |

---

## Implemented Screens (`v0.3.0`)

1. **Dashboard** — Workspace overview, verified connection & discovered model readiness metrics, interactive onboarding checklist, module shortcuts, and honest architecture roadmap.
2. **Discover** — Live aggregated model catalogue across all verified connections (Claude, Gemini, OpenAI-compatible) with search, category filters, and one-tap active model selection.
3. **Chat** — Persistent multi-turn streaming SSE chat connected to the active verified provider and model, with live token rendering, per-turn token usage display, immediate mid-stream cancellation, typed error diagnostics, safe turn retry, and quick provider/model switching.
4. **Agents** — Blueprint authoring foundation for reusable system directives, execution modes, and reasoning presets (live autonomous execution remains Phase 4).
5. **Connections** — Multi-provider connection manager with quick-start templates (`Anthropic Claude`, `Google Gemini`, `OpenAI-Compatible`, `Self-Hosted Loopback`, `Custom Base URL`), masked Keystore API-key entry (never re-displayed after saving), `Test Connection` live probing, discovered model previews, and active connection switching.
6. **Settings** — Persisted theme selection (`System` / `Light` / `Dark`), workspace density & technical-detail toggles, Android Keystore posture overview, full workspace reset, and `v0.3.0` release scope info.

---

## Setting Up Providers

### 1. Anthropic Claude
1. Open **Connections** and tap **Add Connection** (or select the **Anthropic Claude** quick-start template).
2. `Base URL` defaults to `https://api.anthropic.com` and authentication defaults to `API Key Header (Keystore)` with `x-api-key`.
3. Paste your `sk-ant-...` API key (stored only as Android Keystore AES-256-GCM ciphertext), tap **Save**, and run **Test Connection**.
4. Sypher Labs queries `GET /v1/models` with `x-api-key` and `anthropic-version: 2023-06-01`, marks the profile **Verified**, and indexes your Claude models in **Discover** and **Chat**.

### 2. Google Gemini
1. Open **Connections** and tap **Add Connection** (or select the **Google Gemini** quick-start template).
2. `Base URL` defaults to `https://generativelanguage.googleapis.com` and authentication defaults to `API Key Header (Keystore)` with `x-goog-api-key`.
3. Paste your `AIza...` API key, tap **Save**, and run **Test Connection**.
4. Sypher Labs queries `GET /v1beta/models` (filtering to models supporting `generateContent`), sends credentials solely via HTTP header (never in URL query parameters), and indexes models into **Discover** and **Chat**.

### 3. OpenAI-Compatible / Self-Hosted Endpoints
1. Select **OpenAI-Compat**, **Custom URL**, **Cloud API**, or **Self-Hosted**.
2. URLs ending in a path (such as `https://api.example.com/v1`) append `/models` and `/chat/completions`; root URLs append `/v1/models` and `/v1/chat/completions`.
3. Cleartext `http://` URLs are permitted **only** for Android's explicitly allowed loopback hosts (`http://localhost`, `http://127.0.0.1`, `http://10.0.2.2`) on non-`CLOUD_API` endpoints.
4. Tap **Save**, then **Test Connection** to verify and discover models.

---

## How Credential Encryption Works

- **AndroidKeyStore Master Key:** `AndroidKeystoreCredentialVault` generates a 256-bit AES-GCM key (`sypher_labs_vault_master_v1`) inside `AndroidKeyStore` (`PURPOSE_ENCRYPT | PURPOSE_DECRYPT`, randomized IV enforcement). Hardware TEE/StrongBox backing depends on device support and is not separately attested.
- **Encrypted Storage Only:** Only the Base64 randomized IV and AES-GCM ciphertext (with 128-bit authentication tag) are written to a dedicated Jetpack DataStore (`sypher_credential_vault`), excluded from Android cloud backup and device transfers (`allowBackup="false"` and `xml/backup_rules.xml` / `xml/data_extraction_rules.xml`). Raw API keys are never persisted in preferences or displayed back in the UI after saving.
- **Record Integrity Binding:** Each encrypted record binds its `connectionId` as GCM Additional Authenticated Data (AAD), preventing ciphertext swapping across connections and detecting tampering via `AEADBadTagException`.
- **Scoped Access & Buffer Wiping:** Vault inputs and reads use `CharArray` and `ByteArray` buffers (`withCredential`) that are overwritten with zeros inside `finally` blocks immediately after encryption or HTTP header construction.
- **Fail-Closed Invalid Key & Integrity Handling:** `credentialStatus()` authenticates the AES-256-GCM ciphertext, IV, authentication tag, and `connectionId` AAD against the Keystore key. Missing, tampered, malformed, AAD-mismatched, or permanently invalidated Keystore records report `INVALIDATED` / `KEYSTORE_INVALIDATED` and fail closed with zero plaintext fallback.

---

## Response-Size & Streaming Safety Limits

All three provider adapters share `HardenedProviderTransport`, `GatewayResponseLimits`, and the bounded `SseStreamParser.readFrames` engine:

| Boundary | Hard Limit | Behavior When Exceeded |
| :--- | :--- | :--- |
| **Model Catalogue JSON (`/models`, per page)** | `2 MiB` (`2,097,152` bytes) | Fails immediately with non-retryable `GatewayFailure.ResponseTooLarge` |
| **Model Catalogue JSON (total across pages)** | `4 MiB` (`4,194,304` bytes) & `20` pages max | Stops pagination cleanly with `GatewayFailure.ResponseTooLarge` before fetching extra pages |
| **Chat Completion JSON** | `1 MiB` (`1,048,576` bytes) | Fails immediately with non-retryable `GatewayFailure.ResponseTooLarge` |
| **HTTP Error Response Body** | `64 KiB` (`65,536` bytes) | Fails immediately with `GatewayFailure.ResponseTooLarge` |
| **Single SSE Line** | `64 KiB` (`65,536` bytes) | Terminates stream with `GatewayFailure.ResponseTooLarge` before buffering full line |
| **Single SSE Event (`data:` buffer)** | `256 KiB` (`262,144` bytes) | Terminates stream with `GatewayFailure.ResponseTooLarge` |
| **Accumulated Streaming Assistant Output** | `1 MiB` (`1,048,576` bytes / chars) | Terminates stream cleanly and persists failed assistant turn (`retryable = false`) |
| **Total SSE Wire Stream** | `4 MiB` (`4,194,304` bytes) | Terminates stream with `GatewayFailure.ResponseTooLarge` |

---

## Model Discovery Behaviour & Honest Limitations

- **Real Endpoint Introspection & Pagination:** Sypher Labs displays only models returned by real authenticated endpoint calls (`GET /v1/models` with `has_more` / `last_id` / `after_id` cursor pagination for Anthropic, `GET /v1beta/models` with `pageSize` / `nextPageToken` / `pageToken` pagination for Gemini, and `GET /v1/models` for OpenAI-compatible servers). Duplicate model IDs across pages are deduplicated, repeating cursors and invalid pagination responses fail closed, and pagination enforces hard per-page, total-byte, and page-count bounds. Zero hardcoded or synthetic model lists are displayed.
- **Anthropic Context Window Metadata:** Anthropic's `GET /v1/models` schema returns `id` and `display_name` without a numeric context-window field; `contextWindowTokens` remains `null` rather than being guessed or hardcoded.
- **Gemini Model Filtering & Path Safety:** Gemini discovery strictly requires `supportedGenerationMethods` to contain `"generateContent"` (entries with missing, empty, or non-`generateContent` capabilities are rejected), `"models/"` prefixes are stripped for display, and every model identifier passes strict path-segment validation (`EndpointValidator.isSafeModelPathSegment`) before constructing `:generateContent` or `:streamGenerateContent` URLs.
- **Anthropic & Gemini Credential Requirement:** `EndpointValidator` rejects `AuthScheme.NONE_LOCAL` on native Anthropic and Gemini connections so API keys must be sealed in Keystore.
- **Unavoidable JVM / Kotlin `String` Allocations:** While Keystore vault buffers wipe `CharArray` and `ByteArray` values after use, Jetpack Compose `OutlinedTextField` state and OkHttp's `Request.Builder.header(name, value: String)` API require immutable `String` values that stay in JVM heap until garbage-collected.
- **System CA Trust Without Certificate Pinning:** TLS validates against Android system trust anchors; user-added CAs and custom pinning are not configured.
- **Unencrypted Chat & Config Metadata:** Conversation history, agent blueprints, and non-secret connection profiles reside in app-private DataStore (excluded from cloud backup/device transfer), not encrypted via AES-GCM.
- **Phase 4 Scope Deferred:** Agent execution, workflow automation, Model Battle, and `local://` on-device inference are not implemented in `v0.3.0`.

---

## Automated Tests & Verification

All unit and UI smoke tests use mock endpoints (`MockWebServer`) and an in-memory JVM test `KeyMaterialProvider` — **no real API keys or paid network calls are used in CI**.

CI runs `./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon --stacktrace`, covering:
- **`EndpointValidatorTest`** — URL normalization, cleartext parity (`localhost`/`127.0.0.1`/`10.0.2.2` vs LAN/remote HTTP), Anthropic & Gemini credential requirements, model path-segment safety, pure-Kotlin IPv4/IPv6 parsing, obfuscated IP/zone-ID/path-traversal rejection, private/metadata/CGNAT/NAT64 blocking, and DNS `loopbackOnly` guards.
- **`AndroidKeystoreCredentialVaultTest`** — AES-256-GCM round-trip, distinct random IVs, `connectionId` AAD enforcement, tampered/truncated ciphertext rejection, malformed record handling, missing/invalidated key fail-closed behavior, and `CharArray` zeroing.
- **`AnthropicClaudeGatewayTest`** — `MockWebServer` paginated `/v1/models` (`has_more`, `last_id`, `after_id`, `limit`, duplicate deduplication, malformed pagination/cursor cycle rejection, bounded page/total-size caps, cancellation mid-pagination) and `/v1/messages` SSE + JSON responses, `x-api-key` + `anthropic-version` headers, top-level `system` serialization, multi-turn collapsing, merged `input_tokens` + `output_tokens` usage telemetry, error mapping, secret redaction (`sk-ant-...`), redirect blocking, SSRF DNS rebinding, and immediate coroutine cancellation.
- **`GoogleGeminiGatewayTest`** — `MockWebServer` paginated `/v1beta/models` (`nextPageToken`, `pageSize`, `pageToken`, strict `generateContent` capability filtering rejecting missing/empty/incomplete entries, `models/` normalization, `inputTokenLimit`, duplicate deduplication, malformed pagination/cursor cycle rejection, bounded page/total-size caps, cancellation mid-pagination), `x-goog-api-key` header (asserting no `?key=` query params), `systemInstruction`, `user`/`model` turn mapping, `thought` part filtering, `usageMetadata`, safety `blockReason`, Google array error parsing, model-ID path-injection blocking, redirect blocking, SSRF DNS rebinding, size limits, and immediate coroutine cancellation.
- **`HardenedProviderTransportSecurityTest`**, **`SseStreamParserTest` & `OpenAiCompatibleGatewayTest`** — Strict `ApprovedQueryParam` URL allowlisting & parameter-smuggling guards, bounded SSE framing (`SseStreamParser.readFrames`), split-byte chunked SSE, optional OpenAI `usage` parsing, redirect blocking, SSRF guards, bearer redaction, size limits, and OpenAI regressions.
- **`DataStorePersistenceTest`**, **`Phase2RepositoriesAndViewModelsTest`**, **`Phase3MultiProviderIntegrationTest`**, & **`Phase2UiSmokeTest`** — Real DataStore persistence (including token usage telemetry and legacy v0.2.0 schema compatibility), multi-provider discovery & chat switching across Claude/Gemini/OpenAI, ViewModel coordination, and Robolectric Compose UI smoke tests.

---

## Technology Stack & Building

- **Kotlin:** `2.1.21` (`kotlinx-serialization-json` `1.8.1`)
- **UI:** Jetpack Compose + Material 3 (`androidx.compose:compose-bom:2025.05.00`)
- **Networking:** OkHttp `4.12.0` (`MockWebServer` `4.12.0` for tests)
- **Build System:** Gradle `8.11.1`, AGP `8.10.1`, JDK `17`, Android SDK `compileSdk 35` / `targetSdk 35` / `minSdk 26`

```bash
./gradlew --version
./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon --stacktrace
```

Debug APK path: `app/build/outputs/apk/debug/app-debug.apk`
