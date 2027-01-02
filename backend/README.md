# Sypher Cloud Gateway (`backend/`)

Self-contained Node.js 22+ managed AI gateway, session authentication service, quota enforcer, and user-isolated conversation persistence API for **Sypher Labs v0.5.0**.

## What It Implements

- **Server-Side Managed AI Gateway** (`src/upstream/providerCatalog.mjs`, `src/upstream/providerRouter.mjs`, `src/upstream/billingGuard.mjs`, `src/upstream/sourceCooldownRegistry.mjs`):
  - Holds provider credentials strictly server-side (`process.env`), defaulting to `SYPHER_BILLING_MODE=FREE_ONLY` (fail-closed zero-price verification for OpenRouter `:free`/`openrouter/free`, operator-confirmed allowlists for Groq, Google Gemini, and Cloudflare Workers AI, and automatic blocking of paid `OPENAI_API_KEY`/`ANTHROPIC_API_KEY` routes unless `SYPHER_BILLING_MODE=ALLOW_PAID`).
  - Probes only configured and billing-eligible upstream providers, filters out non-chat models (embeddings, image/audio/realtime/TTS/Veo/moderation), and optionally restricts models via `SYPHER_CLOUD_ALLOWED_MODELS`.
  - If no upstream provider keys (or eligible `FREE_ONLY` sources) are configured, `/v1/models` honestly returns `models: []` with `status: "no_upstream_providers_configured"` rather than fabricating models. When all configured providers fail discovery simultaneously, `/v1/models` returns `status: "error"` without poisoning the discovery cache, and `POST /v1/chat/stream` responds with `503 UPSTREAM_UNAVAILABLE` so the next request recovers immediately once upstream comes back.
  - Streams unified SSE frames (`start`, `delta`, `usage`, `done`, `error`) over `POST /v1/chat/stream` with pre-output failover across verified free fallback chains (`SYPHER_FREE_FALLBACK_GROUPS`), DB-backed monotonic source/model cooldowns, fail-closed `UPSTREAM_EMPTY_RESPONSE` handling if an upstream returns zero text deltas, and immediate `AbortController` cancellation propagation on client disconnect.
- **Operational Readiness & HTTP Hardening** (`src/routes/health.mjs`, `src/httpHelpers.mjs`, `src/server.mjs`, `src/db/postgresStore.mjs`):
  - `GET /health` and `GET /ready` both execute a live `store.ping()` database check (`200 ok` when healthy, `503 degraded` when unreachable).
  - Strict default-deny CORS (`SYPHER_CORS_ALLOWED_ORIGINS`), `Content-Security-Policy: default-src 'none'; frame-ancestors 'none'`, `Cross-Origin-Resource-Policy: same-site`, and production `Strict-Transport-Security`.
  - Configurable PostgreSQL TLS mode (`SYPHER_PG_SSL_MODE`), pool `connectionTimeoutMillis` / idle error handler, and statement timeout (`SYPHER_DATABASE_STATEMENT_TIMEOUT_MS`).
- **Authentication & Sessions** (`src/routes/auth.mjs`, `src/crypto/`):
  - `POST /v1/auth/guest`: issues a session-backed short-lived guest JWT (`15m` default) + opaque refresh token (`7d` default). Guest sessions can discover models and chat within guest quotas, and are rejected (`403`) on all saved-chat endpoints.
  - `POST /v1/auth/register` & `POST /v1/auth/login`: `scrypt` (`N=16384, r=8, p=1`) per-user 16-byte salted password hashing + constant-time verification; collects only username + password (minimal PII).
  - `POST /v1/auth/refresh`: atomic single-use refresh token rotation storing only SHA-256 hashes in the database, assigning expiry from the stored session's `subject_type` (`guestRefreshTtlSeconds` vs `userRefreshTtlSeconds`) and keeping `auth_sessions.expires_at` and `guest_sessions.expires_at` synchronized, with automatic session-family revocation on token replay.
  - `POST /v1/auth/logout`: revokes the entire session family and linked `guest_sessions` row immediately, invalidating both refresh tokens and any remaining access token lifetime.
