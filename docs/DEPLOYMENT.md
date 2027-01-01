# Sypher Cloud Deployment & Live Verification Guide (`v0.5.0`)

This document describes how to deploy the **Sypher Cloud Gateway (`backend/`)** publicly with HTTPS + PostgreSQL, bind the Android client (`labs.sypher.app`, `v0.5.0` / `versionCode = 5`), verify real AI providers, and manage quotas/costs without fabricated responses or client-embedded keys.

---

## Current Verification & Deployment Status Matrix

| Area | Status | Notes |
| --- | --- | --- |
| Gateway code, DB migrations (`001`–`004`), CORS/HSTS/CSP, live `/health` + `/ready` DB ping, advisory migration locking, `FREE_ONLY` billing guard + cooldowns, quota reservations, and Android integration | **Implemented** | Complete in `backend/` and `app/`. |
| SQLite unit, gateway, security, Phase 10/11 readiness, and mock multi-provider tests (`npm run migrate`, `npm test`, `npm run security-check`) | **CI-Tested / Local Pass** | Runs locally and in `.github/workflows/backend-ci.yml`. Uses mocked upstream servers and local SQLite; not a substitute for real provider checks. |
| Live PostgreSQL migration + concurrency + `ping()` + multi-user isolation suite (`npm run test:postgres`) | **CI-Tested** | Runs in `.github/workflows/backend-ci.yml` against `postgres:16-alpine` (requires `DATABASE_URL` locally). |
| Android unit tests, Robolectric UI tests, Lint, `apksigner` / `aapt2` metadata check, and debug APK build (`sypher-labs-v0.5.0-debug-apk`) | **CI-Tested** | Runs in `.github/workflows/android-ci.yml`. Uses `MockWebServer` for cloud HTTP/SSE unit tests and real `litertlm` binary for local smoke/emulator tests. |
| Public HTTPS cloud deployment (Render / Fly.io / Cloud Run) | **Blocked (External Prerequisites Missing)** | No Render API key, cloud deploy credentials, or provisioned production Postgres `DATABASE_URL` exist in this environment. |
| Real AI provider verification (`OPENROUTER_API_KEY`, `GROQ_API_KEY`, `GEMINI_API_KEY`, `CLOUDFLARE_API_TOKEN`, `OPENAI_API_KEY`, `ANTHROPIC_API_KEY`) | **Blocked (External Credentials Missing)** | `npm run test:live` reports `BLOCKED` per provider until real API keys and required free-tier confirmations are provided. |
| Deployed HTTPS gateway E2E verification (`SYPHER_CLOUD_URL` + `npm run verify:deployed`) | **Blocked (External Prerequisites Missing)** | Exits cleanly as `BLOCKED` until a real deployed gateway `SYPHER_CLOUD_URL` with live keys is supplied. |
| Authorized release APK signing & physical-device install verification | **Blocked (External Prerequisites Missing)** | No release signing keystore exists in the repository; CI never synthesizes a replacement signing key. |

---

## Verification Scope Taxonomy (Mock vs Local vs Live vs Deployed vs Device)

Never treat simulated tests as live AI proof. Every check category verifies a distinct layer:

