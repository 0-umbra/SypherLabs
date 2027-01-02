# Sypher Cloud Deployment & Verification Guide (`v0.5.0`)

This guide prepares the **Sypher Cloud Gateway (`backend/`)** for a controlled zero-cost deployment using **Render** (Node.js 22 web host) + **Neon** (managed PostgreSQL host) + **`SYPHER_BILLING_MODE=FREE_ONLY`** routing, alongside the runtime-configurable Android client (`labs.sypher.app`, `v0.5.0` / `versionCode = 5`).

> **Scope & Safety Posture:** Preparing deployment manifests, checklists, and documentation does **not** deploy anything, provision external accounts, embed secrets, or activate paid AI routes.

---

## Current Verification & Readiness Matrix

| Area | Status | Notes |
| --- | --- | --- |
| Gateway code, SQLite & PostgreSQL migrations (`001`–`004`), CORS/HSTS/CSP, live `/health` + `/ready` DB ping, advisory migration locking, `FREE_ONLY` billing guard + cooldowns, atomic quota reservations, and Android runtime URL configuration | **Implemented** | Complete in `backend/` and `app/`. |
| SQLite unit, gateway, security, Phase 10–13 readiness, and mock multi-provider tests (`npm run migrate`, `npm test`, `npm run security-check`) | **CI-Tested / Local Pass** | Runs locally and in `.github/workflows/backend-ci.yml`. Uses mocked upstream servers and local SQLite; not a substitute for real provider checks. |
| Live PostgreSQL migration + concurrency + `ping()` + multi-user isolation suite (`npm run test:postgres`) | **CI-Tested** | Runs in `.github/workflows/backend-ci.yml` against `postgres:16-alpine` (requires `DATABASE_URL` locally). |
| Android unit tests, Robolectric UI tests, native `LiteRT-LM` JNI smoke suite (`test_lm.litertlm`), Lint, `apksigner` / `aapt2` metadata check, and debug APK build (`sypher-labs-v0.5.0-debug-apk`) | **CI-Tested** | Runs in `.github/workflows/android-ci.yml` with `SYPHER_CLOUD_BASE_URL` unset by default (runtime endpoint configuration tested in `SypherWorkspaceCoordinatorTest` & `Phase4CloudAndAccountUiTest`; local `.litertlm` container/engine/UI hardening tested in `LocalModelDownloaderAndStoreTest`, `LocalInferenceGatewayAndRepositoryTest`, `LiteRtLmRuntimeSmokeTest`, and `Phase8LocalInferenceUiAndE2ETest`). |
| Live Render web service + Neon PostgreSQL deployment | **Blocked (External Prerequisites Missing)** | No Render API credentials, Neon project `DATABASE_URL`, or live public `https://` gateway origin exist in this environment. |
| Real AI provider verification (`OPENROUTER_API_KEY`, `GROQ_API_KEY`, `GEMINI_API_KEY`, `CLOUDFLARE_API_TOKEN`, etc.) | **Blocked (External Credentials Missing)** | `npm run test:live` reports `BLOCKED` per provider until real API keys and required free-tier confirmations are provided. |
| Deployed HTTPS gateway E2E verification (`SYPHER_CLOUD_URL` + `npm run verify:deployed`) | **Blocked (External Prerequisites Missing)** | Exits cleanly as `BLOCKED` until a real deployed gateway `SYPHER_CLOUD_URL` with live keys is supplied. |
| Authorized release APK signing & physical-device install verification | **Blocked (External Prerequisites Missing)** | No release signing keystore exists in the repository; CI never synthesizes a replacement signing key. |

---

## Verification Scope Taxonomy (Mock vs Local vs Live vs Deployed vs Device)

Never treat simulated tests as live AI proof. Every check category verifies a distinct layer:

| Test Layer | Command / Entrypoint | External Dependencies | What It Proves |
| --- | --- | --- | --- |
| **1. Mock / Unit Tests** | `cd backend && npm test && npm run security-check`<br>`./gradlew testDebugUnitTest lintDebug` | None (in-memory / `MockWebServer` / SQLite) | Auth, `FREE_ONLY` billing guard, `render.yaml` & Neon TLS rules, quota transactions, non-cached discovery outage handling, Android runtime URL override, and SSRF protections. |
| **2. Local Integration Tests** | `cd backend && DATABASE_URL=... npm run test:postgres`<br>`bash scripts/ci-android-emulator-test.sh` | Local/CI Postgres 16 container or x86_64 Android emulator | SQL migrations `001`–`004`, `FOR UPDATE` concurrency, cross-user SQL isolation, and on-device LiteRT-LM runtime execution. |
| **3. Live Provider Tests** | `cd backend && npm run test:live` | Operator-supplied real provider API keys & free-plan confirmations | Local SQLite gateway -> real upstream AI API discovery, Guest + Signed-In streaming, DB persistence, and cross-user isolation. |
| **4. Production Deployment E2E Tests** | `cd backend && SYPHER_CLOUD_URL=https://... npm run verify:deployed` | Live HTTPS deployed gateway + Neon Postgres + real provider keys | Live `/health` & `/ready`, discovery, `FREE_ONLY` guard, Guest stream, Signed-In persisted stream, cross-user `404`, and logout revocation against the deployed service. |
| **5. Physical Android Device Tests** | Install APK (configured at build time OR runtime in Account/Settings) | Real Android hardware + live deployed HTTPS gateway (plus optional offline test with airplane mode for `.litertlm`) | Real network TLS, guest/registered streaming UX, offline/cold-start recovery (`Retry`), and independent offline local `LiteRT-LM` `.litertlm` download, preload, streaming, OpenCL GPU->CPU fallback, and unload. |