- **Persistent User-Isolated Conversations** (`src/routes/conversations.mjs`, `src/db/`):
  - Cursor-paginated `GET /v1/conversations` and `GET /v1/conversations/:id/messages`.
  - Strict `WHERE id = ? AND user_id = ?` authorization using the verified JWT `sub` claim.
  - Idempotent `POST /v1/conversations/import` (`import_batch_id` + `client_message_id` uniqueness) for safe guest-to-account conversation transfer without duplicate messages.
  - Versioned SQL migrations (`001_initial_*`, `002_guest_abuse_controls_*`, `003_token_reservations_*`, `004_source_cooldowns_*`) supporting both PostgreSQL (`DATABASE_URL` with optional `pg` dependency) and built-in SQLite (`SQLITE_PATH`, default `./data/sypher-cloud.sqlite`).
- **Rate Limits, Quotas & Guest Abuse Protection** (`src/security/`, `src/db/`):
  - **Privacy-preserving server-side network signal**: `getClientIp()` resolves peer IP using right-indexed `SYPHER_TRUST_PROXY` / `SYPHER_TRUST_PROXY_HOPS` validation (`net.isIP`, preventing forged left-hand `X-Forwarded-For` prefixes) and normalizes IPv4-mapped IPv6 and ephemeral IPv6 addresses to `/64` prefixes. It is hashed with a keyed HMAC-SHA256 (`SYPHER_ABUSE_HMAC_SECRET` or a subkey derived from `SYPHER_ACCESS_TOKEN_SECRET`); raw IPs are never written to the database. `clientInstallId` is treated purely as unverified optional metadata and never relied on for device identity or quota enforcement.
  - **Persistent atomic guest session issuance limits** (`guest_issuance_ledger`): atomically caps hourly (`SYPHER_GUEST_ISSUANCE_HOURLY_LIMIT`, default `5`) and daily (`SYPHER_GUEST_ISSUANCE_DAILY_LIMIT`, default `10`) guest session creation per network signal inside SQLite (`BEGIN IMMEDIATE`) and PostgreSQL (`SELECT ... FOR UPDATE` in deterministic ascending window order) transactions so concurrent requests and restarts cannot bypass caps.
  - **Dual-key atomic request & conservative token reservation** (`daily_usage_ledger` + `quota_reservations`):
    - Before calling upstream in `POST /v1/chat/stream`, `computeStreamTokenReservation()` computes a server-side budget (`estimatedInputTokens = max(8, ceil(chars / 3) + msgCount * 8)` plus `SYPHER_GUEST_RESERVATION_OUTPUT_TOKENS` `2048` / `SYPHER_USER_RESERVATION_OUTPUT_TOKENS` `2048`, never trusting client-supplied token estimates). It atomically checks and reserves both request count and `reserved_tokens` across `guest:<id>` and `guest_net:<hmac>` (locked in deterministic `subject_key ASC` order) inside a single transaction, blocking concurrent streams whose collective reservations exceed remaining guest session or aggregate network capacity.
    - Upon stream settlement, `finalizeStreamQuota()` locks the `quota_reservations` row (`FOR UPDATE` in PostgreSQL) and ledger rows in deterministic order, enforcing `WHERE status = 'RESERVED'` so duplicate completion, cancellation, or refund calls are strict no-ops.
    - **Completed streams** reconcile `reserved_tokens` against actual provider-reported `totalTokens` (releasing unused reserved tokens immediately, or applying full reported usage if actual exceeds the reservation).
    - **Pre-output failures**: `UPSTREAM_AUTH_ERROR` before output emits releases all reserved tokens and refunds the request count (`status = 'REFUNDED'`); other pre-output HTTP rejections (`429`/`5xx`/network errors before delta or usage) release all reserved tokens (`0` tokens charged) while retaining the request count.
    - **Interrupted, cancelled, or timed-out streams**: if full provider usage was not emitted, `computeStreamTokenSettlement()` applies a documented conservative fallback—charging `inputTokens` (or `estimatedInputTokens`) plus any partial streamed output (`ceil(assistantChars / 3) + SYPHER_INTERRUPTED_OUTPUT_BUFFER_TOKENS`, default `128`), clamped to `reserved_tokens`, rather than silently forgiving potentially consumed generation.
    - **Crash recovery**: server startup invokes `reconcileStaleReservations()` (`FOR UPDATE SKIP LOCKED` in PostgreSQL) to settle any orphaned `RESERVED` rows older than `upstreamStreamTimeoutMs + 60s`.
  - **Burst limits & input hardening**: in-memory sliding-window RPM rate limits per subject (`chat_rpm:*`), per-network guest RPM (`SYPHER_GUEST_NETWORK_RPM`), and auth IP (`SYPHER_AUTH_IP_RPM`); streaming request-body byte caps (`413`), schema validation, security headers, and secret redaction across errors.

