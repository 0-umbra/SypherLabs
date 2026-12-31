# Sypher Labs — Architecture (`v0.2.0`)

## Overview

Sypher Labs preserves strict separation across presentation (`ui/`), domain contracts (`domain/`), dependency wiring (`di/`), and platform/network/storage adapters (`data/`). Phase 2 introduces Android Keystore credential sealing, hardened HTTP/SSE networking with strict response-size bounds, live `/models` indexing, and persistent streaming chat without coupling UI screens to OkHttp or AndroidKeyStore internals.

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
│   │   ├── GatewayResponseLimits.kt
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
- **Key Storage:** Uses `AndroidKeyStore` (`AES/GCM/NoPadding`, 256-bit key, `setRandomizedEncryptionRequired(true)`). Hardware TEE or StrongBox backing depends on device support and is not explicitly attested in `v0.2.0`.
- **Ciphertext Persistence:** Encrypted `{ ivBase64, ciphertextBase64 }` blobs reside in a dedicated `sypher_credential_vault` Preferences DataStore, separate from `sypher_workspace_prefs`. Both are excluded from Android cloud backup and device transfer (`android:allowBackup="false"`, `xml/backup_rules.xml`, `xml/data_extraction_rules.xml`).
- **AAD Binding & Buffer Zeroing:** `connectionId` is bound via `Cipher.updateAAD`. `storeCredential` and `withCredential` validate IV lengths (`>= 12` bytes) and ciphertext GCM tag presence (`> 16` bytes), convert `CharArray` directly to/from UTF-8 `ByteArray` via NIO buffers, and wipe temporary buffers inside `finally` blocks.
- **Unavoidable `String` Boundary:** Jetpack Compose `OutlinedTextField` state in the Connection Editor and OkHttp's `Request.Builder.header(name, value: String)` require immutable JVM `String` objects outside the vault; header-value construction allocates at most one `String` immediately before sending and validates characters against HTTP header injection (`\r`, `\n`, control/non-ASCII).
- **Key Invalidation & Status Integrity Verification:** `credentialStatus()` authenticates the stored AES-256-GCM ciphertext, IV, 128-bit GCM tag, and `connectionId` AAD against the Android Keystore key (wiping the transient decrypted `ByteArray` in `finally` without creating `CharArray`/`String` copies). On missing keys, malformed records, tag/ciphertext/IV tampering, AAD mismatches, `KeyPermanentlyInvalidatedException`, or `UnrecoverableKeyException`, both `credentialStatus()` and `withCredential()` fail closed (`INVALIDATED` / `CredentialUseResult.Invalidated`). New writes purge unreadable orphaned blobs and rotate the master key rather than degrading to plaintext.

### 2. Endpoint & Transport Hardening (`EndpointValidator`, `ProviderHttpClientFactory`, `SsrfGuardedDns`)
- **Manifest & Network Security Config Parity:** `AndroidManifest.xml` declares `INTERNET` and `@xml/network_security_config`. `network_security_config.xml` sets `<base-config cleartextTrafficPermitted="false">` (system trust anchors only) and permits cleartext HTTP solely for `localhost`, `127.0.0.1`, and `10.0.2.2`. `EndpointValidator` mirrors this exact allowlist for non-`CLOUD_API` endpoints, rejecting LAN/remote `http://` and non-allowlisted loopback literals (`[::1]`, `127.0.0.2`) with explicit remediation guidance.
- **Pure-Kotlin URL & IP Validation:** Parses IPv4 and RFC 4291 IPv6 literals purely in Kotlin without triggering DNS lookups during validation. Rejects obfuscated IP notations (hex/octal/integer), trailing dots, IPv6 zone IDs (`%`), backslashes, path traversal (`.` / `..`), embedded `user:pass@`, queries/fragments, link-local metadata (`169.254.0.0/16`, `fe80::/10`), multicast, CGNAT (`100.64.0.0/10`), reserved `240/4`, IPv4-mapped/NAT64/site-local IPv6, and unspecified addresses (`0.0.0.0`, `::`).
- **Client Isolation, Redirect & DNS / SSRF Guard:** `ProviderHttpClientFactory` sets `followRedirects(false)` and `followSslRedirects(false)`, enforces explicit `ConnectionSpec.MODERN_TLS` (HTTPS, including `HTTPS_LOOPBACK` and `HTTPS_LOCAL_OR_LAN`) vs `ConnectionSpec.CLEARTEXT` (`HTTP_LOOPBACK` only), and attaches `SsrfGuardedDns`. `SsrfGuardedDns` checks host pinning, enforces `loopbackOnly` IP resolution across **all** configured loopback hosts regardless of HTTP vs HTTPS (preserving `10.0.2.2` emulator bridge semantics), preserves private-LAN HTTPS (`HTTPS_LOCAL_OR_LAN`), and blocks disallowed/private resolutions on remote hosts against DNS rebinding.

