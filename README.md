# Sypher Labs — Intelligence Workspace (`v0.5.0`)

**Sypher Labs** (`labs.sypher.app`) is an independent, native Android AI platform and companion server-side cloud gateway built with Kotlin, Jetpack Compose, Material 3, and Node.js 22 under a strictly monochrome visual language.

> **Status (`v0.5.0` Phase 5 — Public Deployment Readiness & Real AI Verification):** Hardens the **Sypher Cloud** server gateway (`backend/` health DB ping, strict default-deny CORS, HSTS/CSP/CORP headers, configurable PostgreSQL TLS & timeouts, non-root Docker hardening, filtered chat discovery, and per-provider `npm run test:live` runner) and updates Android (`v0.5.0` / `versionCode = 5`, non-destructive `v5` DataStore migration, cold-start tolerant REST timeout, `Retry Sypher Cloud` empty-state recovery, and guest token quota display), while preserving 100% compatibility with **Guest Mode**, **Signed-In Accounts**, and direct **BYOK** connections. Live cloud deployment, real provider execution (`OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `GEMINI_API_KEY`), and authorized release APK signing remain explicitly tracked as **BLOCKED on external credentials/keys** until provisioned (see [`docs/DEPLOYMENT.md`](docs/DEPLOYMENT.md)).

---

## Product Identity

| Property | Value |
| :--- | :--- |
| **App Name** | Sypher Labs |
| **Descriptor** | Intelligence Workspace |
| **Package / Application ID** | `labs.sypher.app` |
| **Version** | `0.5.0` (`versionCode = 5`) |
| **Visual Language** | Strictly monochrome (black, white, neutral grayscale) with Light & Dark themes |

---

## Access Modes & Dual AI Paths (`v0.5.0`)

| Path / Mode | Credentials Location | Chat Persistence | Capabilities |
| :--- | :--- | :--- | :--- |
| **Sypher Cloud · Guest Mode** | Short-lived session JWT + refresh token sealed in Android Keystore (`POST /v1/auth/guest`); upstream AI keys stay server-side | Ephemeral in-memory session only (never saved to account history; clearly disclosed in UI) | Immediate key-free chatting on server-enabled models within server-enforced guest rate & daily quotas |
| **Sypher Cloud · Signed-In Account** | User session JWT + rotating refresh token sealed in Android Keystore (`POST /v1/auth/register`, `POST /v1/auth/login`); upstream AI keys stay server-side | Saved on server (`conversations` & `messages` strictly scoped to `user_id`) + isolated local cache (`account_chat_cache_v4_<userId>`) | Cross-device saved chats, `Chats` menu (New, Open, Rename, Delete, cursor pagination), `Load earlier messages`, and atomic Guest-to-Account transfer |
| **Direct BYOK Connections** | Personal API keys sealed locally in Android Keystore AES-256-GCM | Local DataStore (`chat_session_messages_v1`) | Native Anthropic Claude (`/v1/messages`), Google Gemini (`/v1beta/models`), and OpenAI-compatible (`/v1/chat/completions`) endpoints with zero shared server dependency |

---

## Implemented Android Screens (`v0.5.0`)

1. **Top Bar & Account Modal** — Global monochrome account chip (`Guest` or `@username`) opening `AccountAccessDialog` for Guest Mode, Sign In, Create Account, daily request/token quota inspection, Sign Out, and optional Sypher Cloud URL configuration (`BuildConfig.SYPHER_CLOUD_BASE_URL` or user override).
2. **Dashboard** — First-launch `"Choose Access Mode"` card (`Continue as Guest`, `Sign In`, `Create Account`), cloud/BYOK/agent readiness metrics, interactive onboarding checklist, module shortcuts, and architecture roadmap.
3. **Discover** — Live unified model catalogue across **Sypher Cloud** (server-enabled models) and verified **BYOK** connections, with distinct `Sypher Cloud` vs `BYOK · <Connection>` badges, search, category filters (`Sypher Cloud`, `Cloud APIs`, `Self-Hosted`, etc.), and one-tap active model selection.
4. **Chat** — Supports Sypher Cloud Guest Mode (with dismissible temporary-session disclosure strip), Sypher Cloud Signed-In Mode (`Chats` drawer with New/Open/Rename/Delete + `Load earlier messages`), `Retry Sypher Cloud` empty-state recovery, and BYOK streaming SSE chat — complete with live token rendering, per-turn token usage telemetry, mid-stream cancellation propagating upstream, typed error diagnostics, safe turn retry, and unified Cloud/BYOK model switcher.
5. **Agents** — Blueprint authoring foundation for reusable system directives, execution modes, and reasoning presets (live autonomous execution remains planned for a future release).
6. **Connections** — Optional BYOK multi-provider connection manager (`Anthropic Claude`, `Google Gemini`, `OpenAI-Compatible`, `Self-Hosted Loopback`, `Custom Base URL`) with Keystore AES-256-GCM sealing, live `Test Connection` discovery, and active provider switching.
7. **Settings** — `Sypher Cloud & Account` status and configuration shortcut, persisted monochrome theme (`System` / `Light` / `Dark`), workspace density & technical-detail toggles, Android Keystore posture overview, full workspace reset, and `v0.5.0` release scope info.

---

## Sypher Cloud Backend (`backend/`)

The repository includes the full self-contained Node.js 22 ESM **Sypher Cloud Gateway** (`backend/`):
- **Auth & Sessions:** `scrypt` salted password hashing, minimal PII (`username` + `password`), HMAC-SHA256 short-lived access JWTs (`15m`), SHA-256 hashed single-use rotating refresh tokens (`sypher_rt_*`) with family replay revocation, explicit `POST /v1/auth/guest` rate-limited issuance, and immediate logout revocation checked against `auth_sessions` on every request.
- **Managed Gateway & Honest Catalogue:** Server-side `ANTHROPIC_API_KEY`, `GEMINI_API_KEY`, and `OPENAI_API_KEY` adapters; probes configured providers on `GET /v1/models` (filtering non-chat models and honestly returning `models: []` with `status: "no_upstream_providers_configured"` when unconfigured); streams SSE (`start`, `delta`, `usage`, `done`, `error`) over `POST /v1/chat/stream` with `AbortController` upstream cancellation; enforces sliding-window RPM rate limits and atomic `daily_usage_ledger` + `quota_reservations` budgets.
- **Persistence & Operational Hardening:** Built-in SQLite (`node:sqlite` + migrations `001..003`) for zero-dependency local dev & CI, PostgreSQL support (`PostgresStore` with `SYPHER_PG_SSL_MODE` & statement timeouts), live `GET /health` database `ping()`, strict default-deny CORS (`SYPHER_CORS_ALLOWED_ORIGINS`), HSTS/CSP/CORP headers, `backend/Dockerfile`, and `backend/render.yaml`.

See [`backend/README.md`](backend/README.md) and [`docs/DEPLOYMENT.md`](docs/DEPLOYMENT.md) for deployment, `.env`, and live verification setup.

---

## Security, Vault & Migration Guarantees

- **Zero Hardcoded Secrets:** Upstream AI keys are configured solely on the backend; the Android build has `SYPHER_CLOUD_BASE_URL` defaulting to `""` unless configured via `-PSYPHER_CLOUD_BASE_URL=...` / `SYPHER_CLOUD_BASE_URL` or entered in Account/Settings.
- **Android Keystore Sealing:** `AndroidKeystoreCredentialVault` (256-bit `AES/GCM/NoPadding` with per-record AAD binding) seals both BYOK provider credentials (`vault_entry_<connectionId>`) and Sypher Cloud access/refresh tokens (`sypher_cloud_access_token_v4`, `sypher_cloud_refresh_token_v4`).
- **Strict Account Isolation:** Signed-in chats cache under `account_chat_cache_v4_<userId>`; signing out or switching accounts wipes the previous account's in-memory and local cache state. Guest chats live strictly in memory and are never saved to account storage unless the user explicitly approves `GuestTransferDialog` (with idempotent `import_batch_id` + retry retention on failure).
- **Non-Destructive v5 Migration:** `WorkspaceDataMigrator` upgrades `v0.1.0`–`v0.4.0` DataStore records to `workspace_schema_version = 5` while preserving all saved BYOK connections, Keystore credentials, BYOK chat history (`chat_session_messages_v1`), Cloud access/endpoint preferences, agent blueprints, and theme preferences.
- **Transport Hardening:** `SypherCloudApiClient` and all BYOK gateways share `EndpointValidator`, `ProviderHttpClientFactory` (redirect blocking, `SsrfGuardedDns`, `ConnectionSpec.MODERN_TLS` vs loopback-only `CLEARTEXT` parity with `network_security_config.xml`), `GatewayResponseLimits`, `SseStreamParser.readFrames`, and `ProviderErrorSanitizer`.

---

## Automated Verification & CI

Both **Android CI** (`.github/workflows/android-ci.yml`) and **Backend CI** (`.github/workflows/backend-ci.yml`) verify every push and pull request:

```bash
# Backend checks (Node.js 22+)
cd backend
npm run migrate
npm test
npm run security-check
npm run test:live   # Tests OpenAI/Anthropic/Gemini when keys are set; reports BLOCKED otherwise

# Android unit tests, lint & debug APK (JDK 17 + Android SDK 35)
./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon --stacktrace
```

Debug APK path: `app/build/outputs/apk/debug/app-debug.apk` (CI artifact `sypher-labs-v0.5.0-debug-apk`, verified with `apksigner` and `aapt2`).
