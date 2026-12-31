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

## Phase 3 — `v0.3.0` Native Multi-Provider AI Support *(Current Release)*

- [x] **Shared Transport & SSE Engine:** `HardenedProviderTransport` (with allowlisted `ApprovedQueryParam` URL validation & bounded paginated fetch), `ProviderErrorSanitizer`, and shared bounded `SseStreamParser.readFrames` reused across all provider gateways
- [x] **Native Anthropic Claude Adapter:** Paginated `/v1/models` discovery (`has_more`, `last_id`, `after_id`, `limit`, deduplication, page/byte caps), streaming & non-streaming `/v1/messages`, `x-api-key` + `anthropic-version` headers, top-level `system` instructions, alternating multi-turn support, merged `input_tokens`/`output_tokens` usage telemetry, sanitized errors, cancellation, and full security protections
- [x] **Native Google Gemini Adapter:** Paginated `/v1beta/models` discovery (`nextPageToken`, `pageToken`, `pageSize`, strict `generateContent` capability filter rejecting missing/empty metadata, `models/` normalization, deduplication, page/byte caps), streaming `:streamGenerateContent?alt=sse` & `:generateContent`, header-only `x-goog-api-key` auth (never URL `?key=`), `systemInstruction`, `user`/`model` mapping, `thought` part filtering, `usageMetadata`, safety `blockReason` handling, model-ID path-injection protection, cancellation, and full security protections
- [x] **OpenAI Compatibility & Telemetry Preservation:** Backward-compatible DataStore persistence, optional `usage` telemetry across OpenAI/Claude/Gemini, and preserved OpenAI-compatible Connections/Discover/Chat behavior
- [x] **Monochrome Multi-Provider UI & Tests:** Provider quick-start templates (`Anthropic Claude`, `Google Gemini`), smart auth/URL defaults in Connection Editor, subtle monochrome usage telemetry in Chat, and `MockWebServer` unit + multi-provider integration + Robolectric UI tests

---

## Phase 4 — Agent Mode, Workflows & Optional On-Device Inference *(Planned)*

- [ ] **Agent Execution Engine:** Multi-step workflow pipelines executing saved `AgentBlueprint` definitions
- [ ] **Tool Calling & Confirmation:** User-approved tool invocations with audit logs
- [ ] **Optional On-Device Inference:** Pluggable `local://` runtime supporting local models with offline execution controls