---

## 1. Safe Credential-Free Deployment Preflight Checklist

Run these checks locally or in CI **before** connecting Render, Neon, or provider credentials. None of these checks require API keys, passwords, database servers, or cloud logins:

- [ ] **Verify Clean Base & Node Runtime (`>= 22.0.0`)**:
  - `node -v` reports Node.js `v22.x` or newer.
  - `backend/package.json` includes optional dependency `"pg": "^8.16.0"` and `"engines": { "node": ">=22.0.0" }`.
- [ ] **Verify `FREE_ONLY` Blueprint Defaults (`backend/render.yaml`)**:
  - `SYPHER_BILLING_MODE` is `FREE_ONLY`.
  - Paid providers (`OPENAI_API_KEY`, `ANTHROPIC_API_KEY`) are **not** included in `render.yaml`.
  - Operator-confirmation flags (`SYPHER_GROQ_FREE_PLAN_CONFIRMED`, `SYPHER_GEMINI_BILLING_DISABLED_CONFIRMED`, `SYPHER_CLOUDFLARE_FREE_PLAN_CONFIRMED`, `SYPHER_CLOUDFLARE_OVERAGE_PROTECTED`) all default to `"false"`.
  - No `sypher-cloud-db` / Render Free 30-day PostgreSQL database block exists; `DATABASE_URL` uses `sync: false` for external Neon PostgreSQL, and `SYPHER_PG_SSL_MODE` is `require`.
- [ ] **Run Backend Migration, Unit, Security & Live-Gating Suites**:
  ```bash
  cd backend
  SQLITE_PATH=/tmp/sypher-preflight.sqlite SYPHER_ACCESS_TOKEN_SECRET=preflight-local-secret-minimum-32-chars-012345 npm run migrate
  rm -f /tmp/sypher-preflight.sqlite
  npm test
  npm run security-check
  node scripts/verifyLiveDeployment.mjs   # Must exit 0 with BLOCKED: SYPHER_CLOUD_URL is not set
  npm run test:live                       # Must skip cleanly as BLOCKED when keys are absent
  ```
- [ ] **Verify Post-Merge / Branch CI Checks**:
  - `Backend CI` (`Sypher Cloud Gateway Tests & Security Checks` + `Sypher Cloud PostgreSQL Integration Tests` against `postgres:16-alpine`) passes.
  - `Android CI` (`Build & Verify Debug APK` + `Android Emulator Instrumentation`) passes with `SYPHER_CLOUD_BASE_URL` unset.
- [ ] **Verify No Secrets in Repository**:
  - Confirm `.env` files, real API tokens, keystores, and production `DATABASE_URL` strings are absent from tracked Git history and working tree (`git status --short`).

---

## 2. Render + Neon PostgreSQL Deployment Guide (`FREE_ONLY`)

### 2.1 Architecture Overview
- **Node.js Gateway Host (Render)**: Runs `backend/` via `backend/render.yaml` (`plan: free` or `starter`, `rootDir: backend`, `startCommand: node src/index.mjs`, `healthCheckPath: /health`) behind Render's TLS reverse proxy.
- **PostgreSQL Host (Neon)**: External managed PostgreSQL (`DATABASE_URL` entered manually in Render Dashboard as an environment secret).
- **AI Routing (`SYPHER_BILLING_MODE=FREE_ONLY`)**: Server-side keys only; paid routes (`openai`, `anthropic`) are unconditionally blocked in code regardless of env keys, OpenRouter enforces zero-price `:free` / `openrouter/free` checks, and Groq/Gemini/Cloudflare stay disabled until explicit operator confirmations + allowlists are supplied.