### 3. OpenAI-Compatible Gateway, Bounded Readers & Streaming (`OpenAiCompatibleGateway`, `SseStreamParser`, `GatewayResponseLimits`)
- **Supported Wire Endpoints:**
  - `GET /models` (or `/v1/models` when configured base URL has no path) for connection probing and model discovery.
  - `POST /chat/completions` (or `/v1/chat/completions`) for streaming SSE (`stream = true`) and explicit non-streaming JSON fallback (`stream = false` or `Content-Type: application/json`).
- **Response-Size Protection (`GatewayResponseLimits`):**
  - `maxModelCatalogBytes = 2 MiB`, `maxChatCompletionBytes = 1 MiB`, `maxErrorBodyBytes = 64 KiB` enforced chunk-by-chunk before decoding JSON.
  - `maxSseLineBytes = 64 KiB`, `maxSseEventBytes = 256 KiB`, `maxSseAccumulatedBytes = 1 MiB`, and `maxSseStreamBytes = 4 MiB` enforced inside `SseStreamParser` before reading unbounded lines or buffering unbounded deltas.
  - Exceeding any limit cancels reading and emits non-retryable `GatewayFailure.ResponseTooLarge`.
- **Error Sanitization & Zero Secret Logging:** `OpenAiErrorParser.sanitizeMessage` strips ASCII control characters and redacts `Bearer <token>` sequences; no `Log.*` calls or OkHttp wire loggers exist in `app/src/main/`.
- **Cancellation & Turn Finalization:** `streamCompletion` attaches `invokeOnCompletion` and `suspendCancellableCoroutine.invokeOnCancellation` directly to `okhttp3.Call.cancel()`. `PersistentChatRepository` serializes turn dispatches via a `Mutex`, clears `streamingDraft` before persisting to prevent duplicate LazyColumn keys, and wraps terminal `COMPLETED` / `FAILED` / `CANCELLED` `historyStore.append(...)` calls in `withContext(NonCancellable)`.
- **Safe Retries:** Only idempotent `GET /models` probes perform at most one bounded retry on transient network/timeout/5xx conditions; `POST /chat/completions` never auto-retries silently and disables retry on non-retryable `SecurityBlocked`, `ResponseTooLarge`, or `UnsupportedProvider` failures.

### 4. Structured DataStore Persistence
- `DataStoreConnectionProfileStore`, `DataStoreAgentBlueprintStore`, and `DataStoreChatHistoryStore` serialize models cleanly via `kotlinx.serialization.json` with `ignoreUnknownKeys = true` and one-way migration support for `v0.1.0` connection/agent records.
- `ConnectionRepository` updates connection status (`DRAFT_UNVERIFIED`, `VERIFIED`, `PROBE_FAILED`, `INVALID_CONFIGURATION`, `GATEWAY_PENDING`), `LastProbeInfo`, and discovered `ModelDescriptor`s atomically in single DataStore transactions.

---

## Adding Future Provider Adapters (Phase 3+)

To integrate a new non-OpenAI provider (such as Anthropic Messages, Google Gemini, or a local GGUF runtime):
1. Implement `ProviderGateway` (`probeConnection`, `fetchCatalog`, `streamCompletion`, `sendCompletion`) in `data/gateway/`.
2. Reuse `CredentialVault.withCredential`, `GatewayResponseLimits`, and `ProviderHttpClientFactory` / `SsrfGuardedDns` so every adapter inherits Keystore sealing, bounded payload reads, redirect protection, and SSRF controls.
3. Register the new adapter in `ProviderGatewayRegistry` (`Phase2ProviderGatewayRegistry`) and set `isOperationalInCurrentVersion = true` on its `ProviderDescriptor`.
