# Sypher Labs — Roadmap

Sypher Labs is built incrementally around real, verified capabilities rather than placeholder demos.

---

## Phase 1 — `v0.1.0` Foundation *(Completed)*

- [x] Native Kotlin + Jetpack Compose + Material 3 project (`labs.sypher.app`, SDK 26–35, JDK 17, AGP 8.10.1, Kotlin 2.1.21, Compose BOM 2025.05.00, Gradle 8.11.1)
- [x] Strictly monochrome light and dark design system with responsive phone/landscape navigation
- [x] Six foundational screens: **Dashboard**, **Discover**, **Chat**, **Agents**, **Connections**, **Settings**
- [x] Pure domain `EndpointValidator`, `ProviderGateway` contracts, and `CredentialVault` boundary
- [x] Persisted workspace preferences, endpoint drafts, and agent blueprints
- [x] JVM unit tests and GitHub Actions CI building and uploading the debug APK

---

## Phase 2 — `v0.2.0` OpenAI-Compatible Provider, Keystore Vault & Security Hardening *(Completed)*

- [x] **Android Keystore Credential Vault:** `AndroidKeyStore` AES-256-GCM encryption (`AndroidKeystoreCredentialVault`) with randomized IVs, `connectionId` AAD binding, `CharArray`/`ByteArray` zeroing, and fail-closed invalidation/tampering verification
- [x] **OpenAI-Compatible Gateway:** Live REST + SSE streaming transport for `/v1/models` and `/v1/chat/completions` (`Bearer` and custom header auth)
- [x] **Response-Size & Network Hardening:** Hard caps (`GatewayResponseLimits`), `network_security_config.xml` parity (`localhost`/`127.0.0.1`/`10.0.2.2` loopback HTTP only), pure-Kotlin IPv4/IPv6 validation, redirect blocking, `ConnectionSpec` isolation, and `SsrfGuardedDns` (`loopbackOnly` + DNS rebinding protection)
- [x] **Cancellation & Persistent Multi-Turn Chat:** Cooperative coroutine cancellation closing active sockets immediately, `NonCancellable` DataStore terminal turn writes, live model discovery, and comprehensive unit/Robolectric UI tests

---

## Phase 3 — `v0.3.0` Native Multi-Provider AI Support *(Completed)*

- [x] **Shared Transport & SSE Engine:** `HardenedProviderTransport` (with allowlisted `ApprovedQueryParam` URL validation & bounded paginated fetch), `ProviderErrorSanitizer`, and shared bounded `SseStreamParser.readFrames` reused across all provider gateways
- [x] **Native Anthropic Claude Adapter:** Paginated `/v1/models` discovery, streaming & non-streaming `/v1/messages`, `x-api-key` + `anthropic-version` headers, top-level `system` instructions, alternating multi-turn support, merged `input_tokens`/`output_tokens` usage telemetry
- [x] **Native Google Gemini Adapter:** Paginated `/v1beta/models` discovery (`generateContent` capability filter), streaming `:streamGenerateContent?alt=sse` & `:generateContent`, header-only `x-goog-api-key` auth, `systemInstruction`, `user`/`model` mapping, `thought` filtering, `usageMetadata`, safety handling
- [x] **Monochrome Multi-Provider UI & Tests:** Quick-start templates, smart auth/URL defaults, usage telemetry display, and `MockWebServer` + Robolectric Compose UI suites

---

## Phase 4 — `v0.4.0` Sypher Cloud & Account Persistence *(Completed)*

- [x] **Managed Server-Side Sypher Cloud Gateway (`backend/`):** Node.js 22 ESM HTTP/SSE gateway keeping upstream provider keys strictly server-side, exposing honest `/v1/models` introspection, SSE streaming with upstream abort propagation, sliding-window rate limiting, and atomic daily request/token quotas
- [x] **Guest & Signed-In Authentication:** Minimal-PII username + `scrypt` password registration/login, rate-limited `POST /v1/auth/guest` issuance, short-lived HMAC-SHA256 JWTs, SHA-256 single-use rotating refresh tokens with family replay detection, immediate logout revocation, and Android Keystore session sealing (`CloudSessionVault`)
- [x] **User-Isolated Saved Conversations & Sync:** Cursor-paginated `GET /v1/conversations` & `GET /v1/conversations/:id/messages`, strict `WHERE id = ? AND user_id = ?` isolation, rename/delete, idempotent `POST /v1/conversations/import`, `AccountScopedChatCacheStore` (`account_chat_cache_v4_<userId>`), and safe Guest-to-Account transfer offer
- [x] **Non-Destructive v4 Migration & Coexistence:** `WorkspaceDataMigrator` preserving `v0.1.0`–`v0.3.0` BYOK data alongside unified Cloud + BYOK discovery and chat switching
- [x] **Dual CI Workflows & Automated Verification:** Backend CI (`npm run migrate`, `npm test`, `npm run security-check`, `npm run test:postgres`) and Android CI (`testDebugUnitTest`, `lintDebug`, `assembleDebug`)

