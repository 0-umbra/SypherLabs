package labs.sypher.app.data.repository

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import labs.sypher.app.data.gateway.UnlinkedProviderGatewayRegistry
import labs.sypher.app.domain.model.AgentBlueprintDraft
import labs.sypher.app.domain.model.AgentExecutionMode
import labs.sypher.app.domain.model.AgentSaveResult
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.ChatDispatchResult
import labs.sypher.app.domain.model.ChatProviderAvailability
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.CredentialStorageState
import labs.sypher.app.domain.model.DiscoveryCategory
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderKind
import labs.sypher.app.domain.model.ReasoningPreset
import labs.sypher.app.domain.repository.ConnectionMutationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FoundationRepositoriesTest {

    @Test
    fun `connection repository saves validated non-secret drafts and probes honestly`() = runTest {
        val repo = FoundationConnectionRepository(
            store = InMemoryConnectionProfileStore(),
            gatewayRegistry = UnlinkedProviderGatewayRegistry(),
            clock = { 1000L },
        )

        val mutation = repo.saveConnection(
            ProviderConnectionDraft(
                displayName = "Workspace Router",
                kind = ProviderKind.CUSTOM_BASE_URL,
                baseUrl = "https://router.example.com/v1/",
                authScheme = AuthScheme.BEARER_KEYSTORE,
                notes = "Primary staging endpoint",
            ),
        )

        assertTrue(mutation is ConnectionMutationResult.Saved)
        val saved = (mutation as ConnectionMutationResult.Saved).profile
        assertEquals("https://router.example.com/v1", saved.baseUrl)
        assertEquals(ConnectionStatus.DRAFT_UNVERIFIED, saved.status)
        assertEquals(CredentialStorageState.KEYSTORE_PENDING, saved.credentialState)

        val probe = repo.probeConnection(saved.id)
        assertTrue(probe is GatewayProbeResult.GatewayUnavailable)

        repo.deleteConnection(saved.id)
        assertTrue(repo.connections.first().isEmpty())
    }

    @Test
    fun `chat repository reports unavailable provider and never fabricates assistant response`() = runTest {
        val connectionRepo = FoundationConnectionRepository(
            store = InMemoryConnectionProfileStore(),
            gatewayRegistry = UnlinkedProviderGatewayRegistry(),
        )
        val chatRepo = FoundationChatRepository(connectionRepo, clock = { 2000L })

        val availability = chatRepo.availability.first()
        assertTrue(availability is ChatProviderAvailability.Unavailable)

        val blankResult = chatRepo.dispatchPrompt("   ")
        assertTrue(blankResult is ChatDispatchResult.ValidationError)

        val sendResult = chatRepo.dispatchPrompt("Verify architecture boundaries")
        assertTrue(sendResult is ChatDispatchResult.ProviderUnavailable)
        assertEquals(2, chatRepo.messages.first().size)

        chatRepo.clearSession()
        assertTrue(chatRepo.messages.first().isEmpty())
    }

    @Test
    fun `model catalog repository honestly returns unconfigured and empty search states`() = runTest {
        val connectionRepo = FoundationConnectionRepository(
            store = InMemoryConnectionProfileStore(),
            gatewayRegistry = UnlinkedProviderGatewayRegistry(),
        )
        val catalogRepo = EmptyModelCatalogRepository(connectionRepo)

        val initialState = catalogRepo.observeCatalog("", DiscoveryCategory.ALL).first()
        assertTrue(initialState is ModelCatalogState.Unconfigured)

        val unmatchedState = catalogRepo.observeCatalog("nonexistent-model-xyz", DiscoveryCategory.ALL).first()
        assertTrue(unmatchedState is ModelCatalogState.Empty)
    }

    @Test
    fun `agent repository validates, saves, duplicates, and deletes blueprints`() = runTest {
        val agentRepo = FoundationAgentRepository(
            store = InMemoryAgentBlueprintStore(),
            clock = { 3000L },
        )

        val invalid = agentRepo.saveBlueprint(
            AgentBlueprintDraft(
                name = "X",
                roleSummary = "",
                systemDirective = "short",
                executionMode = AgentExecutionMode.SINGLE_TURN,
                reasoningPreset = ReasoningPreset.PRECISE,
            ),
        )
        assertTrue(invalid is AgentSaveResult.ValidationError)

        val savedResult = agentRepo.saveBlueprint(
            AgentBlueprintDraft(
                name = "Architecture Auditor",
                roleSummary = "Reviews gateway separation",
                systemDirective = "Inspect layer boundaries and verify zero plaintext credential handling.",
                executionMode = AgentExecutionMode.WORKFLOW_PIPELINE,
                reasoningPreset = ReasoningPreset.PRECISE,
            ),
        )
        assertTrue(savedResult is AgentSaveResult.Success)
        val id = (savedResult as AgentSaveResult.Success).blueprint.id

        agentRepo.duplicateBlueprint(id)
        assertEquals(2, agentRepo.blueprints.first().size)

        agentRepo.deleteBlueprint(id)
        assertEquals(1, agentRepo.blueprints.first().size)
    }
}