## Guest Abuse Protection Limitations & Trade-Offs

While these controls close trivial guest-minting, refresh-TTL escalation, `clientInstallId` spoofing, client-header spoofing, and un-reserved concurrent stream-flood bypasses without storing raw IPs or invasive device identifiers, the following trade-offs and architectural boundaries remain:

1. **Reservation Size vs. Near-Exhaustion UX & Single-Stream Tail**: Reserving `estimatedInputTokens + 2048` (`SYPHER_GUEST_RESERVATION_OUTPUT_TOKENS`) prevents 10+ parallel streams from slipping past a daily budget simultaneously while allowing ~24 short-prompt turns under the `50,000`-token default guest quota. Raising the reservation toward full `max_tokens` (`4096`) tightens worst-case overrun on a single long completion, at the cost of rejecting users who still have `2,000–3,500` daily tokens remaining; lowering it improves near-limit UX while leaving slightly more slack if concurrent long responses all generate `> 2048` tokens before completion reconciliation. Because actual usage can exceed the `2048`-token output reserve on a single long generation (up to provider `max_tokens`), each already-admitted stream can overrun the ceiling by up to `actualTokens - reservedTokens`.
2. **Interrupted Stream Heuristic**: When a client disconnects or an upstream stream drops before emitting provider usage telemetry, fallback token accounting (`estimatedInputTokens + ceil(chars / 3) + 128`) is a conservative approximation rather than exact provider billing (unless the provider already sent `inputTokens` / `totalTokens` earlier in the SSE stream).
3. **Shared NAT / CGNAT / Public Wi-Fi**: Legitimate users sharing one outbound IPv4 NAT or IPv6 `/64` share the aggregate guest issuance (`SYPHER_GUEST_ISSUANCE_*`) and guest network quota (`SYPHER_GUEST_NETWORK_*`) pools. Signing into an account immediately grants an isolated per-user quota (`SYPHER_USER_*`).
4. **Distributed IP Rotation / Botnets**: Because guest access intentionally requires no hardware attestation, Play Integrity, CAPTCHA, or device fingerprinting, clients rotating across many distinct IPv4 addresses or IPv6 `/64` allocations receive separate network buckets per exit network.
5. **Proxy Hop Alignment**: When `SYPHER_TRUST_PROXY=true`, `SYPHER_TRUST_PROXY_HOPS` (default `1`) must match the exact count of trusted reverse proxies appending to `X-Forwarded-For`, and the Node server must not be directly internet-reachable bypassing the proxy.
6. **Per-Minute Burst Scope Across Multi-Instance Replicas**: Persistent hourly/daily issuance, token reservations, and daily usage ledgers (`guest_issuance_ledger`, `quota_reservations`, `daily_usage_ledger`) synchronize atomically across horizontal instances when backed by PostgreSQL, whereas 60-second `SlidingWindowRateLimiter` (`*_RPM`) buckets remain per-process in memory. Adding Redis or a shared store would be needed for strict cluster-wide 1-minute burst counting.

## Local Development

```bash
cd backend
cp .env.example .env
# Add SYPHER_ACCESS_TOKEN_SECRET and at least one upstream API key to .env (or leave empty to test unconfigured behavior)
npm run migrate
npm start
```

Run verification suites (uses Node 22 built-in test runner):