---

## Phase 5 — `v0.5.0` Public Deployment Readiness & Real AI Verification *(Code/CI Complete; External Deployment & Provider Keys Required for Live Sign-Off)*

- [x] **Production Gateway Operational Hardening:** Live database `ping()` in `GET /health` & `GET /ready` (`200`/`503`), strict default-deny CORS (`SYPHER_CORS_ALLOWED_ORIGINS`), HSTS/CSP/CORP security headers, configurable PostgreSQL SSL (`SYPHER_PG_SSL_MODE`) + statement timeouts (`SYPHER_DATABASE_STATEMENT_TIMEOUT_MS`), non-root fail-fast container (`backend/Dockerfile`), and hardened `backend/render.yaml`
- [x] **Provider Fidelity & Live Integration Harness:** Filtered chat-only discovery, zero-price `FREE_ONLY` verification, safety-block surfacing, strict non-system message validation, and bounded per-provider integration test runner (`npm run test:live`)
- [x] **Android `v0.5.0` (`versionCode = 5`) Client Resilience:** Non-destructive `WorkspaceDataMigrator`, 65s cold-start tolerant REST timeouts + Gradle URL validation + optional owner-keystore release signing hooks, expanded SSE quota/safety error mappings, `Retry Sypher Cloud` empty-state recovery, guest token quota telemetry, and CI `apksigner` + `aapt2` artifact checks
- [ ] **External Prerequisites Pending Operator Setup:** Provision public HTTPS host + durable PostgreSQL `DATABASE_URL`, supply server-side provider keys to execute unblocked `npm run test:live`, and inject `SYPHER_CLOUD_BASE_URL` + authorized release keystore for public APK release (see [`docs/DEPLOYMENT.md`](DEPLOYMENT.md))

---

## Phase 6 — Agent Execution & Workflows *(Planned)*

- [ ] **Agent Execution Engine:** Multi-step workflow pipelines executing saved `AgentBlueprint` definitions
- [ ] **Tool Calling & Confirmation:** User-approved tool invocations with audit logs

---

## Phase 7 — Free AI Provider Presets, Billing Guard & OAuth Device Flow *(Completed)*

- [x] **Free-Only Billing Policy (`FreeBillingPolicy`):** Strict enforcement across BYOK discovery, probes, and chat dispatch preventing surprise paid usage in `FREE_ONLY` mode
- [x] **Zero-Cost Presets & Pollinations RFC 8628 Device Flow:** Keystore-sealed OAuth PKCE/Device Flow integration and verified free provider presets (`OpenRouter Free`, `Groq`, `Google Gemini Free`, `Ollama Loopback`, `Pollinations BYOP`)

---

## Phase 8 — On-Device Local AI Inference (`LiteRT-LM`) *(Completed)*

- [x] **Real Offline `.litertlm` Execution (`LocalInferenceGateway` + `LiteRtLmLocalInferenceEngine`):** Resident single-model `Engine` (`litertlm-android:0.21.0`) with `Mutex` concurrency serialization, per-turn `Conversation` (`prefillPrefaceOnInit = false`), context-window prompt trimming (`CHAT_ML`/`GEMMA`/`LLAMA3`/`RAW`), `cancelProcess()` + bounded callback drain on cancellation, UTF-8 full-text reconciliation, off-main-thread `onTrimMemory` cleanup, and CPU (YNNPACK/XNNPACK) / GPU (OpenCL with CPU fallback) backend routing
- [x] **Verified Catalog & Custom `.litertlm` Import (`DefaultLocalModelRepository` + `LocalModelDownloader` + `LocalModelIntegrity`):** Commit-pinned `Apache-2.0` `.litertlm` catalog (`Qwen3 0.6B INT4`, `Qwen3 0.6B INT8`, `Qwen 2.5 1.5B Instruct`) with HTTPS-only SSRF-guarded `Range` resumption, `.litertlm` container validation + SHA-256 verification (rejecting `.task`/ZIP and raw `.tflite`), 64-bit ABI & 4 GB-class RAM gating, and Android `OpenDocument` `.litertlm` import with explicit `LocalModelTrustState`
- [x] **End-to-End Integration, Native JVM Smoke Test & UI Controls:** Non-destructive `WorkspaceDataMigrator`, automatic `LOCAL_INFERENCE` connection synchronization, **Connections** download/import/runtime controls, **Discover** `On-Device` filtering, **Settings** accelerator settings, real `liblitertlm_jni.so` JVM smoke suite (`test_lm.litertlm`), and compiled `androidTest` instrumentation smoke suite

---

## Phase 14 — Hardened On-Device Container Validation, Lifecycle Recovery & Attribution *(Completed)*

