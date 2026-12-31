# Sypher Labs — Architecture (`v0.3.0`)

## Overview

Sypher Labs preserves strict separation across presentation (`ui/`), domain contracts (`domain/`), dependency wiring (`di/`), and platform/network/storage adapters (`data/`). Phase 3 extends the shared gateway transport, bounded SSE framing, credential vault, and usage telemetry abstractions to support native **Anthropic Claude** and **Google Gemini** alongside **OpenAI-compatible** providers without duplicating security or streaming infrastructure.

---

## Package Structure (`labs.sypher.app`)

```text
labs.sypher.app
├── SypherApplication.kt                    # Application holding AppContainer
├── MainActivity.kt                         # Edge-to-edge host + live monochrome ThemeMode binding
├── di/
│   └── AppContainer.kt                     # Manual DI graph & ViewModel factories
├── domain/
│   ├── model/                              # ProviderGatewayModels, ChatModels (+ GatewayUsage), ModelCatalogModels, AgentModels, UserPreferences
│   ├── gateway/                            # ProviderGateway, ProviderGatewayRegistry, CredentialVault, EndpointValidator
│   └── repository/                         # PreferencesRepository, ConnectionRepository, ModelCatalogRepository, ChatRepository, AgentRepository
├── data/
│   ├── gateway/
│   │   ├── AndroidKeystoreCredentialVault.kt
│   │   ├── AnthropicClaudeGateway.kt       # Native Anthropic Messages API adapter
│   │   ├── GoogleGeminiGateway.kt          # Native Google Gemini GenerateContent adapter
│   │   ├── OpenAiCompatibleGateway.kt      # OpenAI-compatible adapter
│   │   └── Phase2ProviderGatewayRegistry.kt
│   ├── network/
│   │   ├── GatewayResponseLimits.kt
│   │   ├── HardenedProviderTransport.kt    # Shared validation, auth injection, redirect/SSRF, bounded read & cancellation layer
│   │   ├── ProviderErrorSanitizer.kt       # Control-char stripping & Bearer/API-key redaction
│   │   ├── SsrfGuardedDns.kt
│   │   ├── OpenAiWireModels.kt
│   │   ├── AnthropicWireModels.kt          # Anthropic DTOs, error parser & SSE event mapper
│   │   ├── GeminiWireModels.kt             # Gemini DTOs, error parser & SSE event mapper
│   │   ├── SseStreamParser.kt              # Shared bounded SSE frame reader + OpenAI chunk mapper
│   │   └── ProviderHttpClientFactory.kt
│   ├── preferences/
│   │   └── DataStorePreferencesRepository.kt
│   └── repository/
│       ├── FoundationConnectionRepository.kt
│       ├── LiveModelCatalogRepository.kt
│       ├── PersistentChatRepository.kt
│       └── FoundationAgentRepository.kt
└── ui/
    ├── theme/                              # Strictly monochrome tokens (R == G == B), typography, spacing
    ├── state/                              # AsyncState wrapper
    ├── components/                         # SypherMark, MonochromePrimitives, SypherTopBar
    ├── navigation/                         # SypherDestination, responsive NavigationBar/Rail, SypherNavHost
    └── screens/                            # dashboard, discover, chat, agents, connections, settings (+ ViewModels)
```

---

## Shared Transport & Multi-Provider Gateway Architecture

### 1. Shared Hardened Transport (`HardenedProviderTransport`)
All three network adapters (`OpenAiCompatibleGateway`, `AnthropicClaudeGateway`, `GoogleGeminiGateway`) delegate HTTP/SSE transport to `HardenedProviderTransport`:
- **Endpoint Validation, Query Allowlisting & Host/Port Pinning:** Runs `EndpointValidator.validate`, guarantees base URLs carry no raw query string or fragment, permits only compile-time `ApprovedQueryParam` entries explicitly allowlisted per endpoint (`after_id`/`limit` for Anthropic catalog, `pageToken`/`pageSize` for Gemini catalog, `alt=sse` for Gemini streaming), and verifies post-build scheme, host, port, and query integrity.
- **Credential Injection & Buffer Zeroing:** Retrieves credentials through `CredentialVault.withCredential`, checks HTTP header character validity, builds `Authorization: Bearer` or custom headers (`x-api-key`, `x-goog-api-key`, etc.), and zeroes temporary buffers in `finally`.
- **Redirect & SSRF Defense:** Uses `ProviderHttpClientFactory` (`followRedirects = false`, `followSslRedirects = false`, `ConnectionSpec.MODERN_TLS` vs `ConnectionSpec.CLEARTEXT` parity with `network_security_config.xml`, and `SsrfGuardedDns` pinning loopback/private/remote rules).
- **Bounded Reads, Paginated Discovery & Cooperative Cancellation:** Reads JSON bodies (`2 MiB` catalog page, `4 MiB` total / `20` pages max across paginated discovery, `1 MiB` completion, `64 KiB` errors) chunk-by-chunk, detects repeating pagination cursors or invalid cursor metadata, deduplicates model IDs cleanly, ties coroutine `invokeOnCompletion` and `suspendCancellableCoroutine.invokeOnCancellation` to `okhttp3.Call.cancel()`, and maps transport exceptions into typed `GatewayFailure` values.

