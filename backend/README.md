# Sypher Cloud Gateway (`backend/`)

Self-contained Node.js 22+ managed AI gateway, session authentication service, quota enforcer, and user-isolated conversation persistence API for **Sypher Labs v0.4.0**.

## What It Implements

- **Server-Side Managed AI Gateway** (`src/upstream/providerCatalog.mjs`, `src/upstream/providerRouter.mjs`):
  - Holds `ANTHROPIC_API_KEY`, `GEMINI_API_KEY`, and `OPENAI_API_KEY` strictly server-side (`process.env`).
  - Probes only configured upstream providers (`/v1/models`, `/v1beta/models`, `/models`) and optionally filters by `SYPHER_CLOUD_ALLOWED_MODELS`.
  - If no upstream provider keys are configured, `/v1/models` honestly returns `models: []` with `status: "no_upstream_providers_configured"` rather than fabricating models.
  - Streams unified SSE frames (`start`, `delta`, `usage`, `done`, `error`) over `POST /v1/chat/stream` and propagates client disconnect cancellation immediately to the upstream HTTP request via `AbortController`.
- **Authentication & Sessions** (`src/routes/auth.mjs`, `src/crypto/`):
  - `POST /v1/auth/guest`: issues a session-backed short-lived guest JWT (`15m` default) + opaque refresh token (`7d` default). Guest sessions can discover models and chat within guest quotas, and are rejected (`403`) on all saved-chat endpoints.
  - `POST /v1/auth/register` & `POST /v1/auth/login`: `scrypt` (`N=16384, r=8, p=1`) per-user 16-byte salted password hashing + constant-time verification; collects only username + password (minimal PII).
  - `POST /v1/auth/refresh`: atomic single-use refresh token rotation storing only SHA-256 hashes in the database, assigning expiry from the stored session's `subject_type` (`guestRefreshTtlSeconds` vs `userRefreshTtlSeconds`) and keeping `auth_sessions.expires_at` and `guest_sessions.expires_at` synchronized, with automatic session-family revocation on token replay.
  - `POST /v1/auth/logout`: revokes the entire session family and linked `guest_sessions` row immediately, invalidating both refresh tokens and any remaining access token lifetime.
- **Persistent User-Isolated Conversations** (`src/routes/conversations.mjs`, `src/db/`):
  - Cursor-paginated `GET /v1/conversations` and `GET /v1/conversations/:id/messages`.
  - Strict `WHERE id = ? AND user_id = ?` authorization using the verified JWT `sub` claim.
  - Idempotent `POST /v1/conversations/import` (`import_batch_id` + `client_message_id` uniqueness) for safe guest-to-account conversation transfer without duplicate messages.
  - Versioned SQL migrations (`001_initial_*`, `002_guest_abuse_controls_*`) supporting both PostgreSQL (`DATABASE_URL` with optional `pg` dependency) and built-in SQLite (`SQLITE_PATH`, default `./data/sypher-cloud.sqlite`).
- **Rate Limits, Quotas & Guest Abuse Protection** (`src/security/`, `src/db/`):
  - **Privacy-preserving server-side network signal**: `getClientIp()` resolves peer IP using right-indexed `SYPHER_TRUST_PROXY` / `SYPHER_TRUST_PROXY_HOPS` validation (`net.isIP`, preventing forged left-hand `X-Forwarded-For` prefixes) and normalizes IPv4-mapped IPv6 and ephemeral IPv6 addresses to `/64` prefixes. It is hashed with a keyed HMAC-SHA256 (`SYPHER_ABUSE_HMAC_SECRET` or a subkey derived from `SYPHER_ACCESS_TOKEN_SECRET`); raw IPs are never written to the database. `clientInstallId` is treated purely as unverified optional metadata and never relied on for device identity or quota enforcement.
  - **Persistent atomic guest session issuance limits** (`guest_issuance_ledger`): atomically caps hourly (`SYPHER_GUEST_ISSUANCE_HOURLY_LIMIT`, default `5`) and daily (`SYPHER_GUEST_ISSUANCE_DAILY_LIMIT`, default `10`) guest session creation per network signal inside SQLite (`BEGIN IMMEDIATE`) and PostgreSQL (`SELECT ... FOR UPDATE`) transactions so concurrent requests and restarts cannot bypass caps.
  - **Dual-key atomic guest chat/token quotas** (`daily_usage_ledger`): enforces both per-guest-session limits (`SYPHER_GUEST_DAILY_REQUESTS`, `SYPHER_GUEST_DAILY_TOKENS`) and aggregate per-network-signal guest limits (`SYPHER_GUEST_NETWORK_DAILY_REQUESTS`, `SYPHER_GUEST_NETWORK_DAILY_TOKENS`) in a single ordered transaction so minting new guest tokens cannot multiply guest allowance, while signed-in user accounts retain independent quotas.
  - **Burst limits & input hardening**: in-memory sliding-window RPM rate limits per subject (`chat_rpm:*`), per-network guest RPM (`SYPHER_GUEST_NETWORK_RPM`), and auth IP (`SYPHER_AUTH_IP_RPM`); streaming request-body byte caps (`413`), schema validation, security headers, and secret redaction across errors.