### 2.2 Connection Requirements (Render -> Neon)
1. **Use Neon's DIRECT (Unpooled) Connection String — NOT `-pooler`**:
   - Copy the **Direct connection** string from Neon (hostname `ep-xxxx.REGION.aws.neon.tech`, **without** `-pooler`), e.g.:
     ```text
     postgresql://USER:PASSWORD@ep-xxxx.REGION.aws.neon.tech/neondb?sslmode=require
     ```
   - **Why `-pooler` must NOT be used**:
     - `PostgresStore` already maintains an application-side `pg.Pool` (`max: 10`, `idleTimeoutMillis: 30000`, `connectionTimeoutMillis: 10000`).
     - `migrate()` acquires a **session-level** advisory lock (`SELECT pg_advisory_lock(hashtext('sypher_cloud_migrations'))`). Neon's `-pooler` endpoint runs PgBouncer in **transaction pooling mode**, which does not preserve session-scoped advisory locks across transactions or support all PostgreSQL startup parameters cleanly.
     - Explicit multi-statement transactions (`withTransaction` using `BEGIN` / `SELECT ... FOR UPDATE` / `COMMIT`) and `statement_timeout` (`30000ms`) execute cleanly against Neon's direct endpoint.
2. **Render Network & Proxy Binding**:
   - Gateway binds `HOST=0.0.0.0` (default) and Render's injected `PORT`.
   - `SYPHER_TRUST_PROXY=true` and `SYPHER_TRUST_PROXY_HOPS=1` ensure `getClientIp()` extracts the real client peer IP using right-indexed `X-Forwarded-For` parsing (immune to client-prepended `X-Forwarded-For` spoofing).
   - Never expose the Render backend port directly bypassing Render's TLS proxy.

### 2.3 TLS Requirements
- **Backend -> Neon TLS (`pg.Pool` Effective TLS Enforcement)**:
  - `backend/render.yaml` pins `SYPHER_PG_SSL_MODE=require`, enforcing verified TLS (`{ rejectUnauthorized: true }`, full CA + hostname verification) unconditionally.
  - **Connection-string override protection & fail-closed startup**: `pg` (`pg-connection-string`) merges parsed `connectionString` SSL fields over explicit `Pool` `ssl` options inside `ConnectionParameters`, which can otherwise drop or weaken `rejectUnauthorized` when URL query parameters like `?sslmode=require`, `?uselibpqcompat=true`, `?sslmode=no-verify`, or `?ssl=0` are present. `PostgresStore` strips SSL-overriding URL query parameters inside `buildPgPoolConfig()`, rejects unsupported/conflicting SSL parameters on external hosts in `auto` mode, and verifies every instantiated `pg.Client` (`VerifiedSslClient` -> `assertEffectiveClientSsl`) before connecting. Additionally, `loadConfig()` and `PostgresStore` fail closed at configuration/startup—before accepting requests—if `NODE_ENV=production` is paired with `SYPHER_PG_SSL_MODE=disable` or `no-verify` on an external or ambiguous PostgreSQL host.
  - **Strict host classification (no implicit single-label or suffix trust)**: By default, only Unix domain sockets, loopback targets (`localhost`, `*.localhost`, `127.0.0.0/8`, `::1`, `::ffff:127.0.0.0/8`), and private IP literals (RFC 1918 `10/8`, `172.16/12`, `192.168/16`, RFC 4193 IPv6 ULA `fc00::/7`, and IPv4-mapped `::ffff:` private ranges) are treated as local/private. Ambiguous single-label hostnames (e.g., `postgres`, `dpg-internal`), `.internal`/`.local` suffixes, link-local/metadata/CGNAT/unspecified IPs (`169.254.0.0/16`, `fe80::/10`, `100.64.0.0/10`, `0.0.0.0/8`, `::`), and public `hostaddr` overrides fail closed as external—preventing DNS search-domain or split-DNS hijacking from relaxing TLS. Operators running isolated private Docker/Render internal single-label or exact `.internal` databases may explicitly opt in exact hostnames via `SYPHER_PG_TRUSTED_INTERNAL_HOSTS` (comma-separated exact hostnames only; wildcards, suffix patterns, IP literals, and public domains are rejected).
  - Keep `?sslmode=require` on Neon's `DATABASE_URL` as defense-in-depth, and keep `SYPHER_PG_SSL_MODE=auto` only for local `localhost`/loopback/Unix-socket PostgreSQL development (never set `disable` or `no-verify` in production).
- **Client / Android -> Render TLS**:
  - Render terminates public `https://` TLS automatically on `*.onrender.com` (and custom domains).
  - With `NODE_ENV=production`, the gateway emits `Strict-Transport-Security: max-age=31536000; includeSubDomains`, `Content-Security-Policy: default-src 'none'; frame-ancestors 'none'`, `Cross-Origin-Resource-Policy: same-site`, `X-Frame-Options: DENY`, and default-deny CORS (`SYPHER_CORS_ALLOWED_ORIGINS=""`).
  - Android enforces HTTPS via `network_security_config.xml` (`cleartextTrafficPermitted="false"` except `localhost`/`127.0.0.1`/`10.0.2.2`), `EndpointValidator`, `ProviderHttpClientFactory` (`ConnectionSpec.MODERN_TLS`, redirects disabled), and `SsrfGuardedDns`.

