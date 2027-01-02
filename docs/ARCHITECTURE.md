# Sypher Labs — Architecture (`v0.5.0`)

## Overview

Sypher Labs `v0.5.0` combines three cohesive AI execution planes inside a strictly monochrome Jetpack Compose Android workspace:
1. **On-Device Local AI (`LiteRT-LM 0.21.0`)**: Hardened offline `.litertlm` container verification, resumable HTTPS downloading, SAF import, native `liblitertlm_jni.so` execution (`Engine` / `Conversation`), hardware eligibility gating, and lifecycle recovery.
2. **Sypher Cloud Gateway (`backend/`)**: Key-free managed client sessions (Guest & Signed-In), cursor-paginated synced conversations, atomic quota reservations, and `FREE_ONLY` upstream routing.
3. **Direct BYOK Connections**: Native Anthropic Claude, Google Gemini, OpenAI-compatible, and OAuth Device-Flow gateways sealed in Android Keystore.

---

## Android Package Structure (`labs.sypher.app`)

```text
labs.sypher.app
├── SypherApplication.kt                    # Application holding AppContainer + TrimMemory hook
├── MainActivity.kt                         # Edge-to-edge host + live monochrome ThemeMode binding
├── di/
│   └── AppContainer.kt                     # Manual DI wiring WorkspaceDataMigrator, LocalModelRepository, SypherWorkspaceCoordinator, BYOK gateways, and resetAllWorkspaceData
├── domain/
│   ├── local/                              # LocalInferenceEngine, LocalInferenceEngineEvent, LocalPromptFormatter
│   ├── model/                              # LocalModelModels (+ CuratedLocalModels, DeviceHardwareProfile, LocalEngineStatus, LocalModelAvailability), ChatModels (+ ChatUnavailableReason), SypherCloudModels, ProviderGatewayModels, ModelCatalogModels, AgentModels, UserPreferences
│   ├── gateway/                            # ProviderGateway, ProviderGatewayRegistry, CredentialVault, EndpointValidator, FreeBillingPolicy
│   └── repository/                         # LocalModelRepository, SypherCloudRepository, PreferencesRepository, ConnectionRepository, ModelCatalogRepository, ChatRepository, AgentRepository
├── data/
│   ├── local/
│   │   ├── LocalModelIntegrity.kt          # 32-byte .litertlm binary preamble validation, SHA-256 verification, managed-path confinement, semver checks
│   │   ├── LocalModelStore.kt              # DataStoreLocalModelStore exposing integrity-checked installedModels, corruptedModels, and raw getPersistedModels()
│   │   ├── LocalModelDownloader.kt         # SSRF-hardened HTTPS Range downloader with streaming preamble fail-fast, disk headroom checks, and .bak atomic promotion
│   │   ├── DefaultLocalModelRepository.kt  # Generation-gated download/cancel/resume manager, hardened SAF .litertlm importer, preload/unload delegation, orphan staging cleanup
│   │   └── LiteRtLmLocalInferenceEngine.kt # Hardened Google LiteRT-LM v0.21.0 JNI wrapper (ModelInfo.from, ThinkingConfig, OpenCL->CPU fallback, :nocache fallback, bounded cancel drain, trim-memory unload)
│   ├── cloud/
│   │   ├── CloudSessionVault.kt            # Keystore-sealed Sypher Cloud access & refresh tokens + DataStore non-secret metadata
│   │   ├── SypherCloudWireModels.kt        # Kotlinx Serialization DTOs for /v1/auth/*, /v1/models, /v1/chat/stream, /v1/conversations*
│   │   └── SypherCloudApiClient.kt         # Hardened OkHttp/SSE client reusing EndpointValidator, ProviderHttpClientFactory, SseStreamParser & ProviderErrorSanitizer
│   ├── gateway/                            # LocalInferenceGateway, AndroidKeystoreCredentialVault, AnthropicClaudeGateway, GoogleGeminiGateway, OpenAiCompatibleGateway, Phase2ProviderGatewayRegistry
│   ├── network/                            # GatewayResponseLimits, HardenedProviderTransport, ProviderErrorSanitizer, SsrfGuardedDns, SseStreamParser, ProviderHttpClientFactory
│   ├── preferences/
│   │   └── DataStorePreferencesRepository.kt  # Persisted preferences + WorkspaceDataMigrator (non-destructive v1 -> v7)
│   └── repository/
│       ├── AccountScopedChatCacheStore.kt  # Strict per-userId local conversation & message DataStore cache (account_chat_cache_v4_<userId>)
│       ├── SypherWorkspaceCoordinator.kt   # Unified SypherCloudRepository + ChatRepository coordinator (Local readiness, Guest ephemeral, Signed-In sync, token refresh, guest transfer, BYOK routing)
│       ├── LiveModelCatalogRepository.kt   # Unified On-Device + Cloud + verified BYOK model discovery
│       ├── FoundationConnectionRepository.kt
│       ├── PersistentChatRepository.kt
│       └── FoundationAgentRepository.kt
└── ui/
    ├── theme/                              # Strictly monochrome tokens (R == G == B), typography, spacing
    ├── state/                              # AsyncState wrapper
    ├── components/                         # SypherMark, MonochromePrimitives, SypherTopBar (+ Account chip), AccountAccessSheet (AccountAccessDialog & GuestTransferDialog)
    ├── navigation/                         # SypherDestination, responsive NavigationBar/Rail, SypherNavHost
    └── screens/                            # dashboard, discover, chat (+ local engine controls & ChatUnavailableReason panels), agents, connections (+ On-Device .litertlm manager & corrupted recovery), settings (+ ViewModels)
```

