# Sypher Labs — Architecture (`v0.1.0`)

## Design Goals

Sypher Labs separates presentation, navigation, domain contracts, and data persistence so that Phase 2+ provider integrations can plug in cleanly without rewriting UI screens or leaking transport details into Jetpack Compose.

---

## Package Structure (`labs.sypher.app`)

```text
labs.sypher.app
├── SypherApplication.kt          # Application entry point holding AppContainer
├── MainActivity.kt               # Edge-to-edge host + live theme/system-bar binding
├── di/
│   └── AppContainer.kt           # Manual dependency graph & ViewModel factory helpers
├── domain/
│   ├── model/                    # Pure immutable models (ProviderKind, ChatMessage, AgentBlueprint, UserPreferences)
│   ├── gateway/                  # ProviderGateway, ProviderGatewayRegistry, CredentialVault, EndpointValidator
│   └── repository/               # Repository interfaces for Preferences, Connections, Catalog, Chat, Agents
├── data/
│   ├── gateway/                  # UnlinkedProviderGatewayRegistry & KeystoreCredentialVaultPlaceholder
│   ├── preferences/              # DataStorePreferencesRepository
│   └── repository/               # FoundationConnectionRepository, EmptyModelCatalogRepository,
│                                 # FoundationChatRepository, FoundationAgentRepository
└── ui/
    ├── theme/                    # Strictly monochrome color tokens, typography, density spacing
    ├── state/                    # AsyncState wrapper (Loading / Ready / Error)
    ├── components/               # SypherMark, SypherCard, StatusPill, NoticeBanner, EmptyStatePanel
    ├── navigation/               # Typed destinations, responsive NavigationBar/NavigationRail, NavHost
    └── screens/                  # dashboard, discover, chat, agents, connections, settings (+ ViewModels)
```

---

## Layer Boundaries

### 1. Domain Layer (`domain/`)
- **Zero Android UI imports.** Pure Kotlin, `java.net.URI`, and `kotlinx.coroutines.flow`.
- **`EndpointValidator`**: Enforces URL syntax, blocks embedded `user:password@` credentials, mandates `https://` for cloud and remote endpoints, permits `http://` only on explicit loopback/private LAN hosts for self-hosted deployments, and supports `local://` descriptors for planned on-device runtimes.
- **`ProviderGateway` & `ProviderGatewayRegistry`**: Defines transport-agnostic boundaries for connection probing, model catalogue introspection, and completion execution across five provider categories:
  1. `OPENAI_COMPATIBLE`
  2. `CUSTOM_BASE_URL`
  3. `CLOUD_API`
  4. `SELF_HOSTED`
  5. `LOCAL_INFERENCE`
- **`CredentialVault`**: Explicitly accepts `CharArray` secrets so future Keystore-backed sealing can wipe sensitive memory buffers immediately.

### 2. Data Layer (`data/`)
- **`UnlinkedProviderGatewayRegistry`**: Exposes architectural descriptors for all five gateway categories with `isOperationalInCurrentVersion = false` and fails closed on probe, catalog, and completion calls.
- **`KeystoreCredentialVaultPlaceholder`**: Refuses plaintext persistence, zeroes any passed `CharArray`, and reports accurate Keystore readiness posture.
- **`DataStorePreferencesRepository` / `DataStoreConnectionProfileStore` / `DataStoreAgentBlueprintStore`**: Persist strictly non-secret workspace preferences, endpoint metadata drafts, and agent blueprints via Jetpack DataStore Preferences.
- Backup rules (`xml/backup_rules.xml`, `xml/data_extraction_rules.xml`, `android:allowBackup="false"`) prevent cloud extraction of workspace stores.

### 3. Presentation & Navigation Layer (`ui/`)
- **Monochrome Design System**: Strictly neutral grayscale (`R == G == B`) tokens across both Light and Dark themes (`SypherTheme`).
- **Responsive Navigation**:
  - Compact phones (`< 600.dp`): `SypherTopBar` + 5-item `NavigationBar` (`Dashboard`, `Discover`, `Chat`, `Agents`, `Connections`), with `Settings` accessible from the top bar.
  - Wide / landscape layouts (`>= 600.dp`): `NavigationRail` presenting all 6 destinations with cutout-safe insets.
- **Insets & IME**: `enableEdgeToEdge` updates status/navigation bar contrast dynamically with the selected `ThemeMode`. `Scaffold` + `consumeWindowInsets` + `imePadding()` keep the chat composer cleanly positioned above the soft keyboard.

---

## Phase 2 Gateway Integration Path

The next phase introduces the first end-to-end live provider without altering UI contracts:

1. **Android Keystore Vault**: Replace `KeystoreCredentialVaultPlaceholder` with AES-256-GCM encryption backed by `AndroidKeyStore`, storing only wrapped ciphertext + IV locally.
2. **HTTP / SSE Transport Adapter**: Implement a real `OpenAiCompatibleGateway` using structured coroutine `Flow` streaming, explicit `Job` cancellation, timeouts, and typed HTTP/network error mapping.
3. **Network Security & Permissions**: Add `INTERNET` permission in `AndroidManifest.xml` alongside a scoped `network_security_config.xml` permitting optional cleartext only for explicitly configured local LAN/loopback hosts.
4. **Live Model Discovery & Chat Dispatch**: Wire `/v1/models` responses into `ModelCatalogRepository` and streaming deltas into `ChatRepository`.