| Test Layer | Command / Entrypoint | External Dependencies | What It Proves |
| --- | --- | --- | --- |
| **1. Mock / Unit Tests** | `cd backend && npm test && npm run security-check`<br>`./gradlew testDebugUnitTest lintDebug` | None (in-memory / `MockWebServer` / SQLite) | Auth, `FREE_ONLY` billing guard, quota transactions, non-cached discovery outage handling, Android reachability UI, and SSRF protections. |
| **2. Local Integration Tests** | `cd backend && DATABASE_URL=... npm run test:postgres`<br>`bash scripts/ci-android-emulator-test.sh` | Local/CI Postgres 16 container or x86_64 Android emulator | SQL migrations `001`–`004`, `FOR UPDATE` concurrency, cross-user SQL isolation, and on-device LiteRT-LM runtime execution. |
| **3. Live Provider Tests** | `cd backend && npm run test:live` | Operator-supplied real provider API keys & free-plan confirmations | Local SQLite gateway -> real upstream AI API discovery, Guest + Signed-In streaming, DB persistence, and cross-user isolation. |
| **4. Production Deployment E2E Tests** | `cd backend && SYPHER_CLOUD_URL=https://... npm run verify:deployed` | Live HTTPS deployed gateway + Postgres + real provider keys | Live `/health` & `/ready`, discovery, `FREE_ONLY` guard, Guest stream, Signed-In persisted stream, cross-user `404`, and logout revocation against the deployed service. |
| **5. Physical Android Device Tests** | Manual install of APK built with `SYPHER_CLOUD_BASE_URL` (or runtime URL override) | Real Android hardware + live deployed HTTPS gateway | Real network TLS, guest/registered streaming UX, offline/unreachable recovery (`Retry`), and independent local LiteRT-LM fallback. |

---

## 1. Required External Prerequisites Before Going Live

1. **At least one real AI provider API key** (server-side only):
   - **Default `SYPHER_BILLING_MODE=FREE_ONLY`** (recommended for public free gateways; blocks `OPENAI_API_KEY` / `ANTHROPIC_API_KEY` paid routes):
     - `OPENROUTER_API_KEY` (strictly serves zero-price `:free` / `openrouter/free` models)
     - `GROQ_API_KEY` + `SYPHER_GROQ_FREE_PLAN_CONFIRMED=true` + `SYPHER_GROQ_FREE_MODELS=...`
     - `GEMINI_API_KEY` + `SYPHER_GEMINI_BILLING_DISABLED_CONFIRMED=true` + `SYPHER_GEMINI_FREE_MODELS=...`
     - `CLOUDFLARE_ACCOUNT_ID` + `CLOUDFLARE_API_TOKEN` + `SYPHER_CLOUDFLARE_FREE_PLAN_CONFIRMED=true` + `SYPHER_CLOUDFLARE_OVERAGE_PROTECTED=true` + `SYPHER_CLOUDFLARE_FREE_MODELS=...`
   - **Paid mode (`SYPHER_BILLING_MODE=ALLOW_PAID` only if explicitly desired)**:
     - `OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, plus any non-free models.
   - Recommended: set hard monthly spend limits inside your provider billing dashboards so provider billing caps backstop gateway token quotas.
2. **Cryptographic secrets** (server-side only, >=32 random chars):
   - `SYPHER_ACCESS_TOKEN_SECRET`: generates/verifies HMAC-SHA256 access tokens (`node -e "console.log(require('crypto').randomBytes(48).toString('base64url'))"`).
   - `SYPHER_ABUSE_HMAC_SECRET`: keyed HMAC-SHA256 network signal hashing (`node -e "console.log(require('crypto').randomBytes(48).toString('base64url'))"`).
3. **Managed PostgreSQL database (`DATABASE_URL`)**:
   - Required for durable cross-restart users, saved conversations, refresh sessions, and atomic quotas.
   - Note on free tiers: **Render Free PostgreSQL expires after 30 days**. For durable free-tier persistence without 30-day database expiration, Neon or Supabase PostgreSQL (`sslmode=require`, `SYPHER_PG_SSL_MODE=require`) can be supplied as `DATABASE_URL`.
4. **Authorized Android release keystore + public gateway URL** (for public APK distribution):
   - Public gateway HTTPS origin (`SYPHER_CLOUD_BASE_URL=https://...`) compiled into `BuildConfig.SYPHER_CLOUD_BASE_URL`.
   - Existing authorized Android release keystore matching prior signed releases (never generate a replacement release key for an existing release identity).

---

## 2. Option A: Deploy via Render Blueprint (`backend/render.yaml`)