---

## Backend Architecture (`backend/`)

```text
backend/
├── package.json                            # Node.js 22+ ESM package (`node:sqlite`, `node:crypto`, `node:http`, `node:test`, optional `pg`)
├── .env.example                            # Safe configuration template (no real secrets)
├── Dockerfile                              # Non-root production container build
├── render.yaml                             # Render Blueprint (Web Service targeting external Neon Postgres, FREE_ONLY)
├── migrations/                             # 001..004 SQLite + PostgreSQL schemas
├── src/
│   ├── index.mjs / server.mjs / migrate.mjs / config.mjs / httpHelpers.mjs
│   ├── crypto/                             # password.mjs (scrypt), tokens.mjs (HMAC-SHA256 JWT + SHA-256 refresh hashes)
│   ├── db/                                 # createStore.mjs, sqliteStore.mjs, postgresStore.mjs
│   ├── security/                           # rateLimiter.mjs, sanitize.mjs, validation.mjs
│   ├── upstream/                           # providerCatalog.mjs, providerRouter.mjs (OpenRouter, Groq, Gemini, Cloudflare)
│   └── routes/                             # health.mjs, auth.mjs, models.mjs, chat.mjs, conversations.mjs
└── test/                                   # auth, conversations, gateway, security, postgres, liveProviders, helpers
```

---

## Key Security, Integrity & Lifecycle Invariants (`v0.5.0`)

1. **On-Device `.litertlm` Integrity & Native Confinement:**
   - All `.litertlm` files are verified via `LocalModelIntegrity` before persistence and before native `Engine` construction: 32-byte binary header preamble (`"LITERTLM"` magic, `major_version == 1`, `header_end_offset` in `[32, 16384]` and `< fileLength`), canonical path confinement under app-private `local_models`, and full SHA-256 verification.
   - `ModelInfo.from(path)` inspects containers before accepting imports or opening an `Engine`, rejecting non-LLM containers (e.g. `ModelInfo.Embedding`) or containers requiring a newer runtime than bundled `0.21.0`.
   - Single-model resident `Engine` access is serialized behind `engineMutex` with `pendingDeferredCloses` tracking active streams, bounded cancel/decode timeouts, `ThinkingConfig(enableThinking = false)` defaults, non-blank output validation (failing closed on blank or token-budget-exhausted hidden reasoning), `:nocache` fallback when disk headroom is constrained for OpenCL/XNNPACK caches, and OpenCL `GPU -> CPU` fallback when GPU backend initialization fails.
   - `AndroidManifest.xml` declares optional `libvndksupport.so` and `libOpenCL.so` native libraries (`android:required="false"`) for GPU acceleration on supported Android devices.
   - Startup `DefaultLocalModelRepository` purges stale `custom-*.part` and `*.bak` files, validates resumable `.part` files, and delegates corrupted/missing persisted records to `corruptedModels` so `ConnectionsScreen` exposes one-tap cleanup without crashing.
2. **Hardware Telemetry Fail-Closed Gating:**
   - `DeviceHardwareProfile` reads genuine `ActivityManager` RAM/low-memory flags (`memoryTelemetryKnown = false` if unavailable rather than guessing from JVM `Runtime.maxMemory()`), `StatFs` available internal storage (`diskTelemetryKnown`), ABI support (`arm64-v8a` / `x86_64`), and background-cached native JNI availability (`isNativeRuntimeReady()`). Devices under 3,584 MB RAM or 32-bit ABIs fail closed cleanly.
3. **Chat Selection Stability During Local Warmup:**
   - Verified `LOCAL_INFERENCE` models stay `ActiveChatSelection.Ready` across `LocalEngineLifecycleState.UNLOADED -> INITIALIZING -> READY` transitions (surfacing engine status via `LocalModelAvailability` on `ChatScreen`), preventing `SypherWorkspaceCoordinator.messages` from switching back to Cloud/Guest history mid-turn.
4. **Key-Free Cloud Client, Sealed Tokens & Single-Flight Refresh:**
   - Upstream AI keys live solely in `backend/` environment variables. The Android client holds only Keystore-sealed JWT/refresh tokens (`CloudSessionVault`), serializing refresh rotations under `tokenMutex`.
5. **Mode, User Data & BYOK Boundaries:**
   - Guest chats stay in memory (`403 GUEST_NOT_ALLOWED` on `/v1/conversations*`), signed-in chats enforce `WHERE id = ? AND user_id = ?` + `account_chat_cache_v4_<userId>`, and BYOK endpoints reuse `EndpointValidator`, `ProviderHttpClientFactory`, `SsrfGuardedDns`, and `FreeBillingPolicy`.
