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

## Phase 2 — `v0.2.0` First End-to-End Provider, Keystore Security & Hardening *(Current Release)*

- [x] **Android Keystore Credential Vault:** `AndroidKeyStore` AES-256-GCM encryption (`AndroidKeystoreCredentialVault`) with randomized IV checks, `connectionId` AAD binding, `CharArray`/`ByteArray` zeroisation, and fail-closed invalidation/corruption handling (device hardware TEE/StrongBox backing depends on device support and is not explicitly attested in `v0.2.0`)
- [x] **OpenAI-Compatible Gateway:** Live REST + SSE streaming transport for `/v1/models` and `/v1/chat/completions` (`Bearer` and custom header auth)
- [x] **Response-Size & SSE Protections:** Hard caps (`GatewayResponseLimits`) across `/models` (`2 MiB`), `/chat/completions` (`1 MiB`), HTTP errors (`64 KiB`), SSE lines (`64 KiB`), SSE events (`256 KiB`), accumulated assistant deltas (`1 MiB`), and total SSE stream bytes (`4 MiB`), with sanitized provider error output
- [x] **Live Connection Probing:** Authenticated `Test Connection` with latency measurement, typed error parsing, and atomic `VERIFIED` / `PROBE_FAILED` status persistence
- [x] **Network & SSRF Hardening:** Exact parity between `network_security_config.xml` and `EndpointValidator` (`localhost`/`127.0.0.1`/`10.0.2.2` loopback HTTP only), pure-Kotlin IPv4/IPv6 parsing, obfuscated IP/metadata/CGNAT rejection, redirect blocking, `ConnectionSpec` isolation, and `SsrfGuardedDns` (`loopbackOnly` + DNS rebinding protection)
- [x] **Request Cancellation & Persistent Turn Lifecycle:** Cooperative coroutine cancellation closing active OkHttp sockets immediately, `NonCancellable` DataStore terminal turn writes, and explicit retry on retryable failed/cancelled turns
- [x] **Persistent Multi-Turn Chat & Live Model Discovery:** JSON-backed DataStore chat history, active verified connection/model selection, and live `Discover` catalogue indexing
- [x] **Automated Verification:** `EndpointValidator`, Keystore crypto/invalidation, bounded `SseStreamParser`, `MockWebServer` gateway + size-limit/redirect/SSRF tests, DataStore persistence, ViewModel, and Robolectric Compose UI smoke tests

---

## Phase 3 — Multi-Provider Ecosystem & Model Discovery *(Planned)*

- [ ] **Non-OpenAI Provider Adapters:** Native gateways for Anthropic, Gemini, and multi-header enterprise gateways
- [ ] **Extended Model Metadata:** Unified context window, modality (vision/audio), and tool-support capability indexing
- [ ] **Model Comparison & Battle Mode:** Side-by-side prompt execution, latency/token metrics, and structured evaluation notes
- [ ] **Custom AI Configurations:** Reusable parameter profiles (temperature, top-p, stop sequences) and portable non-secret config import/export

---

## Phase 4 — Agent Mode, Workflows & Optional On-Device Inference *(Planned)*

- [ ] **Agent Execution Engine:** Multi-step workflow pipelines executing saved `AgentBlueprint` definitions
- [ ] **Tool Calling & Confirmation:** User-approved tool invocations with audit logs
- [ ] **Optional On-Device Inference:** Pluggable `local://` runtime supporting local models with offline execution controls