1. Connect the `0-umbra/SypherLabs` repository in the Render Dashboard as a **Blueprint** pointing to `backend/render.yaml`.
2. Render automatically provisions:
   - `sypher-cloud-gateway` (`node`, `rootDir: backend`, `buildCommand` installing production dependencies and verifying the `pg` driver imports cleanly, `preDeployCommand: node src/migrate.mjs`, `startCommand: node src/index.mjs`, `healthCheckPath: /health`)
   - `sypher-cloud-db` (`PostgreSQL`, linked via `DATABASE_URL`)
   - Auto-generated `SYPHER_ACCESS_TOKEN_SECRET` and `SYPHER_ABUSE_HMAC_SECRET`
   - `SYPHER_TRUST_PROXY=true`, `SYPHER_TRUST_PROXY_HOPS=1`, `SYPHER_PG_SSL_MODE=auto` (automatically enforces verified TLS `{ rejectUnauthorized: true }` for external multi-label managed Postgres hostnames while preserving `undefined` for single-label internal Render hostnames like `dpg-...`)
3. In Render Dashboard -> Environment for `sypher-cloud-gateway`, keep `SYPHER_BILLING_MODE=FREE_ONLY` (default) and supply free-tier provider configuration (for example `OPENROUTER_API_KEY`, or `GROQ_API_KEY` / `GEMINI_API_KEY` / Cloudflare Workers AI with their required `*_CONFIRMED` and `*_FREE_MODELS` allowlists) — or switch `SYPHER_BILLING_MODE=ALLOW_PAID` if deliberately attaching paid `OPENAI_API_KEY` / `ANTHROPIC_API_KEY` keys — and optionally `SYPHER_CLOUD_ALLOWED_MODELS` / `SYPHER_FREE_FALLBACK_GROUPS`.
4. **Important Free-Tier Caveats**:
   - Render Free Web Services sleep after **15 minutes of inactivity** and incur **30–60 second cold starts** (Android `SypherCloudApiClient` uses a 65s REST call timeout, preserves waking/offline errors without masking them as auth failures, and exposes a `Retry Sypher Cloud` action in Chat to recover cleanly).
   - Render Free PostgreSQL instances expire **30 days after creation** and do not run `preDeployCommand` on some free plans (`node src/index.mjs` runs advisory-locked idempotent SQL migrations `001..004` at boot automatically so concurrent or Free deploys remain migration-safe). Upgrade to Starter (`plan: starter`) or attach an external Neon/Supabase Postgres URL (`SYPHER_PG_SSL_MODE=require`) for always-on public service.

---

## 3. Option B: Deploy via Docker (`backend/Dockerfile`)

Works on Fly.io, Google Cloud Run, Railway, or any HTTPS-terminated reverse proxy:

```bash
cd backend
docker build -t sypher-cloud-gateway:0.5.0 .
docker run -d \
  -p 8787:8787 \
  -e NODE_ENV=production \
  -e DATABASE_URL="postgresql://USER:PASS@HOST:5432/DB?sslmode=require" \
  -e SYPHER_PG_SSL_MODE=require \
  -e SYPHER_ACCESS_TOKEN_SECRET="$(openssl rand -base64 48)" \
  -e SYPHER_ABUSE_HMAC_SECRET="$(openssl rand -base64 48)" \
  -e SYPHER_TRUST_PROXY=true \
  -e SYPHER_TRUST_PROXY_HOPS=1 \
  -e SYPHER_BILLING_MODE=FREE_ONLY \
  -e OPENROUTER_API_KEY="sk-or-..." \
  sypher-cloud-gateway:0.5.0
```

Security posture of `backend/Dockerfile`:
- Runs as non-root `node` user (`USER node`).
- Uses `npm install --omit=dev --ignore-scripts` and fails cleanly if package install fails.
- Exposes container `HEALTHCHECK` calling `/health` (`200 ok` only when DB `ping()` succeeds; `503 degraded` otherwise).

---

