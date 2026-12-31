# Sypher Labs — Roadmap

Sypher Labs is built incrementally around real, verified capabilities rather than placeholder demos.

---

## Phase 1 — `v0.1.0` Foundation *(Current Release)*

- [x] Native Kotlin + Jetpack Compose + Material 3 project (`labs.sypher.app`, SDK 26–35, JDK 17, AGP 8.10.1, Kotlin 2.1.21, Compose BOM 2025.05.00, Gradle 8.11.1)
- [x] Strictly monochrome light and dark design system with responsive phone/landscape navigation
- [x] Six foundational screens: **Dashboard**, **Discover**, **Chat**, **Agents**, **Connections**, **Settings**
- [x] Pure domain `EndpointValidator`, `ProviderGateway` contracts, and `CredentialVault` boundary
- [x] Persisted workspace preferences, non-secret endpoint drafts, and agent blueprints
- [x] JVM unit tests and GitHub Actions CI building and uploading the debug APK

---

## Phase 2 — First End-to-End Provider & Keystore Security *(Next)*

- [ ] **Android Keystore Credential Vault:** Hardware-backed AES-GCM sealing for user-supplied API keys with zero plaintext storage
- [ ] **OpenAI-Compatible Gateway:** Live REST + SSE streaming transport for `/v1/models` and `/v1/chat/completions`
- [ ] **Live Connection Probing:** Real endpoint verification, latency measurement, and actionable HTTP/TLS diagnostics
- [ ] **Request Cancellation & Error Recovery:** Structured coroutine cancellation mid-stream and retry handling
- [ ] **Persistent Chat Sessions:** Local encrypted/structured conversation history per workspace session

---

## Phase 3 — Multi-Provider Ecosystem & Model Discovery

- [ ] **100+ Model Catalogue Sync:** Unified discovery, capability tagging (context length, vision, tool support), and filtering across connected cloud and custom endpoints
- [ ] **Custom & Self-Hosted Gateways:** Custom header mapping, enterprise proxies, and local LAN server auto-discovery
- [ ] **Model Comparison & Battle Mode:** Side-by-side prompt execution, latency/token metrics, and structured evaluation notes
- [ ] **Custom AI Configurations:** Reusable parameter profiles (system prompts, temperature, top-p, stop sequences) and portable import/export

---

## Phase 4 — Agent Mode, Workflows & Optional On-Device Inference

- [ ] **Agent Execution Engine:** Multi-step workflow pipelines executing saved `AgentBlueprint` definitions
- [ ] **Tool Calling & Confirmation:** User-approved tool invocations with audit logs
- [ ] **Optional On-Device Inference:** Pluggable local runtime module supporting imported GGUF/local models with offline execution controls
