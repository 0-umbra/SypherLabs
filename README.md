# Sypher Labs — Intelligence Workspace (`v0.5.0`)

**Sypher Labs** (`labs.sypher.app`) is an independent, native Android AI platform and companion server-side cloud gateway built with Kotlin, Jetpack Compose, Material 3, Google `LiteRT-LM` (`0.21.0`), and Node.js 22 under a strictly monochrome visual language.

> **Status (`v0.5.0` — On-Device Local AI + Sypher Cloud + Multi-Provider BYOK):** Combines hardened **On-Device Local AI** (`LiteRT-LM 0.21.0` `.litertlm` offline inference with verified SHA-256 downloads, 32-byte container preamble checks, `ModelInfo` inspection, hardware RAM/ABI gating, CPU/OpenCL-GPU fallback, engine lifecycle controls, and corrupted-bundle recovery), the **Sypher Cloud** gateway (`backend/`), and direct **Anthropic Claude**, **Google Gemini**, and **OpenAI-compatible** BYOK connections. Live cloud deployment, external provider keys (`OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `GEMINI_API_KEY`), and authorized release APK signing remain explicitly tracked as **BLOCKED on external credentials/keys** until provisioned (see [`docs/DEPLOYMENT.md`](docs/DEPLOYMENT.md)).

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

## AI Execution Paths & Access Modes (`v0.5.0`)

| Path / Mode | Credentials / Artifacts | Chat Persistence | Capabilities |
| :--- | :--- | :--- | :--- |
| **On-Device Local AI (`LiteRT-LM 0.21.0`)** | Zero API keys; verified commit-pinned `Apache-2.0` `.litertlm` bundles or custom `.litertlm` imports sealed inside app-private storage with SHA-256 + 32-byte binary header verification | Local DataStore (`chat_session_messages_v1`) | 100% offline streaming inference via `liblitertlm_jni.so`, `CPU` (YNNPACK/XNNPACK) and `GPU` (OpenCL with CPU fallback), `AUTO` backend selection, explicit Preload / Unload controls, and hardware RAM/storage safety gating |
| **Sypher Cloud · Guest Mode** | Short-lived session JWT + refresh token sealed in Android Keystore (`POST /v1/auth/guest`); upstream AI keys stay server-side | Ephemeral in-memory session only (never saved to account history; clearly disclosed in UI) | Immediate key-free chatting on server-enabled models within server-enforced guest rate & daily quotas |
| **Sypher Cloud · Signed-In Account** | User session JWT + rotating refresh token sealed in Android Keystore (`POST /v1/auth/register`, `POST /v1/auth/login`); upstream AI keys stay server-side | Saved on server (`conversations` & `messages` strictly scoped to `user_id`) + isolated local cache (`account_chat_cache_v4_<userId>`) | Cross-device saved chats, `Chats` menu (New, Open, Rename, Delete, cursor pagination), `Load earlier messages`, and atomic Guest-to-Account transfer |
| **Direct BYOK Connections** | Personal API keys sealed locally in Android Keystore AES-256-GCM | Local DataStore (`chat_session_messages_v1`) | Native Anthropic Claude (`/v1/messages`), Google Gemini (`/v1beta/models`), and OpenAI-compatible (`/v1/chat/completions`) endpoints with zero shared server dependency |

---

## Curated On-Device Models & Attributions

Curated local models are ungated `Apache-2.0` `.litertlm` bundles pinned by commit SHA and verified by exact byte size + SHA-256 digest:

| Model | Upstream Source | Base Model & License | Minimum Device Profile |
| :--- | :--- | :--- | :--- |
| **Qwen3 0.6B (INT4)** | [`litert-community/Qwen3-0.6B`](https://huggingface.co/litert-community/Qwen3-0.6B) (`8d42ab5f`) | `Qwen/Qwen3-0.6B` (`Apache-2.0`) | 64-bit ABI (`arm64-v8a` / `x86_64`), >= 3,584 MB RAM (~2,123 MB peak CPU RSS), LiteRT-LM >= `0.19.0` |
| **Qwen3 0.6B (INT8)** | [`litert-community/Qwen3-0.6B`](https://huggingface.co/litert-community/Qwen3-0.6B) (`8d42ab5f`) | `Qwen/Qwen3-0.6B` (`Apache-2.0`) | 64-bit ABI, >= 3,584 MB RAM (~2,700 MB peak CPU RSS), LiteRT-LM >= `0.18.0` |
| **Qwen 2.5 1.5B Instruct** | [`litert-community/Qwen2.5-1.5B-Instruct`](https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct) (`60257f9f`) | `Qwen/Qwen2.5-1.5B-Instruct` (`Apache-2.0`) | 64-bit ABI, >= 3,584 MB RAM (~2,216 MB CPU / ~3.4 GiB GPU RSS), LiteRT-LM >= `0.18.0` |

Powered by Google [`LiteRT-LM`](https://github.com/google-ai-edge/LiteRT-LM) (`v0.21.0`, `Apache-2.0`). Devices under 4 GB-class RAM, 32-bit ABIs, or Android low-RAM profiles are fail-closed with actionable hardware diagnostics rather than risking OOM termination.

---

## Implemented Android Screens (`v0.5.0`)

1. **Top Bar & Account Modal** — Global monochrome account chip (`Guest` or `@username`) opening `AccountAccessDialog` for Guest Mode, Sign In, Create Account, daily request/token quota inspection, Sign Out, and optional Sypher Cloud URL configuration (`BuildConfig.SYPHER_CLOUD_BASE_URL` or user override).
2. **Dashboard** — First-launch `"Choose Access Mode"` card (`Continue as Guest`, `Sign In`, `Create Account`), local/cloud/BYOK/agent readiness metrics, interactive onboarding checklist, module shortcuts, and architecture roadmap.
3. **Discover** — Live unified model catalogue across **On-Device**, **Sypher Cloud**, and verified **BYOK** connections, with distinct trust/billing badges (`Verified Catalog`, `Unverified Custom Import`, `Free · $0.00`, `Sypher Cloud`, `BYOK · <Connection>`), search, category filters, and one-tap active model selection.
4. **Chat** — Supports **On-Device Local AI** (with live local engine status bar, `Load Engine` / `Unload` / `Retry Init`, and distinct `LOCAL_DOWNLOADING` / `LOCAL_INIT_FAILED` / `LOCAL_DEVICE_UNAVAILABLE` unavailable states), Sypher Cloud Guest Mode (with dismissible temporary-session disclosure strip), Sypher Cloud Signed-In Mode (`Chats` drawer with New/Open/Rename/Delete + `Load earlier messages`), `Retry Sypher Cloud` empty-state recovery, and BYOK streaming SSE chat — complete with live token rendering, per-turn token usage telemetry, mid-stream cancellation propagating upstream/natively, typed error diagnostics, safe turn retry, and unified Local/Cloud/BYOK model switcher.
5. **Agents** — Blueprint authoring foundation for reusable system directives, execution modes, and reasoning presets (live autonomous execution remains planned for a future release).
6. **Connections** — **On-Device Models (`.litertlm`)** manager (live hardware RAM/ABI/OpenCL telemetry, `AUTO` / `CPU` / `GPU` runtime switcher, engine lifecycle status & `Unload Engine`, resumable catalog downloads with Pause/Discard/Retry, `Import .litertlm` SAF importer, and damaged-bundle removal recovery) alongside BYOK multi-provider connection management (`Anthropic Claude`, `Google Gemini`, `OpenAI-Compatible`, `Self-Hosted Loopback`, `Custom Base URL`) with Keystore AES-256-GCM sealing, live `Test Connection` discovery, and active provider switching.
7. **Settings** — `Sypher Cloud & Account` status and configuration shortcut, `On-Device Runtime` summary + execution accelerator selector + `Unload Engine`, persisted monochrome theme (`System` / `Light` / `Dark`), workspace density & technical-detail toggles, Free-Only Billing Guard, Android Keystore posture overview, full workspace reset, and `v0.5.0` release scope & Apache-2.0 attributions dialog.

---

## Sypher Cloud Backend (`backend/`)

The repository includes the full self-contained Node.js 22 ESM **Sypher Cloud Gateway** (`backend/`):
- **Auth & Sessions:** `scrypt` salted password hashing, minimal PII (`username` + `password`), HMAC-SHA256 short-lived access JWTs (`15m`), SHA-256 hashed single-use rotating refresh tokens (`sypher_rt_*`) with family replay revocation, explicit `POST /v1/auth/guest` rate-limited issuance, and immediate logout revocation checked against `auth_sessions` on every request.
- **Managed Gateway & Honest Catalogue:** Server-side `OPENROUTER_API_KEY` (zero-price verified), `GROQ_API_KEY`, `GEMINI_API_KEY`, and `CLOUDFLARE_API_TOKEN` adapters (`FREE_ONLY` billing guard by default); probes configured providers on `GET /v1/models` (filtering non-chat models and honestly returning `models: []` when unconfigured); streams SSE (`start`, `delta`, `usage`, `done`, `error`) over `POST /v1/chat/stream` with `AbortController` upstream cancellation; enforces sliding-window RPM rate limits and atomic `daily_usage_ledger` + `quota_reservations` budgets.
- **Persistence & Operational Hardening:** Built-in SQLite (`node:sqlite` + migrations `001..004`) for zero-dependency local dev & CI, PostgreSQL support (`PostgresStore` with `SYPHER_PG_SSL_MODE` & statement timeouts), live `GET /health` & `GET /ready` database `ping()`, strict default-deny CORS (`SYPHER_CORS_ALLOWED_ORIGINS`), HSTS/CSP/CORP headers, `backend/Dockerfile`, and `backend/render.yaml`.

See [`backend/README.md`](backend/README.md) and [`docs/DEPLOYMENT.md`](docs/DEPLOYMENT.md) for deployment, `.env`, and live verification setup.

---

## Security, Vault & Local Integrity Guarantees

- **Zero Hardcoded Secrets:** Upstream AI keys are configured solely on the backend; the Android build has `SYPHER_CLOUD_BASE_URL` defaulting to `""` unless configured via `-PSYPHER_CLOUD_BASE_URL=...` / `SYPHER_CLOUD_BASE_URL` or entered in Account/Settings.
- **On-Device `.litertlm` Integrity & Path Confinement:** `LocalModelIntegrity` validates the full 32-byte LiteRT-LM container preamble (`"LITERTLM"` magic, little-endian `major_version == 1`, valid `header_end_offset` in `[32, 16384]` `< fileLength`) during download streaming (failing fast on HTML/ZIP/`.task`/`.tflite` payloads), enforces cryptographic SHA-256 verification before atomic `.bak`-staged promotion, confines all managed files to app-private `filesDir/local_models` via canonical path checks, and uses `ModelInfo.from` to reject non-LLM containers or models requiring newer LiteRT-LM versions.
- **Android Keystore Sealing:** `AndroidKeystoreCredentialVault` (256-bit `AES/GCM/NoPadding` with per-record AAD binding) seals both BYOK provider credentials (`vault_entry_<connectionId>`) and Sypher Cloud access/refresh tokens (`sypher_cloud_access_token_v4`, `sypher_cloud_refresh_token_v4`).
- **Strict Account Isolation:** Signed-in chats cache under `account_chat_cache_v4_<userId>`; signing out or switching accounts wipes the previous account's in-memory and local cache state. Guest chats live strictly in memory and are never saved to account storage unless the user explicitly approves `GuestTransferDialog` (with idempotent `import_batch_id` + retry retention on failure).
- **Non-Destructive DataStore Migration:** `WorkspaceDataMigrator` upgrades prior DataStore records cleanly without wiping saved local models, connections, Keystore credentials, chat history, Cloud access/endpoint preferences, agent blueprints, or theme preferences.
- **Transport Hardening:** `LocalModelDownloader`, `SypherCloudApiClient`, and all BYOK gateways enforce `https://` outside local loopback (`network_security_config.xml` parity), SSRF-safe DNS/IP checks, and bounded response/stream readers.

---

## Automated Verification & CI

Both **Android CI** (`.github/workflows/android-ci.yml`) and **Backend CI** (`.github/workflows/backend-ci.yml`) verify every push and pull request:

```bash
# Backend checks (Node.js 22+)
cd backend
npm run migrate
npm test
npm run security-check
npm run test:live   # Tests providers when keys are set; reports BLOCKED otherwise

# Android unit tests, native LiteRT-LM smoke suite, lint & debug APK (JDK 17 + Android SDK 35)
./gradlew testDebugUnitTest lintDebug assembleDebug --no-daemon --stacktrace

# Android emulator instrumentation suite (x86_64 API 35)
bash scripts/ci-android-emulator-test.sh
```

Debug APK path: `app/build/outputs/apk/debug/app-debug.apk` (CI artifact `sypher-labs-v0.5.0-debug-apk`, verified with `apksigner` and `aapt2`).
