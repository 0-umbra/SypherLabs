# Sypher Labs — Architecture (`v0.2.0`)

## Overview

Sypher Labs preserves strict separation across presentation (`ui/`), domain contracts (`domain/`), dependency wiring (`di/`), and platform/network/storage adapters (`data/`). Phase 2 introduces hardware-backed Keystore credential sealing, hardened HTTP/SSE networking, live `/models` indexing, and persistent streaming chat without coupling UI screens to OkHttp or AndroidKeyStore internals.

---

## Package Structure (`labs.sypher.app`)

```text
labs.sypher.app
├── SypherApplication.kt                    # Application holding AppContainer
├── MainActivity.kt                         # Edge-to-edge host + live monochrome ThemeMode binding
├── di/
│   └── AppContainer.kt                     # Manual DI graph & ViewModel factories
├── domain/
│   ├── model/                              # ProviderGatewayModels, ChatModels, ModelCatalogModels, AgentModels, UserPreferences
│   ├── gateway/                            # ProviderGateway, ProviderGatewayRegistry, CredentialVault, EndpointValidator
│   └── repository/                         # PreferencesRepository, ConnectionRepository, ModelCatalogRepository, ChatRepository, AgentRepository
├── data/
│   ├── gateway/
│   │   ├── AndroidKeystoreCredentialVault.kt
│   │   ├── OpenAiCompatibleGateway.kt
│   │   └── Phase2ProviderGatewayRegistry.kt
│   ├── network/
│   │   ├── SsrfGuardedDns.kt
│   │   ├── OpenAiWireModels.kt
│   │   ├── SseStreamParser.kt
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

## Security & Persistence Design

### 1. Android Keystore Vault (`AndroidKeystoreCredentialVault`)
- **Key Storage:** Uses `AndroidKeyStore` (`AES/GCM/NoPadding`, 256-bit key, randomized IV enforcement).
- **Ciphertext Persistence:** Encrypted `{ ivBase64, ciphertextBase64 }` blobs reside in a dedicated `sypher_credential_vault` Preferences DataStore, separate from `sypher_workspace_prefs`. Both are excluded from Android cloud backup and device transfer (`android:allowBackup="false"`, `xml/backup_rules.xml`, `xml/data_extraction_rules.xml`).
- **AAD Binding & Buffer Zeroing:** `connectionId` is bound via `Cipher.updateAAD`. Secret inputs (`storeCredential`) and scoped reads (`withCredential`) convert `CharArray` directly to/from UTF-8 `ByteArray` via NIO buffers without creating persistent `String` copies in the vault, wiping all `CharArray` and `ByteArray` buffers in `finally` blocks.
- **Key Invalidation Recovery:** On `KeyPermanentlyInvalidatedException`, `UnrecoverableKeyException`, or `AEADBadTagException`, reads fail closed (`CredentialUseResult.Invalidated`). New writes purge unreadable orphaned blobs and rotate the master key rather than degrading to plaintext.

### 2. Endpoint & Transport Hardening (`EndpointValidator`, `ProviderHttpClientFactory`, `SsrfGuardedDns`)
- **Manifest & Network Security Config:** `AndroidManifest.xml` declares `INTERNET` and `@xml/network_security_config`. `network_security_config.xml` enforces `<base-config cleartextTrafficPermitted="false">` (system trust anchors only) and permits cleartext HTTP solely for explicit loopback hosts (`localhost`, `127.0.0.1`, `10.0.2.2`).
- **Pre-Flight Validation:** Rejects embedded `user:pass@` URL credentials, query/fragment strings, `http://` on `CLOUD_API` or remote hosts, link-local metadata (`169.254.0.0/16`, `fe80::/10`), multicast/unspecified addresses, and authentication credentials on non-loopback HTTP.
- **Redirect & Host Isolation:** OkHttp clients set `followRedirects(false)` and `followSslRedirects(false)` and reject any HTTP 3xx status before credentials can be forwarded.
- **DNS / SSRF Guard:** `SsrfGuardedDns` verifies that queried hostnames match the configured endpoint host, always rejects link-local/multicast/unspecified IPs, and rejects loopback/private IPs when connecting to remote public hostnames.

### 3. OpenAI-Compatible Gateway & Streaming (`OpenAiCompatibleGateway`, `SseStreamParser`)
- **Supported Wire Endpoints:**
  - `GET /models` (or `/v1/models` when configured base URL has no path) for connection probing and model discovery.
  - `POST /chat/completions` (or `/v1/chat/completions`) for streaming SSE (`stream = true`) and explicit non-streaming JSON fallback (`stream = false` or `Content-Type: application/json`).
- **Cancellation:** `streamCompletion` binds `currentCoroutineContext().job.invokeOnCompletion` and `suspendCancellableCoroutine.invokeOnCancellation` directly to `okhttp3.Call.cancel()`, closing the socket immediately when the user cancels a response.
- **Stream Error & Truncation Semantics:** Handles SSE comments, multi-line `data:` blocks, `[DONE]`, mid-stream `{"error": ...}` envelopes, malformed JSON chunks, and unexpected EOF without `[DONE]` or `finish_reason`.
- **Safe Retries:** Only idempotent `GET /models` probes perform at most one bounded retry on transient network/timeout/5xx conditions; `POST /chat/completions` never auto-retries silently and instead surfaces retryable `ChatMessageStatus.FAILED` / `CANCELLED` turns in Chat UI.

### 4. Structured DataStore Persistence
- `DataStoreConnectionProfileStore`, `DataStoreAgentBlueprintStore`, and `DataStoreChatHistoryStore` serialize models cleanly via `kotlinx.serialization.json` with `ignoreUnknownKeys = true` and one-way migration support for `v0.1.0` connection/agent records.
- `ConnectionRepository` updates connection status (`DRAFT_UNVERIFIED`, `VERIFIED`, `PROBE_FAILED`, `INVALID_CONFIGURATION`, `GATEWAY_PENDING`), `LastProbeInfo`, and discovered `ModelDescriptor`s atomically in single DataStore transactions.

---

## Adding Future Provider Adapters (Phase 3+)

To integrate a new non-OpenAI provider (such as Anthropic Messages, Google Gemini, or a local GGUF runtime):
1. Implement `ProviderGateway` (`probeConnection`, `fetchCatalog`, `streamCompletion`, `sendCompletion`) in `data/gateway/`.
2. Reuse `CredentialVault.withCredential` and `ProviderHttpClientFactory` / `SsrfGuardedDns` so every adapter inherits Keystore sealing, redirect protection, and SSRF controls.
3. Register the new adapter in `ProviderGatewayRegistry` (`Phase2ProviderGatewayRegistry`) and set `isOperationalInCurrentVersion = true` on its `ProviderDescriptor`.