### 2.4 Database Migration Procedure
- Schema migrations live in `backend/migrations/001`–`004` (`*_postgres.sql`):
  1. `001_initial_postgres.sql`: `schema_migrations`, `users`, `guest_sessions`, `auth_sessions`, `conversations`, `messages`, `daily_usage_ledger`.
  2. `002_guest_abuse_controls_postgres.sql`: `guest_sessions.network_signal_hash`, `guest_issuance_ledger`.
  3. `003_token_reservations_postgres.sql`: `daily_usage_ledger.reserved_tokens`, `quota_reservations`.
  4. `004_free_routing_and_cooldowns_postgres.sql`: `quota_reservations` & `messages` source/billing columns, `upstream_source_state`.
- **Execution Paths**:
  - `preDeployCommand: node src/migrate.mjs` runs migrations before switching traffic on paid Render plans.
  - Because **Render Free web services skip `preDeployCommand`**, `node src/index.mjs` (`createSypherCloudServer()`) also invokes `await store.migrate()` automatically at boot before opening HTTP traffic.
  - Concurrency safety: `PostgresStore.migrate()` acquires `pg_advisory_lock(hashtext('sypher_cloud_migrations'))`, applies idempotent `IF NOT EXISTS` DDL + `ON CONFLICT (version) DO NOTHING`, and unlocks in `finally`.
  - Crash recovery at startup: right after `store.migrate()`, `createSypherCloudServer()` runs `store.reconcileStaleReservations()` (`FOR UPDATE SKIP LOCKED`) to settle any orphaned `RESERVED` quota locks older than `upstreamStreamTimeoutMs + 60s` (`240s`), and loads persisted `upstream_source_state` cooldowns.
- **Manual Pre-Deploy Migration (Optional)**:
  ```bash
  cd backend
  npm install --omit=dev
  DATABASE_URL="postgresql://USER:PASSWORD@ep-xxxx.REGION.aws.neon.tech/neondb?sslmode=require" \
  SYPHER_PG_SSL_MODE=require \
  npm run migrate
  ```