## 4. Environment Variables Reference (Names & Purpose)

Keep all secret values out of source control and Android APK assets. Supply server secrets exclusively through Render / cloud runtime environment configuration.

### 4.1 Required Backend Settings
| Variable Name | Default / Production Requirement | Purpose |
| --- | --- | --- |
| `NODE_ENV` | `production` in cloud | Enforces `>=32`-char `SYPHER_ACCESS_TOKEN_SECRET` and emits `Strict-Transport-Security`. |
| `HOST` | `0.0.0.0` | Listen address (`0.0.0.0` required for Render/Docker). |
| `PORT` | `8787` (platform-injected on Render) | HTTP port bound by Node server. |
| `SYPHER_ACCESS_TOKEN_SECRET` | **Required in prod (`>=32` chars)** | HMAC-SHA256 signing key for short-lived access JWTs. |
| `SYPHER_ABUSE_HMAC_SECRET` | Recommended (`>=32` chars) | Dedicated HMAC-SHA256 secret for guest network signal hashing (raw IPs are never stored). |
| `SYPHER_BILLING_MODE` | `FREE_ONLY` | Enforces strict free-tier verification & blocks paid `OPENAI_API_KEY`/`ANTHROPIC_API_KEY` routes. |
| `SYPHER_TRUST_PROXY` | `true` behind Render/Cloud proxy | Enables right-indexed `X-Forwarded-For` peer resolution (`SYPHER_TRUST_PROXY_HOPS`). |
| `SYPHER_TRUST_PROXY_HOPS` | `1` | Exact count of trusted reverse proxies appending to `X-Forwarded-For`. |
| `SYPHER_CORS_ALLOWED_ORIGINS` | `""` (default-deny cross-origin) | Comma-separated exact HTTPS browser origins if web clients call the API; native Android sends no `Origin`. |

### 4.2 PostgreSQL Settings
| Variable Name | Default / Requirement | Purpose |
| --- | --- | --- |
| `DATABASE_URL` | **Required for durable prod** | Managed PostgreSQL connection URI (Render Postgres, Neon, or Supabase). Without it in production, SQLite is ephemeral across container restarts. |
| `SYPHER_PG_SSL_MODE` | `auto` | `auto` (`rejectUnauthorized: true` on multi-label external hosts), `disable`, `require`, `verify-full`, or `no-verify`. |
| `SYPHER_DATABASE_STATEMENT_TIMEOUT_MS` | `30000` | PostgreSQL per-statement timeout in milliseconds. |
| `SQLITE_PATH` | `./data/sypher-cloud.sqlite` | Local SQLite database file path used only when `DATABASE_URL` is unset. |

### 4.3 Provider Settings & Operator Billing Verification
> **Operator Safety Note**: Neither Groq, Google Gemini, nor Cloudflare API endpoints let the gateway remotely prove account-level billing caps or plan tiers. Before setting any `*_CONFIRMED` or `*_PROTECTED` flag to `true`, an authorized operator **must independently verify** the provider account's active free-tier terms, current model eligibility, and spend/overage safeguards in that provider's dashboard.