## Guest Abuse Protection Limitations & Deployment Notes

While these controls close trivial guest-minting, refresh-TTL escalation, `clientInstallId` spoofing, and client-header spoofing bypasses without storing raw IPs or invasive device identifiers, the following architectural boundaries remain:

1. **Shared NAT / CGNAT / Public Wi-Fi**: Legitimate users sharing one outbound IPv4 NAT or IPv6 `/64` share the aggregate guest issuance (`SYPHER_GUEST_ISSUANCE_*`) and guest network quota (`SYPHER_GUEST_NETWORK_*`) pools. Signing into an account immediately grants an isolated per-user quota (`SYPHER_USER_*`).
2. **Distributed IP Rotation / Botnets**: Because guest access intentionally requires no hardware attestation, Play Integrity, CAPTCHA, or device fingerprinting, clients rotating across many distinct IPv4 addresses or IPv6 `/64` allocations receive separate network buckets per exit network.
3. **Proxy Hop Alignment**: When `SYPHER_TRUST_PROXY=true`, `SYPHER_TRUST_PROXY_HOPS` (default `1`) must match the exact count of trusted reverse proxies appending to `X-Forwarded-For`, and the Node server must not be directly internet-reachable bypassing the proxy.
4. **Per-Minute Burst Scope Across Multi-Instance Replicas**: Persistent hourly/daily issuance and daily request/token ledgers (`guest_issuance_ledger`, `daily_usage_ledger`) synchronize atomically across horizontal instances when backed by PostgreSQL, whereas 60-second `SlidingWindowRateLimiter` (`*_RPM`) buckets remain per-process in memory. Adding Redis or a shared store would be needed for strict cluster-wide 1-minute burst counting.
5. **Concurrent Stream Token Overrun**: Request counts are reserved atomically before upstream streaming begins, while `totalTokens` is added upon stream completion. Concurrent streams started just below the daily token ceiling can finish slightly over the token threshold (bounded by remaining request slots and provider `max_tokens`).

## Local Development

```bash
cd backend
cp .env.example .env
# Add SYPHER_ACCESS_TOKEN_SECRET and at least one upstream API key to .env (or leave empty to test unconfigured behavior)
npm run migrate
npm start
```

Run the full backend verification suite (uses Node 22 built-in test runner + local mock upstream):

```bash
cd backend
npm test
```

## Production Deployment

1. **Database**: Provision a managed PostgreSQL instance (e.g., Neon, Supabase Postgres, or Render Postgres) and set `DATABASE_URL` (install `pg` with `npm install --omit=dev`). For single-node hosting, mount persistent disk storage and set `SQLITE_PATH`.
2. **Required Secrets**:
   - `NODE_ENV=production`
   - `SYPHER_ACCESS_TOKEN_SECRET`: minimum 32 random characters (`node -e "console.log(require('crypto').randomBytes(48).toString('base64url'))"`).
   - Upstream keys for the providers you want enabled: `ANTHROPIC_API_KEY`, `GEMINI_API_KEY`, and/or `OPENAI_API_KEY`.
   - Optional: `SYPHER_CLOUD_ALLOWED_MODELS` to pin specific model IDs.
3. **Host Options**:
   - **Render**: Use `backend/render.yaml` (Blueprint for Web Service + Free PostgreSQL).
   - **Container / Fly.io / Cloud Run**: Build and run `backend/Dockerfile` with `PORT=8787` and `SYPHER_TRUST_PROXY=true` behind TLS termination.
4. **Android Build Wiring**:
   - Point the Android build to your HTTPS gateway via Gradle property `-PSYPHER_CLOUD_BASE_URL=https://your-gateway.example.com` or environment variable `SYPHER_CLOUD_BASE_URL` (leave empty if unconfigured; developers can also set a self-hosted endpoint in Settings).
