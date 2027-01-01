# Sypher Cloud Deployment & Live Verification Guide (`v0.5.0`)

This document describes how to deploy the **Sypher Cloud Gateway (`backend/`)** publicly with HTTPS + PostgreSQL, bind the Android client (`labs.sypher.app`, `v0.5.0` / `versionCode = 5`), verify real AI providers, and manage quotas/costs without fabricated responses or client-embedded keys.

---

## Current Verification & Deployment Status Matrix

| Area | Status | Notes |
| --- | --- | --- |
| Gateway code, DB migrations (`001`–`004`), CORS/HSTS/CSP, live `/health` DB ping, advisory migration locking, `FREE_ONLY` billing guard + cooldowns, quota reservations, and Android integration | **Implemented** | Complete in `backend/` and `app/`. |
| SQLite unit, gateway, security, and mock multi-provider tests (`npm run migrate`, `npm test`, `npm run security-check`) | **CI-Tested / Local Pass** | Runs locally (`30/30` gateway/unit/routing + `9/9` security tests) and in `.github/workflows/backend-ci.yml`. |
| Live PostgreSQL migration + concurrency + `ping()` suite (`npm run test:postgres`) | **CI-Tested** | Runs in `.github/workflows/backend-ci.yml` against `postgres:16-alpine` (requires `DATABASE_URL` locally). |
| Android unit tests, Robolectric UI tests, Lint, `apksigner` / `aapt2` metadata check, and debug APK build (`sypher-labs-v0.5.0-debug-apk`) | **CI-Tested** | Runs in `.github/workflows/android-ci.yml`. |
| Public HTTPS cloud deployment (Render / Fly.io / Cloud Run) | **Blocked (External Prerequisites Missing)** | No Render API key, cloud deploy credentials, or provisioned production Postgres `DATABASE_URL` exist in this environment. |
| Real AI provider verification (`OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `GEMINI_API_KEY`) | **Blocked (External Credentials Missing)** | `npm run test:live` reports `BLOCKED` per provider until real API keys are provided. |
| Authorized release APK signing & physical-device install verification | **Blocked (External Prerequisites Missing)** | No release signing keystore exists in the repository; CI never synthesizes a replacement signing key. |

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

## 4. Environment Variables Reference

| Variable | Default / Required | Purpose |
| --- | --- | --- |
| `NODE_ENV` | `development` (`production` in cloud) | Production enforces `>=32`-char `SYPHER_ACCESS_TOKEN_SECRET` and emits `Strict-Transport-Security`. |
| `DATABASE_URL` | Optional (`SQLITE_PATH` fallback) | PostgreSQL connection string (strongly recommended for deployed services). |
| `SYPHER_PG_SSL_MODE` | `auto` | `auto`, `disable`, `require`, `verify-full`, or `no-verify`. |
| `SYPHER_DATABASE_STATEMENT_TIMEOUT_MS` | `30000` | PostgreSQL per-statement timeout in ms. |
| `SYPHER_ACCESS_TOKEN_SECRET` | **Required in prod (`>=32` chars)** | HMAC-SHA256 signing key for short-lived access JWTs. |
| `SYPHER_ABUSE_HMAC_SECRET` | Derived fallback | Dedicated HMAC-SHA256 secret for guest network signal hashing (never logs or stores raw IPs). |
| `SYPHER_TRUST_PROXY` | `false` (`true` behind proxy) | Enables right-indexed `X-Forwarded-For` peer resolution (`SYPHER_TRUST_PROXY_HOPS`, default `1`). |
| `SYPHER_CORS_ALLOWED_ORIGINS` | `""` (deny cross-origin) | Comma-separated exact browser origins permitted via CORS; native Android clients do not send `Origin`. |
| `SYPHER_BILLING_MODE` | `FREE_ONLY` | `FREE_ONLY` enforces strict free-tier verification & blocks `OPENAI_API_KEY`/`ANTHROPIC_API_KEY`; `ALLOW_PAID` permits paid routes. |
| `OPENROUTER_API_KEY`, `GROQ_API_KEY`, `GEMINI_API_KEY`, `CLOUDFLARE_*` | Optional (server-only) | Enables live upstream catalog discovery and streaming (`GROQ`, `GEMINI`, and `CLOUDFLARE` require explicit `*_CONFIRMED` + `*_FREE_MODELS` flags under `FREE_ONLY`). |
| `OPENAI_API_KEY`, `ANTHROPIC_API_KEY` | Optional (server-only, blocked under `FREE_ONLY`) | Enables OpenAI/Anthropic shared-gateway routes only when `SYPHER_BILLING_MODE=ALLOW_PAID`. |
| `SYPHER_FREE_FALLBACK_GROUPS` | `""` | Optional semicolon-separated cross-source fallback chains (`source::model|source::model`). |
| `SYPHER_CLOUD_ALLOWED_MODELS` | `""` (all eligible models) | Optional comma-separated allowlist controlling exact exposed models and cost exposure. |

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

## 6. Post-Deployment & Live AI Verification Checklist

Run these against the deployed public gateway URL (`CLOUD_URL=https://your-gateway.example.com`):

1. **Health & DB verification**:
   ```bash
   curl -sSf "$CLOUD_URL/health"
   # Expect HTTP 200, "status": "ok", "version": "0.5.0", "database": { "ok": true }, and expected "configuredProviders"
   ```
2. **Real AI provider verification (bounded prompts, per provider)**:
   ```bash
   cd backend
   OPENROUTER_API_KEY=... GROQ_API_KEY=... GEMINI_API_KEY=... OPENAI_API_KEY=... ANTHROPIC_API_KEY=... npm run test:live
   ```
   Each configured provider validates `/health`, `/v1/models`, real Guest streaming (`delta`, `usage`, `done`, quota deduction), Signed-In persisted conversation streaming, and strict cross-user isolation (`404`). Providers without keys report `BLOCKED`.
3. **Android APK wiring & release signing** (run locally or in release pipeline with owner keystore):
   - Inject `SYPHER_CLOUD_BASE_URL="$CLOUD_URL"` (`https://` enforced on release tasks; `vars.SYPHER_CLOUD_BASE_URL` supported cleanly in `.github/workflows/android-ci.yml`).
   - Provide the existing authorized release signing inputs via Gradle properties or environment variables (`SYPHER_RELEASE_KEYSTORE_PATH`, `SYPHER_RELEASE_KEYSTORE_PASSWORD`, `SYPHER_RELEASE_KEY_ALIAS`, `SYPHER_RELEASE_KEY_PASSWORD`) so `app/build.gradle.kts` signs cleanly without generating a replacement key:
   ```bash
   ./gradlew testDebugUnitTest lintDebug assembleRelease -PSYPHER_CLOUD_BASE_URL="$CLOUD_URL" --no-daemon --stacktrace
   ```
   Verify package continuity (`labs.sypher.app`, `versionCode=5`, `versionName=0.5.0`) and signer fingerprint (`apksigner verify --print-certs`) against prior releases before distributing.