| Provider | Required Variable Names | Operator Verification Needed Before Enabling |
| --- | --- | --- |
| **OpenRouter** (`FREE_ONLY`) | `OPENROUTER_API_KEY` | Confirm zero-credit / free tier behavior; gateway enforces zero prompt/completion/request price and exact `:free` or `openrouter/free` models. |
| **Groq** (`FREE_ONLY`) | `GROQ_API_KEY`, `SYPHER_GROQ_FREE_PLAN_CONFIRMED`, `SYPHER_GROQ_FREE_MODELS` | Operator must confirm Free Plan status (no paid tier / card auto-upgrade) and specify exact allowed free model IDs. |
| **Google Gemini** (`FREE_ONLY`) | `GEMINI_API_KEY`, `SYPHER_GEMINI_BILLING_DISABLED_CONFIRMED`, `SYPHER_GEMINI_FREE_MODELS` | Operator must confirm Cloud Billing is unlinked/disabled on the API project and specify exact free-tier model IDs. |
| **Cloudflare Workers AI** (`FREE_ONLY`) | `CLOUDFLARE_ACCOUNT_ID`, `CLOUDFLARE_API_TOKEN`, `SYPHER_CLOUDFLARE_FREE_PLAN_CONFIRMED`, `SYPHER_CLOUDFLARE_OVERAGE_PROTECTED`, `SYPHER_CLOUDFLARE_FREE_MODELS` | Operator must confirm Workers Free plan, overage protection / zero paid usage exposure, and exact allowed `@cf/...` models. Note: direct Workers AI routing ignores `CLOUDFLARE_AI_GATEWAY_ID` (reserved). |
| **OpenAI / Anthropic** (`ALLOW_PAID` only) | `OPENAI_API_KEY`, `ANTHROPIC_API_KEY` | **Blocked whenever `SYPHER_BILLING_MODE=FREE_ONLY`.** Only usable if operator explicitly switches `SYPHER_BILLING_MODE=ALLOW_PAID` and configures dashboard spend caps. |

### 4.4 Android Endpoint & Signing Configuration
| Variable / Property Name | Scope | Purpose |
| --- | --- | --- |
| `SYPHER_CLOUD_BASE_URL` | Android Gradle build (`BuildConfig`) | Baked-in default HTTPS gateway URL (must use `https://` for release builds; optional — users can also set a self-hosted HTTPS URL in Account/Settings). |
| `SYPHER_RELEASE_KEYSTORE_PATH`, `SYPHER_RELEASE_KEYSTORE_PASSWORD`, `SYPHER_RELEASE_KEY_ALIAS`, `SYPHER_RELEASE_KEY_PASSWORD` | Release signing only | Existing authorized release signing keystore inputs; CI never synthesizes replacement release keys. |

### 4.5 Optional Settings
| Variable Name | Default | Purpose |
| --- | --- | --- |
| `SYPHER_CLOUD_ALLOWED_MODELS` | `""` | Comma-separated global allowlist pinning exact exposed model IDs across all sources. |
| `SYPHER_FREE_FALLBACK_GROUPS` | `""` | Semicolon-separated cross-source fallback chains (`source::model|source::model`). |
| `SYPHER_OPENROUTER_ALLOW_FREE_ROUTER`, `SYPHER_OPENROUTER_PROBE_KEY_LIMITS`, `SYPHER_OPENROUTER_APP_URL`, `SYPHER_OPENROUTER_APP_TITLE` | `true`, `true`, `https://sypherlabs.local`, `Sypher Labs` | OpenRouter free-router toggle, `/key` remaining-requests probe, and attribution headers. |
| `OPENROUTER_BASE_URL`, `GROQ_BASE_URL`, `GEMINI_BASE_URL`, `CLOUDFLARE_BASE_URL`, `CLOUDFLARE_AI_GATEWAY_ID` | Official vendor HTTPS URLs (`CLOUDFLARE_AI_GATEWAY_ID` unused/reserved) | Custom upstream API origin overrides (mainly for testing/proxies). |
| `SYPHER_MODEL_CACHE_TTL_SECONDS`, `SYPHER_SOURCE_COOLDOWN_DEFAULT_SEC`, `SYPHER_TRANSIENT_COOLDOWN_SEC`, `SYPHER_BILLING_BLOCKED_COOLDOWN_SEC` | `60`, `60`, `15`, `86400` | Discovery TTL and monotonic cooldown windows. |
| `SYPHER_ACCESS_TTL_SECONDS`, `SYPHER_USER_REFRESH_TTL_SECONDS`, `SYPHER_GUEST_REFRESH_TTL_SECONDS` | `900`, `2592000`, `604800` | Access JWT and session refresh token lifetimes. |
| `SYPHER_GUEST_*`, `SYPHER_USER_*`, `SYPHER_AUTH_IP_RPM`, `SYPHER_INTERRUPTED_OUTPUT_BUFFER_TOKENS` | See Section 5 | Daily request/token quotas, per-minute rate limits, and token reservation sizing. |
| `SYPHER_TEST_USER_A_USERNAME`, `SYPHER_TEST_USER_A_PASSWORD`, `SYPHER_TEST_USER_B_USERNAME`, `SYPHER_TEST_USER_B_PASSWORD`, `SYPHER_ALLOW_EPHEMERAL_REGISTER` | Verification-only (`false` default) | Optional pre-provisioned operator probe login credentials for `npm run verify:deployed` (`SYPHER_ALLOW_EPHEMERAL_REGISTER=true` explicitly opts in to creating probe users when pre-provisioned logins are omitted). |