```bash
cd backend
npm test           # SQLite unit, integration, and concurrency tests
npm run security-check
# Bounded real-provider verification (reports BLOCKED per provider if API key/confirmations are missing):
OPENROUTER_API_KEY=... GROQ_API_KEY=... GEMINI_API_KEY=... CLOUDFLARE_ACCOUNT_ID=... CLOUDFLARE_API_TOKEN=... OPENAI_API_KEY=... ANTHROPIC_API_KEY=... npm run test:live
# Live deployed HTTPS gateway E2E verification (exits BLOCKED if SYPHER_CLOUD_URL is unset;
# D-G require pre-provisioned SYPHER_TEST_USER_A_* / SYPHER_TEST_USER_B_* or explicit --allow-ephemeral-register):
SYPHER_CLOUD_URL=https://your-gateway.example.com npm run verify:deployed
# With a live temporary PostgreSQL database & `npm install` (for `pg`):
DATABASE_URL=postgresql://user:pass@127.0.0.1:5432/sypher_test npm run migrate
DATABASE_URL=postgresql://user:pass@127.0.0.1:5432/sypher_test npm run test:postgres
```

## Production Deployment

See [`docs/DEPLOYMENT.md`](../docs/DEPLOYMENT.md) for the complete deployment & verification guide, environment variable matrix, free-tier trade-offs, and external prerequisites checklist.

1. **Database**: Provision a durable PostgreSQL instance (recommended: **Neon** direct non-`-pooler` connection string with `?sslmode=require`) and set `DATABASE_URL` (`SYPHER_PG_SSL_MODE=require`, `npm install --omit=dev`).
2. **Required Secrets**:
   - `NODE_ENV=production`
   - `SYPHER_ACCESS_TOKEN_SECRET`: minimum 32 random characters (`node -e "console.log(require('crypto').randomBytes(48).toString('base64url'))"`).
   - `SYPHER_ABUSE_HMAC_SECRET`: minimum 32 random characters for network HMAC hashing.
   - Upstream keys & free-tier confirmations:
     - Default `SYPHER_BILLING_MODE=FREE_ONLY` enables `OPENROUTER_API_KEY` (`:free` / `openrouter/free` zero-price models), `GROQ_API_KEY` (requires `SYPHER_GROQ_FREE_PLAN_CONFIRMED=true` + `SYPHER_GROQ_FREE_MODELS`), `GEMINI_API_KEY` (requires `SYPHER_GEMINI_BILLING_DISABLED_CONFIRMED=true` + `SYPHER_GEMINI_FREE_MODELS`), and Cloudflare Workers AI (`CLOUDFLARE_ACCOUNT_ID`, `CLOUDFLARE_API_TOKEN`, `SYPHER_CLOUDFLARE_FREE_PLAN_CONFIRMED=true`, `SYPHER_CLOUDFLARE_OVERAGE_PROTECTED=true`, `SYPHER_CLOUDFLARE_FREE_MODELS`; `CLOUDFLARE_AI_GATEWAY_ID` is parsed/reserved and currently unused by direct Workers AI routing), while blocking paid `OPENAI_API_KEY` / `ANTHROPIC_API_KEY` routes unless `SYPHER_BILLING_MODE=ALLOW_PAID` is explicitly set.
   - Optional: `SYPHER_CLOUD_ALLOWED_MODELS` to pin specific model IDs, `SYPHER_FREE_FALLBACK_GROUPS` for cross-source failover chains, and `SYPHER_CORS_ALLOWED_ORIGINS` if browser origins require CORS.
3. **Host Options**:
   - **Render + Neon**: Use `backend/render.yaml` (Blueprint for Render Web Service connecting to external Neon PostgreSQL via `DATABASE_URL` with `SYPHER_PG_SSL_MODE=require` and `SYPHER_BILLING_MODE=FREE_ONLY`).
   - **Container / Fly.io / Cloud Run**: Build and run `backend/Dockerfile` with `PORT=8787`, non-root `node` user, and `SYPHER_TRUST_PROXY=true` behind TLS termination.
4. **Android Runtime & Build Wiring**:
   - Users/operators can configure or change the `https://` gateway URL **at runtime without rebuilding the APK** via **Account / Settings -> Configure URL** (`AccountAccessDialog`), or optionally bake a default via `-PSYPHER_CLOUD_BASE_URL=https://your-gateway.example.com` / `SYPHER_CLOUD_BASE_URL`.
