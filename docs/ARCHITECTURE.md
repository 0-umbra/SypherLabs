# Sypher Labs — Architecture (`v0.5.0`)

## Overview

Sypher Labs `v0.5.0` builds on the Phase 1–4 monochrome workspace, hardened multi-provider BYOK engine, and **Sypher Cloud** gateway with public deployment readiness hardening (`backend/` health DB checks, strict CORS allowlists, HSTS/CSP/CORP headers, PostgreSQL SSL & timeout config, filtered chat discovery, and real-provider integration harness) and Android client resilience (`WorkspaceDataMigrator` v5 non-destructive upgrade, cold-start REST timeout tuning, `Retry Sypher Cloud` empty-state recovery, and guest token quota visibility), while preserving 100% compatibility with direct **Anthropic Claude**, **Google Gemini**, and **OpenAI-compatible** BYOK connections.

---

## Android Package Structure (`labs.sypher.app`)

```text
labs.sypher.app
├── SypherApplication.kt                    # Application holding AppContainer
├── MainActivity.kt                         # Edge-to-edge host + live monochrome ThemeMode binding
├── di/
│   └── AppContainer.kt                     # Manual DI wiring WorkspaceDataMigrator, SypherWorkspaceCoordinator, BYOK gateways, and resetAllWorkspaceData
├── domain/
│   ├── model/                              # SypherCloudModels, ProviderGatewayModels, ChatModels (+ ActiveChatSelection.CloudReady), ModelCatalogModels (+ SYPHER_CLOUD), AgentModels, UserPreferences
│   ├── gateway/                            # ProviderGateway, ProviderGatewayRegistry, CredentialVault, EndpointValidator
│   └── repository/                         # SypherCloudRepository, PreferencesRepository, ConnectionRepository, ModelCatalogRepository, ChatRepository, AgentRepository
├── data/
│   ├── cloud/
│   │   ├── CloudSessionVault.kt            # Keystore-sealed Sypher Cloud access & refresh tokens + DataStore non-secret metadata
│   │   ├── SypherCloudWireModels.kt        # Kotlinx Serialization DTOs for /v1/auth/*, /v1/models, /v1/chat/stream, /v1/conversations*
│   │   └── SypherCloudApiClient.kt         # Hardened OkHttp/SSE client reusing EndpointValidator, ProviderHttpClientFactory, SseStreamParser & ProviderErrorSanitizer
│   ├── gateway/                            # AndroidKeystoreCredentialVault, AnthropicClaudeGateway, GoogleGeminiGateway, OpenAiCompatibleGateway, Phase2ProviderGatewayRegistry
│   ├── network/                            # GatewayResponseLimits, HardenedProviderTransport, ProviderErrorSanitizer, SsrfGuardedDns, SseStreamParser, ProviderHttpClientFactory
│   ├── preferences/
│   │   └── DataStorePreferencesRepository.kt  # Persisted preferences + WorkspaceDataMigrator (v1–v4 -> v5)
│   └── repository/
│       ├── AccountScopedChatCacheStore.kt  # Strict per-userId local conversation & message DataStore cache (account_chat_cache_v4_<userId>)
│       ├── SypherWorkspaceCoordinator.kt   # Unified SypherCloudRepository + ChatRepository coordinator (Guest ephemeral, Signed-In sync, token refresh, guest transfer, BYOK routing)
│       ├── LiveModelCatalogRepository.kt   # Unified Cloud + verified BYOK model discovery
│       ├── FoundationConnectionRepository.kt
│       ├── PersistentChatRepository.kt
│       └── FoundationAgentRepository.kt
└── ui/
    ├── theme/                              # Strictly monochrome tokens (R == G == B), typography, spacing
    ├── state/                              # AsyncState wrapper
    ├── components/                         # SypherMark, MonochromePrimitives, SypherTopBar (+ Account chip), AccountAccessSheet (AccountAccessDialog & GuestTransferDialog)
    ├── navigation/                         # SypherDestination, responsive NavigationBar/Rail, SypherNavHost
    └── screens/                            # dashboard, discover, chat (+ ChatsMenuDialog & CloudReady picker), agents, connections, settings (+ ViewModels)
```

---

## Backend Architecture (`backend/`)

