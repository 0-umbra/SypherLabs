# Sypher Cloud Gateway (`backend/`)

Self-contained Node.js 22+ managed AI gateway, session authentication service, quota enforcer, and user-isolated conversation persistence API for **Sypher Labs v0.4.0**.

## What It Implements

- **Server-Side Managed AI Gateway** (`src/upstream/providerCatalog.mjs`, `src/upstream/providerRouter.mjs`):
  - Holds `ANTHROPIC_API_KEY`, `GEMINI_API_KEY`, and `OPENAI_API_KEY` strictly server-side (`process.env`).
  - Probes only configured upstream providers (`/v1/models`, `/v1beta/models`, `/models`) and optionally filters by `SYPHER_CLOUD_ALLOWED_MODELS`.
  - If no upstream provider keys are configured, `/v1/models` honestly returns `models: []` with `status: "no_upstream_providers_configured"` rather than fabricating models.
  - Streams unified SSE frames (`start`, `delta`, `usage`, `done`, `error`) over `POST /v1/chat/stream` and propagates client disconnect cancellation immediately to the upstream HTTP request via `AbortController`.
- **Authentication & Sessions** (`src/routes/auth.mjs`, `src/crypto/`):
  - `POST /v1/auth/guest`: issues a session-backed short-lived guest JWT (`15m` default) + opaque refresh token (`7d` default), rate-limited by IP and client install ID. Guest sessions can discover models and chat within guest quotas, and are rejected (`403`) on all saved-chat endpoints.
  - `POST /v1/auth/register` & `POST /v1/auth/login`: `scrypt` (`N=16384, r=8, p=1`) per-user 16-byte salted password hashing + constant-time verification; collects only username + password (minimal PII).
  - `POST /v1/auth/refresh`: single-use refresh token rotation storing only SHA-256 hashes in the database, with automatic session-family revocation on token replay.
  - `POST /v1/auth/logout`: revokes the entire session family immediately, invalidating both refresh tokens and any remaining access token lifetime.
- **Persistent User-Isolated Conversations** (`src/routes/conversations.mjs`, `src/db/`):
  - Cursor-paginated `GET /v1/conversations` and `GET /v1/conversations/:id/messages`.
  - Strict `WHERE id = ? AND user_id = ?` authorization using the verified JWT `sub` claim.
  - Idempotent `POST /v1/conversations/import` (`import_batch_id` + `client_message_id` uniqueness) for safe guest-to-account conversation transfer without duplicate messages.
  - Versioned SQL migrations supporting both PostgreSQL (`DATABASE_URL` with optional `pg` dependency) and built-in SQLite (`SQLITE_PATH`, default `./data/sypher-cloud.sqlite`).
- **Rate Limits, Quotas & Abuse Protection** (`src/security/`):
  - Sliding-window RPM rate limits per authenticated subject and auth IP.
  - Atomic daily request and token quotas (`daily_usage_ledger`).
  - Streaming request-body byte caps (`413`), schema validation, security headers, and secret redaction across errors.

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