- [x] **Strict Container & Transport Hardening (`LocalModelIntegrity` + `LocalModelDownloader` + `DefaultLocalModelRepository`):** Full 32-byte `.litertlm` container preamble validation (`"LITERTLM"` magic, `major_version == 1`, `header_end_offset` bounds), streaming preamble fail-fast, strict HTTP 206 `Content-Range` / `Content-Length` checks, periodic free-disk checks, `.bak`-staged atomic promotion, generation-gated cancel/restart protection, startup cleanup of orphaned `custom-*.part`/`*.bak` artifacts, and `corruptedModels` surfacing + one-tap deletion
- [x] **Native Engine Fidelity & Manifest Acceleration (`LiteRtLmLocalInferenceEngine` + `AndroidManifest.xml`):** Real `ModelInfo.from` container type/context/`minRuntimeVersion` inspection, `ThinkingConfig(enableThinking = false)`, `:nocache` low-disk engine cache fallback, bounded decode timeouts, blank-output & reasoning-exhaustion fail-closed guards, OpenCL `<uses-native-library>` manifest declarations (`libvndksupport.so`, `libOpenCL.so`), genuine `ActivityManager`/`StatFs` hardware telemetry, and background startup JNI readiness probe
- [x] **Unified Chat/Connections/Dashboard/Settings Lifecycle & Attributions:** Distinct `ChatUnavailableReason` recovery panels (`LOCAL_DOWNLOADING`, `LOCAL_INIT_FAILED`, `LOCAL_DEVICE_UNAVAILABLE`), inline local engine status bar (`Load Engine` / `Unload` / `Retry Init`) that keeps `ActiveChatSelection.Ready` stable during warmup, corrupted bundle cards, and explicit `Apache-2.0` upstream model/runtime attributions (`litert-community/Qwen3-0.6B`, `litert-community/Qwen2.5-1.5B-Instruct`, `google-ai-edge/LiteRT-LM`)

---

## Phase 15 — Final Android Device Acceptance & Product Readiness *(Ready for Device; Code/CI Complete)*

- [x] **Product Readiness Fixes & Lifecycle Hardening:** Separated `ChatUnavailableReason.LOCAL_CORRUPTED` (`Open Connections` recovery) from `LOCAL_INIT_FAILED` (`Retry Local Engine`), forwarded `SypherApplication.onLowMemory()` to `TRIM_MEMORY_COMPLETE`, added `MainActivity.onResume()` -> `refreshHardwareStatus()` foreground RAM/disk re-sampling, and disabled local import/accelerator chips cleanly on unsupported Go/low-RAM devices while keeping Cloud & BYOK available
- [x] **Post-Merge `develop` CI (`f0754604`):** Android CI (`53287419146`, `suites=22 tests=208 failures=0`, `files=1 tests=3` emulator) and Backend CI (`53287419098`) passed

---

## Phase 16 — Physical Android Device Acceptance Support *(Phone-Only & ADB Support Ready; Physical Device Test Blocked)*

- [x] **Updated Device Acceptance Guide & Phone-Only Procedure ([`docs/MOTO_E13_ACCEPTANCE.md`](MOTO_E13_ACCEPTANCE.md)):** Added a PC-free / ADB-free Moto E13 manual test procedure, on-phone SHA-256 and Package Installer signing-conflict safety rules, phone-only vs. ADB-only matrix, and structured acceptance results template
- [ ] **Physical Moto E13 Hardware Verification:** Execute [`docs/MOTO_E13_ACCEPTANCE.md`](MOTO_E13_ACCEPTANCE.md) on physical Moto E13 hardware (Android 13 Go, `arm64-v8a`) and fill out the results template — remains **`BLOCKED`** pending real-device results

---

## Phase 17 — Separate Model Download Eligibility from Runtime Compatibility *(Code/Tests Complete; Physical Device Test Blocked)*

- [x] **Decoupled Eligibility Architecture (`DeviceHardwareProfile` + `DefaultLocalModelRepository` + `LocalModelDownloader`):** Separated `evaluateDownloadEligibility` / `evaluateImportEligibility` (valid `.litertlm` catalogue entry/extension, HTTPS/loopback guard, SHA-256 format, storage headroom) from `evaluateRuntimeEligibility` (`3584 MB` RAM minimum, 64-bit `arm64-v8a`/`x86_64`, `!isLowRamDevice`, live free RAM, native JNI readiness) without weakening runtime or container/SHA-256 safety gates
- [x] **Honest Multi-Screen Download & Runtime UI (`Connections`, `Dashboard`, `Settings`, `Chat`, `Agents`):** Added pre-download requirement summaries (`size`, `RAM`, `ABI`, `runtime`), non-runnable warnings on incompatible devices, storage-blocked download states, post-download `Downloaded · Cannot Run` status with disabled `Use in Chat` / hidden `Preload`, honest `Dashboard`/`Settings` separation of downloaded vs. runnable bundles, and verified `Agents` blueprint drafting stays isolated from future execution
- [ ] **Physical Moto E13 Hardware Verification:** Remains **`BLOCKED`** pending real-device Moto E13 test execution per [`docs/MOTO_E13_ACCEPTANCE.md`](MOTO_E13_ACCEPTANCE.md)