```text
backend/
├── package.json                            # Node.js 22+ ESM package (`node:sqlite`, `node:crypto`, `node:http`, `node:test`, optional `pg`)
├── .env.example                            # Safe configuration template (no real secrets)
├── Dockerfile                              # Multi-env container build for Cloud Run / Fly.io / VPS
├── render.yaml                             # Render Blueprint (Web Service targeting external Neon Postgres, FREE_ONLY)
├── migrations/
│   ├── 001_initial_sqlite.sql              # Versioned SQLite schema (users, guest_sessions, auth_sessions, conversations, messages, daily_usage_ledger)
│   └── 001_initial_postgres.sql            # Versioned PostgreSQL schema
├── src/
│   ├── index.mjs / server.mjs / migrate.mjs / config.mjs / httpHelpers.mjs
│   ├── crypto/                             # password.mjs (scrypt), tokens.mjs (HMAC-SHA256 JWT + SHA-256 refresh hashes)
│   ├── db/                                 # createStore.mjs, sqliteStore.mjs, postgresStore.mjs
│   ├── security/                           # rateLimiter.mjs, sanitize.mjs, validation.mjs
│   ├── upstream/                           # providerCatalog.mjs, providerRouter.mjs (Anthropic, Gemini, OpenAI)
│   └── routes/                             # health.mjs, auth.mjs, models.mjs, chat.mjs, conversations.mjs
└── test/                                   # auth.test.mjs, conversations.test.mjs, gateway.test.mjs, security.test.mjs, postgres.integration.mjs, liveProviders.integration.mjs, helpers.mjs
```

---

## Key Security & Isolation Invariants (`v0.5.0`)

1. **Key-Free Managed Client & Sealed Tokens:** Upstream AI keys live solely in `backend/` environment variables. The Android client holds only short-lived access JWTs and rotating opaque refresh tokens sealed inside `AndroidKeystoreCredentialVault` (`AES-256-GCM` + AAD) via `CloudSessionVault`.
2. **Single-Flight Session Refresh & Revocation:** `SypherWorkspaceCoordinator` serializes token checks, refresh rotations, and guest session initialization under `tokenMutex`. On server `401`, REST calls and SSE streams attempt one refresh rotation before failing cleanly and clearing invalid signed-in state. Server-side `rotateRefreshSession()` assigns DB `expires_at` strictly from the session's `subject_type` (`guestRefreshTtlSeconds` vs `userRefreshTtlSeconds`) and enforces both `auth_sessions` and `guest_sessions` revocation/expiry.
3. **Guest Abuse, Token Reservation & Quota Boundaries:** Server guest issuance (`guest_issuance_ledger`), pre-stream conservative token reservations (`quota_reservations`), and dual-key daily usage (`daily_usage_ledger`) run inside atomic SQLite/PostgreSQL transactions keyed by `guest:<guestId>` and a keyed HMAC-SHA256 network signal (`guest_net:<hmac>`, IPv6 normalized to `/64`, right-indexed `X-Forwarded-For`, zero raw IP persistence, `clientInstallId` treated strictly as unverified metadata). Completed streams reconcile against exact provider-reported usage, pre-output `UPSTREAM_AUTH_ERROR` refunds the request and full reservation idempotently (`WHERE status = 'RESERVED'`), interrupted streams missing provider usage use conservative server-side fallback accounting, and startup `reconcileStaleReservations()` clears crash-orphaned reservations. Full policy details and remaining deployment boundaries (including live PostgreSQL CI coverage in `.github/workflows/backend-ci.yml`) are documented in `backend/README.md`.
4. **Mode & User Data Boundaries:**
   - **Guest Mode:** Cloud messages live solely in `guestMessagesMutable` (never persisted to `DataStore`, never synced to `/v1/conversations`). Server enforces `403 GUEST_NOT_ALLOWED` on `/v1/conversations*`.
   - **Signed-In Mode:** Server queries always include `WHERE id = ? AND user_id = ?`. Client caches strictly under `account_chat_cache_v4_<userId>`. Sign-out, endpoint switching, and account switching wipe prior user caches and in-memory state.
   - **Guest-to-Account Transfer:** Triggered explicitly by user confirmation via `GuestTransferDialog` with idempotent `import_batch_id` + `client_message_id` deduplication. Failed imports preserve `pendingGuestTransfer` so guest messages are never lost silently.
5. **BYOK Coexistence & Transport Reuse:** Selecting a verified BYOK profile routes `ChatRepository` straight to `PersistentChatRepository` (`chat_session_messages_v1`) and native `ProviderGateway` adapters. Both `SypherCloudApiClient` and BYOK adapters share `EndpointValidator`, `ProviderHttpClientFactory`, `SsrfGuardedDns`, `GatewayResponseLimits`, `SseStreamParser.readFrames`, and `ProviderErrorSanitizer`.