---

## 5. Spending & Quota Controls

All quotas are enforced server-side inside atomic database transactions (`daily_usage_ledger`, `guest_issuance_ledger`, `quota_reservations`) — no CAPTCHA, device fingerprinting, or invasive tracking is used:

- `SYPHER_GUEST_DAILY_REQUESTS` (`25`) & `SYPHER_GUEST_DAILY_TOKENS` (`50000`)
- `SYPHER_GUEST_NETWORK_DAILY_REQUESTS` (`40`) & `SYPHER_GUEST_NETWORK_DAILY_TOKENS` (`80000`)
- `SYPHER_GUEST_ISSUANCE_HOURLY_LIMIT` (`5`) & `SYPHER_GUEST_ISSUANCE_DAILY_LIMIT` (`10`)
- `SYPHER_USER_DAILY_REQUESTS` (`200`) & `SYPHER_USER_DAILY_TOKENS` (`500000`)
- `SYPHER_GUEST_RPM` (`10`), `SYPHER_GUEST_NETWORK_RPM` (`15`), `SYPHER_USER_RPM` (`30`), `SYPHER_AUTH_IP_RPM` (`20`)
- `SYPHER_GUEST_RESERVATION_OUTPUT_TOKENS` (`2048`) & `SYPHER_USER_RESERVATION_OUTPUT_TOKENS` (`2048`)

---

## 6. Post-Deployment & Live AI Operator Verification Checklist

Run these 9 verification checks against the deployed public gateway URL (`CLOUD_URL=https://your-gateway.example.com`) when live keys and hosting credentials are available:

1. **Health, readiness & DB connectivity (`/health`, `/ready`)**:
   ```bash
   curl -sSf "$CLOUD_URL/health" && curl -sSf "$CLOUD_URL/ready"
   # Expect HTTP 200, "status": "ok", "billingMode": "FREE_ONLY", "database": { "ok": true }, "inferenceReady": true
   ```
2. **Automated deployed gateway E2E verification (`verify:deployed` — Checks A–G)**:
   ```bash
   cd backend
   # Default (non-mutating user check: verifies A-C + revokes guest session; reports D-G as BLOCKED):
   SYPHER_CLOUD_URL="$CLOUD_URL" npm run verify:deployed

   # Full A-G verification using pre-provisioned operator test accounts (preferred; never creates permanent accounts):
   SYPHER_CLOUD_URL="$CLOUD_URL" \
   SYPHER_TEST_USER_A_USERNAME=probe_user_a SYPHER_TEST_USER_A_PASSWORD=... \
   SYPHER_TEST_USER_B_USERNAME=probe_user_b SYPHER_TEST_USER_B_PASSWORD=... \
   npm run verify:deployed
   ```
   Verifies `/health`, `/ready` (`database.ok` & `inferenceReady` consistency), live model discovery, guest auth + billing guards (`403`), bounded SSE streaming (`requestTimeoutMs`, `sseIdleTimeoutMs`, `sseTotalTimeoutMs`, size caps), disposable conversation persistence/retrieval, cross-user isolation (`404`), and revocation (`401`) for both registered and guest sessions. Registered-account checks skip as `BLOCKED` by default unless pre-provisioned credentials (`SYPHER_TEST_USER_A_*`, `SYPHER_TEST_USER_B_*`) or explicit `--allow-ephemeral-register` / `SYPHER_ALLOW_EPHEMERAL_REGISTER=true` are supplied.