### 2.5 Health, Readiness & Shutdown Handling
- **Endpoints (`backend/src/routes/health.mjs`)**:
  - Both `GET /health` and `GET /ready` execute a live `store.ping(3000)` (`SELECT 1` with a 3-second timeout, keeping `/health` well under Render's 5-second health check window), sync persisted cooldowns, and return:
    - `HTTP 200` (`status: "ok"`) when Neon responds within 3s.
    - `HTTP 503` (`status: "degraded"`) when `store.ping()` fails or times out.
  - Payload distinguishes `database.ok` (`true`/`false`), `inferenceReady` (`true` only when `database.ok` is `true` and at least one configured provider is available / not in cooldown), `billingMode` (`FREE_ONLY`), `configuredProviders`, `sources`, and `blockedSources`.
  - Note on Neon auto-suspend: because `store.migrate()` connects at startup (`connectionTimeoutMillis: 10000`), Neon wakes before `app.listen()`. If Neon later auto-suspends after 5 minutes while Render remains warm and a `/health` probe hits during a `> 3s` Neon compute resume, that single probe returns `503 degraded` while the subsequent query succeeds once Neon finishes waking.
- **Graceful Shutdown (`backend/src/index.mjs`, `backend/src/server.mjs`)**:
  - `SIGINT` and `SIGTERM` trigger a single-flight `shutdown()` handler calling `app.close()`, which runs `server.closeAllConnections?.()`, `server.close(...)`, and `await store.close()` (`pool.end()`).
  - Closing active sockets triggers `req`/`res` close handlers on any mid-flight SSE stream, aborting upstream provider fetches immediately; any quota reservation still `RESERVED` if `pool.end()` completes before `finalizeStreamQuota` finishes is automatically reconciled on next startup by `reconcileStaleReservations()`.

### 2.6 Secret Configuration Requirements
- **`SYPHER_ACCESS_TOKEN_SECRET`** (**Required in production**, `>= 32` random chars):
  - `config.mjs` refuses to start when `NODE_ENV=production` if this is missing or `< 32` chars.
  - `backend/render.yaml` sets `generateValue: true` so Render generates a cryptographically random value automatically.
- **`SYPHER_ABUSE_HMAC_SECRET`** (**Recommended in production**, `>= 32` random chars):
  - Dedicated HMAC-SHA256 secret for privacy-preserving guest network hashing (`guest_net:<hmac>`; falls back to derived subkey if omitted, `generateValue: true` in `render.yaml`).
- **`DATABASE_URL`** (**Required**):
  - Marked `sync: false` in `render.yaml` so you paste Neon's URI strictly in Render Dashboard Environment (never committed to Git).
- **Upstream Provider Keys** (Server-side only):
  - Supply at least one verified free-tier provider key (`OPENROUTER_API_KEY`, or Groq/Gemini/Cloudflare with their mandatory confirmations & allowlists) exclusively in Render Environment.
  - Never commit secrets to `.env` in Git or embed keys in the Android APK.
- If generating secrets manually for Docker/CLI:
  ```bash
  node -e "console.log(require('crypto').randomBytes(48).toString('base64url'))"
  ```

### 2.7 Backup & Recovery Considerations
- **Stateless Web Tier vs Stateful Neon Tier**: Render web containers hold no durable state (`SQLITE_PATH` is ignored when `DATABASE_URL` is set). All users, sessions, conversations, messages, usage ledgers, and upstream cooldowns live in Neon PostgreSQL.
- **Zero 30-Day Expiration**: Unlike Render Free PostgreSQL (which deletes databases after 30 days), Neon Free projects do not expire on a 30-day timer.
- **Backups Before Schema Changes / Releases**:
  - Use Neon's built-in **Point-in-Time Restore (PITR) / instant branch snapshot** before running major schema updates or manual database maintenance.
  - For offline/portable backups, run logical `pg_dump` over TLS against Neon's direct endpoint (keep backups encrypted and never commit SQL dumps to Git):
    ```bash
    pg_dump --format=custom --no-owner --no-acl "$DATABASE_URL" -f sypher-cloud-$(date +%F).dump
    ```
- **Client Recovery**: Signed-in Android clients maintain a strict `userId`-scoped local DataStore cache (`account_chat_cache_v4_<userId>`) and Keystore-sealed tokens; signing out or switching endpoints wipes local credentials cleanly.

### 2.8 Free-Tier Limitations (Render Free + Neon Free + Free AI Providers)
1. **Render Free Web Service**:
   - Sleeps after **15 minutes of inactivity**, causing **30–60s cold starts** on wake (Android `SypherCloudApiClient` uses a 65s REST timeout and exposes `Retry Sypher Cloud` / `Retry Connection` recovery UI).
   - Skips `preDeployCommand` (mitigated automatically by startup `store.migrate()`).
   - Bounded monthly free instance compute hours and outbound bandwidth.
   - Single web instance: `SlidingWindowRateLimiter` (`*_RPM`) is in-memory per process; daily/hourly caps (`daily_usage_ledger`, `guest_issuance_ledger`, `quota_reservations`) remain atomic in Neon PostgreSQL.
2. **Neon Free PostgreSQL**:
   - Auto-suspends compute after **5 minutes of inactivity** (`~0.5–4s` wake latency on first query after suspend; `idleTimeoutMillis: 30_000` releases pool connections promptly so auto-suspend works as intended).
   - Free storage, compute-hour, and PITR history window limits apply per Neon's free tier; upgrade Neon/Render plans before heavy multi-user traffic.
3. **Free-Tier Upstream AI Providers**:
   - Upstream free routes enforce strict provider RPM/RPD caps and may return `429` or `503` during peak demand; `sourceCooldownRegistry` + `SYPHER_FREE_FALLBACK_GROUPS` rotate across eligible free sources automatically pre-output.

### 2.9 Render Blueprint Setup Steps (`backend/render.yaml`)
1. In the **Neon Console**, create a PostgreSQL project/database and copy its **Direct connection** string (`postgresql://USER:PASSWORD@ep-xxxx.REGION.aws.neon.tech/neondb?sslmode=require` — verify `-pooler` is **not** in the host).
2. In the **Render Dashboard**, connect `0-umbra/SypherLabs` (targeting `develop`) as a **Blueprint** using `backend/render.yaml`.
3. When prompted for `sync: false` variables:
   - Paste Neon's direct URI into `DATABASE_URL`.
   - Leave `SYPHER_BILLING_MODE=FREE_ONLY` and `SYPHER_PG_SSL_MODE=require`.
   - Optionally supply `OPENROUTER_API_KEY` (and/or Groq/Gemini/Cloudflare keys **only** after verifying vendor dashboards and setting their required `*_CONFIRMED` + `*_FREE_MODELS` variables).
4. After Render finishes deploying, inspect `/health` and `/ready`, then run `npm run verify:deployed` (Section 6).

---

## 3. Alternative Option: Deploy via Docker (`backend/Dockerfile`)

Works on Fly.io, Google Cloud Run, Railway, or any HTTPS-terminated reverse proxy paired with Neon PostgreSQL:

```bash
cd backend
docker build -t sypher-cloud-gateway:0.5.0 .
docker run -d \
  -p 8787:8787 \
  -e NODE_ENV=production \
  -e DATABASE_URL="postgresql://USER:PASS@ep-xxxx.REGION.aws.neon.tech/neondb?sslmode=require" \
  -e SYPHER_PG_SSL_MODE=require \
  -e SYPHER_ACCESS_TOKEN_SECRET="$(node -e "console.log(require('crypto').randomBytes(48).toString('base64url'))")" \
  -e SYPHER_ABUSE_HMAC_SECRET="$(node -e "console.log(require('crypto').randomBytes(48).toString('base64url'))")" \
  -e SYPHER_TRUST_PROXY=true \
  -e SYPHER_TRUST_PROXY_HOPS=1 \
  -e SYPHER_BILLING_MODE=FREE_ONLY \
  -e OPENROUTER_API_KEY="sk-or-..." \
  sypher-cloud-gateway:0.5.0
```

Security posture of `backend/Dockerfile`:
- Runs as non-root `node` user (`USER node`).
- Uses `npm install --omit=dev --ignore-scripts` and fails cleanly if `pg` import or package install fails.
- Exposes container `HEALTHCHECK` calling `/health` (`200 ok` only when DB `ping()` succeeds; `503 degraded` otherwise).

---

## 4. Environment Variables Reference (Required vs Operator-Confirmed vs Optional)

Keep all secret values out of source control and Android APK assets. Supply server secrets exclusively through Render / cloud runtime environment configuration.

### 4.1 Required Variables (Production Render + Neon)
| Variable Name | Render / Prod Value | Purpose |
| --- | --- | --- |
| `NODE_ENV` | `production` | Enforces `>=32`-char `SYPHER_ACCESS_TOKEN_SECRET` and emits `Strict-Transport-Security`. |
| `SYPHER_ACCESS_TOKEN_SECRET` | Random `>=32` chars (`generateValue: true`) | HMAC-SHA256 signing key for short-lived access JWTs (startup fails closed if missing/short in prod). |
| `DATABASE_URL` | Neon **direct** (non-`-pooler`) `?sslmode=require` URI | Durable PostgreSQL storage for users, sessions, conversations, quotas, and cooldowns. |
| `SYPHER_PG_SSL_MODE` | `require` (in Render+Neon; `auto` default locally) | Enforces verified TLS `{ rejectUnauthorized: true }` for Neon connections. |
| `SYPHER_TRUST_PROXY` | `true` behind Render / TLS proxy (`false` default locally) | Enables right-indexed `X-Forwarded-For` peer resolution (`SYPHER_TRUST_PROXY_HOPS`). |
| `SYPHER_BILLING_MODE` | `FREE_ONLY` | Enforces strict zero-cost verification & unconditionally blocks `openai` / `anthropic` routes. |

### 4.2 Operator-Confirmed Variables (`FREE_ONLY` Safety Assertions)
> **Operator Safety Note**: Neither Groq, Google Gemini, nor Cloudflare API endpoints allow the gateway to remotely prove account-level billing tiers or spend caps. Every flag below defaults to `false` and **must stay `false`** unless an authorized operator independently verifies the vendor dashboard and explicitly populates the pinned free model allowlist.

| Provider | Required Variable Names (when enabling) | Operator Verification Needed Before Setting `true` |
| --- | --- | --- |
| **Groq** (`FREE_ONLY`) | `GROQ_API_KEY`, `SYPHER_GROQ_FREE_PLAN_CONFIRMED=true`, `SYPHER_GROQ_FREE_MODELS` | Confirm Free Plan status (no paid tier / card auto-upgrade) and list exact allowed free model IDs. |
| **Google Gemini** (`FREE_ONLY`) | `GEMINI_API_KEY`, `SYPHER_GEMINI_BILLING_DISABLED_CONFIRMED=true`, `SYPHER_GEMINI_FREE_MODELS` | Confirm GCP Cloud Billing is unlinked/disabled on the API project and list exact free-tier model IDs. |
| **Cloudflare Workers AI** (`FREE_ONLY`) | `CLOUDFLARE_ACCOUNT_ID`, `CLOUDFLARE_API_TOKEN`, `SYPHER_CLOUDFLARE_FREE_PLAN_CONFIRMED=true`, `SYPHER_CLOUDFLARE_OVERAGE_PROTECTED=true`, `SYPHER_CLOUDFLARE_FREE_MODELS` | Confirm Workers Free plan, overage protection / zero paid usage exposure, and exact `@cf/...` model allowlist. |

### 4.3 Optional Configuration Variables (Defaults & Overrides)
| Variable Name | Default / Example | Purpose |
| --- | --- | --- |
| `SYPHER_ABUSE_HMAC_SECRET` | Random `>=32` chars (`generateValue: true` on Render) | Dedicated HMAC-SHA256 secret for guest network signal hashing (falls back to derived subkey if unset; raw IPs are never stored). |
| `HOST`, `PORT` | `0.0.0.0`, `8787` (platform-injected on Render) | Listen host/port (`0.0.0.0` required for Render/Docker). |
| `SYPHER_TRUST_PROXY_HOPS` | `1` | Exact count of trusted reverse proxies appending to `X-Forwarded-For`. |
| `SYPHER_CORS_ALLOWED_ORIGINS` | `""` (default-deny cross-origin) | Comma-separated exact HTTPS browser origins if web clients call the API; native Android sends no `Origin`. |
| `SYPHER_DATABASE_STATEMENT_TIMEOUT_MS` | `30000` | PostgreSQL per-statement timeout in milliseconds (`1000..300000`). |
| `SYPHER_PG_TRUSTED_INTERNAL_HOSTS` | `""` (empty; zero implicit single-label/suffix trust) | Comma-separated exact internal hostnames (exact single-label or `.internal` only; wildcards, suffix patterns, IP literals, and public domains rejected). |
| `SQLITE_PATH` | `./data/sypher-cloud.sqlite` | Local SQLite database path used **only** when `DATABASE_URL` is unset. |
| `OPENROUTER_API_KEY` | Unset | Enables OpenRouter zero-price `:free` / `openrouter/free` models automatically verified against OpenRouter pricing metadata. |
| `SYPHER_OPENROUTER_ALLOW_FREE_ROUTER`, `SYPHER_OPENROUTER_PROBE_KEY_LIMITS`, `SYPHER_OPENROUTER_APP_URL`, `SYPHER_OPENROUTER_APP_TITLE` | `true`, `true`, `https://sypherlabs.local`, `Sypher Labs` | OpenRouter free-router toggle, `/key` remaining-requests probe, and attribution headers. |
| `SYPHER_CLOUD_ALLOWED_MODELS` | `""` | Comma-separated global allowlist pinning exact exposed model IDs across all sources. |
| `SYPHER_FREE_FALLBACK_GROUPS` | `""` | Semicolon-separated cross-source fallback chains (`source::model|source::model`). Every candidate still passes `billingGuard`. |
| `OPENROUTER_BASE_URL`, `GROQ_BASE_URL`, `GEMINI_BASE_URL`, `CLOUDFLARE_BASE_URL`, `CLOUDFLARE_AI_GATEWAY_ID` | Official vendor HTTPS URLs (`CLOUDFLARE_AI_GATEWAY_ID` reserved/unused) | Custom upstream API origin overrides (mainly for testing/proxies). |
| `SYPHER_MODEL_CACHE_TTL_SECONDS`, `SYPHER_SOURCE_COOLDOWN_DEFAULT_SEC`, `SYPHER_TRANSIENT_COOLDOWN_SEC`, `SYPHER_BILLING_BLOCKED_COOLDOWN_SEC` | `60`, `60`, `15`, `86400` | Discovery TTL and monotonic cooldown windows. |
| `SYPHER_ACCESS_TTL_SECONDS`, `SYPHER_USER_REFRESH_TTL_SECONDS`, `SYPHER_GUEST_REFRESH_TTL_SECONDS` | `900`, `2592000`, `604800` | Access JWT (`15m`), user refresh (`30d`), and guest refresh (`7d`) lifetimes. |
| `SYPHER_GUEST_*`, `SYPHER_USER_*`, `SYPHER_AUTH_IP_RPM`, `SYPHER_INTERRUPTED_OUTPUT_BUFFER_TOKENS` | See Section 5 | Daily request/token quotas, per-minute rate limits, and token reservation sizing. |
| `OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `SYPHER_CLOUDFLARE_ALLOW_PAID` | Unset / `false` (`ALLOW_PAID` mode only) | **Blocked whenever `SYPHER_BILLING_MODE=FREE_ONLY`.** Omitted from `backend/render.yaml`. |

### 4.4 Android Endpoint & Signing Configuration (No Rebuild Required for URL)
- **Runtime Configuration Without Rebuilding the APK**:
  - `app/build.gradle.kts` leaves `SYPHER_CLOUD_BASE_URL` empty (`""`) by default when unset.
  - Users and operators can configure, switch, or clear the `https://` Sypher Cloud gateway URL **at runtime on any installed APK** without rebuilding:
    1. Open `AccountAccessDialog` from the **Top Bar Account Chip**, **Dashboard Access Mode Card**, **Chat Empty State (`Sypher Cloud Setup`)**, or **Settings -> Sypher Cloud & Account -> `Sign In / Configure Sypher Cloud`**.
    2. Expand **Configure URL** (auto-expanded when unset), enter the `https://...` gateway URL, and tap **Save URL**.
    3. `SypherWorkspaceCoordinator.setCloudEndpointOverride()` validates HTTPS via `EndpointValidator`, resets any stale tokens/caches from a prior server, persists the override in DataStore (`cloud_endpoint_override_v4`), and immediately probes `/v1/models`. **Reset** reverts cleanly to the build default (`BuildConfig.SYPHER_CLOUD_BASE_URL`).

| Variable / Property Name | Scope | Purpose |
| --- | --- | --- |
| `SYPHER_CLOUD_BASE_URL` | Optional build-time Gradle property / env (`BuildConfig`) | Baked-in default HTTPS gateway URL (must use `https://` for release tasks; optional because runtime override works without rebuilding). |
| `SYPHER_RELEASE_KEYSTORE_PATH`, `SYPHER_RELEASE_KEYSTORE_PASSWORD`, `SYPHER_RELEASE_KEY_ALIAS`, `SYPHER_RELEASE_KEY_PASSWORD` | Release signing only | Existing authorized release signing keystore inputs; CI never synthesizes replacement release keys. |

### 4.5 Verification-Only Variables (Opt-In `verify:deployed`)
| Variable Name | Default | Purpose |
| --- | --- | --- |
| `SYPHER_CLOUD_URL` | Unset (`BLOCKED` exit `0` unless `--require-live`) | Target deployed `https://` gateway URL for `npm run verify:deployed`. |
| `SYPHER_LIVE_VERIFY_MODEL` | Unset (uses first available model) | Optional model ID override for deployed probe chat turns. |
| `SYPHER_TEST_USER_A_USERNAME`, `SYPHER_TEST_USER_A_PASSWORD`, `SYPHER_TEST_USER_B_USERNAME`, `SYPHER_TEST_USER_B_PASSWORD` | Unset | Pre-provisioned operator probe accounts allowing Checks D–G (`login` only; avoids registering permanent users). |
| `SYPHER_ALLOW_EPHEMERAL_REGISTER` | `false` | Explicitly opts in to creating temporary probe accounts if pre-provisioned logins are omitted. |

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

Run these 9 verification checks against the deployed public gateway URL (`CLOUD_URL=https://your-gateway.onrender.com`) only when external hosting, Neon `DATABASE_URL`, and live free-tier provider keys are provisioned:

1. **Health, readiness & Neon DB connectivity (`/health`, `/ready`)**:
   ```bash
   curl -sSf "$CLOUD_URL/health" && curl -sSf "$CLOUD_URL/ready"
   # Expect HTTP 200, "status": "ok", "storageDriver": "postgres", "billingMode": "FREE_ONLY", "database": { "ok": true }, "inferenceReady": true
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
3. **Model catalog honesty & transient error non-caching (`/v1/models`)**:
   - Confirm `/v1/models` returns only billing-eligible verified models (`billingTier: "free"` in `FREE_ONLY`) or `status: "no_upstream_providers_configured"` when unconfigured — never fabricated models.
4. **Real AI provider verification (bounded prompts, per configured provider)**:
   ```bash
   cd backend
   OPENROUTER_API_KEY=... npm run test:live
   ```
   Providers without keys or confirmations report `BLOCKED`.
5. **Guest access & billing guard enforcement**:
   - Confirm `POST /v1/auth/guest` succeeds, guest chats work strictly on verified free routes, `POST /v1/conversations` returns `403 GUEST_NOT_ALLOWED`, and paid models (`openai/gpt-4o`, `claude-*`, unconfirmed models) return `403 BILLING_GUARD_BLOCKED`.
6. **Registered-user ownership & session revocation**:
   - Confirm Alice's saved conversation cannot be read, modified, or attached to chat streams by Bob (`404 CONVERSATION_NOT_FOUND`), and logout/expired tokens fail with `401`.
7. **Concurrent multi-user isolation, quotas & RPM limits**:
   - Confirm concurrent registered/guest SSE streams keep histories, `daily_usage_ledger` counters, `429 DAILY_*_QUOTA_EXCEEDED`, and sliding-window `429 RATE_LIMITED` + `Retry-After` strictly isolated per account/guest network.
8. **Neon persistence & crash recovery across Render service restart**:
   - Trigger a manual restart/redeploy on Render and verify users, saved conversations, messages, cooldowns, and daily usage counters persist intact in Neon PostgreSQL with zero orphaned `RESERVED` quota locks.
9. **Android APK runtime binding, on-device LiteRT-LM offline check & optional build/release signing**:
   - Either install the CI debug APK (`sypher-labs-v0.5.0-debug-apk`) and enter `$CLOUD_URL` at runtime via **Account / Settings -> Configure URL -> Save URL**, OR bake `SYPHER_CLOUD_BASE_URL="$CLOUD_URL"` into a release build using an existing authorized release keystore:
   ```bash
   ./gradlew testDebugUnitTest lintDebug assembleRelease -PSYPHER_CLOUD_BASE_URL="$CLOUD_URL" --no-daemon --stacktrace
   ```
   - Verify package continuity (`labs.sypher.app`, `versionCode=5`, `versionName=0.5.0`) and signer fingerprint (`apksigner verify --print-certs`) against prior releases before distributing.
   - On a 64-bit (>= 4 GB RAM) Android test device, download a curated `Apache-2.0` `.litertlm` bundle (`Qwen3 0.6B (INT4)`) in **Connections**, toggle airplane mode, preload/stream a local prompt, verify GPU->CPU fallback if OpenCL is unsupported, and exercise **Unload Engine** + bundle removal.