### 2. Shared Bounded SSE Framing (`SseStreamParser.readFrames`)
`SseStreamParser.readFrames` provides one shared Okio framing engine supporting `event:` headers, multi-line `data:` buffers, comments (`:`), CRLF/LF/CR boundaries, per-line limits (`64 KiB`), per-event limits (`256 KiB`), total stream limits (`4 MiB`), and cooperative coroutine cancellation:
- **`SseStreamParser.parse`** decodes OpenAI `choices[].delta.content`, optional `usage`, and `[DONE]` / `finish_reason`.
- **`AnthropicSseParser.parse`** decodes Anthropic named events (`message_start`, `content_block_start`, `content_block_delta`, `message_delta`, `message_stop`, `ping`, `error`), merging `input_tokens` and `output_tokens` into `GatewayUsage` and detecting unexpected EOF before `message_stop`.
- **`GeminiSseParser.parse`** decodes Gemini `candidates[].content.parts` (excluding `thought == true` parts), `promptFeedback.blockReason`, `usageMetadata`, Google error envelopes/arrays, and completion/unexpected-drop handling.

### 3. Provider Protocol Mapping

- **`AnthropicClaudeGateway`**
  - Endpoints: `GET /v1/models` (cursor-paginated via `has_more` / `last_id` / `after_id` and optional `limit`) and `POST /v1/messages` (preserves user-configured path prefix when provided).
  - Headers: Keystore credential (`x-api-key` default or `Authorization: Bearer`) + `anthropic-version: 2023-06-01`.
  - Serialization: Folds `systemDirective` and any `SYSTEM` role messages into top-level `system`, maps `USER`/`ASSISTANT` turns while coalescing adjacent identical roles cleanly, and enforces explicit `max_tokens`.
- **`GoogleGeminiGateway`**
  - Endpoints: `GET /v1beta/models` (paginated via `nextPageToken` / `pageToken` and optional `pageSize`), `POST /v1beta/models/{model}:generateContent`, `POST /v1beta/models/{model}:streamGenerateContent?alt=sse`.
  - Headers: Keystore credential (`x-goog-api-key` default or `Authorization: Bearer`); API keys are **never** placed in URL query strings.
  - Safety & Mapping: Strictly requires `supportedGenerationMethods` to contain `"generateContent"` (rejecting missing or empty capability metadata), validates normalized model IDs against `EndpointValidator.isSafeModelPathSegment`, maps `systemInstruction`, translates `ASSISTANT` -> `"model"`, and emits `usageMetadata`.
- **`OpenAiCompatibleGateway`**
  - Preserves `/models` and `/chat/completions` contracts across `OPENAI_COMPATIBLE`, `CUSTOM_BASE_URL`, `CLOUD_API`, and `SELF_HOSTED`, adding optional `usage` telemetry parsing when returned by compatible servers.

### 4. Sanitization & Telemetry Persistence
- **`ProviderErrorSanitizer`** strips ASCII control characters, bounds length to 280 chars, and redacts `Bearer` tokens, `x-api-key` / `x-goog-api-key` / `api-key` header echoes, `key=` query strings, and `sk-ant-` / `AIza` key literals across all three adapters.
- **`PersistentChatRepository`** merges `GatewayStreamEvent.Usage` and terminal `GatewayStreamEvent.Completed.usage` into `ChatMessage` (`inputTokens`, `outputTokens`, `totalTokens`) and persists them via `NonCancellable` DataStore transactions with `ignoreUnknownKeys = true` backward compatibility for `v0.2.0` history records.