3. **Model catalog honesty & transient error non-caching (`/v1/models`)**:
   - Confirm `/v1/models` returns only billing-eligible verified models (`billingTier: "free"` in `FREE_ONLY`) or `status: "no_upstream_providers_configured"` when unconfigured — never fabricated models.
   - Confirm transient upstream outages do not poison the catalog cache once the upstream recovers.
4. **Real AI provider verification (bounded prompts, per configured provider)**:
   ```bash
   cd backend
   OPENROUTER_API_KEY=... GROQ_API_KEY=... GEMINI_API_KEY=... \
   CLOUDFLARE_ACCOUNT_ID=... CLOUDFLARE_API_TOKEN=... \
   npm run test:live
   ```
   Each configured provider validates `/health`, `/ready`, `/v1/models`, live Guest SSE streaming (`delta`, `usage`, `done`, quota deduction), Signed-In persisted conversation streaming, and cross-user `404` isolation. Providers without keys or confirmations report `BLOCKED`.
5. **Guest access & billing guard enforcement**:
   - Confirm `POST /v1/auth/guest` succeeds, guest chats work strictly on verified free routes, `POST /v1/conversations` returns `403 GUEST_NOT_ALLOWED`, and paid models (`gpt-4o`, `claude-*`, unconfirmed models) return `403 BILLING_GUARD_BLOCKED`.
6. **Registered-user ownership & session revocation**:
   - Confirm Alice's saved conversation cannot be read, modified, or attached to chat streams by Bob (`404 CONVERSATION_NOT_FOUND`), and logout/expired tokens fail with `401`.
7. **Concurrent multi-user isolation, quotas & RPM limits**:
   - Confirm concurrent registered/guest SSE streams keep histories, `daily_usage_ledger` counters, `429 DAILY_*_QUOTA_EXCEEDED`, and sliding-window `429 RATE_LIMITED` + `Retry-After` strictly isolated per account/guest network.
8. **Database persistence & crash recovery across server restart**:
   - Restart the gateway service (`Render` restart / container redeploy) and verify users, saved conversations, messages, cooldowns, and daily usage counters persist intact in PostgreSQL with zero orphaned `RESERVED` quota locks.
9. **Android APK wiring, device verification & authorized release signing**:
   - Inject `SYPHER_CLOUD_BASE_URL="$CLOUD_URL"` (`https://` enforced on release tasks; `vars.SYPHER_CLOUD_BASE_URL` supported cleanly in `.github/workflows/android-ci.yml`).
   - Test on a real Android device or emulator: unset URL shows clear setup explanation (no fake AI); valid URL connects, streams live replies, saves/syncs signed-in chats across restarts, and accurately surfaces `Offline` / `Unreachable` with `Retry` on network outages.
   - Provide the existing authorized release signing inputs via Gradle properties or environment variables (`SYPHER_RELEASE_KEYSTORE_PATH`, `SYPHER_RELEASE_KEYSTORE_PASSWORD`, `SYPHER_RELEASE_KEY_ALIAS`, `SYPHER_RELEASE_KEY_PASSWORD`) so `app/build.gradle.kts` signs cleanly without generating a replacement key:
   ```bash
   ./gradlew testDebugUnitTest lintDebug assembleRelease -PSYPHER_CLOUD_BASE_URL="$CLOUD_URL" --no-daemon --stacktrace
   ```
   Verify package continuity (`labs.sypher.app`, `versionCode=5`, `versionName=0.5.0`) and signer fingerprint (`apksigner verify --print-certs`) against prior releases before distributing.
