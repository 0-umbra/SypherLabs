package labs.sypher.app.data.gateway

import kotlinx.coroutines.test.runTest
import labs.sypher.app.domain.gateway.CredentialVaultResult
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.CredentialStorageState
import labs.sypher.app.domain.model.GatewayChatRequest
import labs.sypher.app.domain.model.GatewayChatResponse
import labs.sypher.app.domain.model.GatewayProbeResult
import labs.sypher.app.domain.model.ModelCatalogState
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderKind
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayAndVaultTest {

    @Test
    fun `credential vault zeroes secret buffer and refuses plaintext storage`() = runTest {
        val vault = KeystoreCredentialVaultPlaceholder()
        val secretChars = "test-secret-buffer".toCharArray()

        val result = vault.storeCredential("conn-1", secretChars)

        assertTrue(result is CredentialVaultResult.Unavailable)
        assertTrue(secretChars.all { it == '\u0000' })
        assertFalse(vault.hasCredential("conn-1"))
        assertFalse(vault.posture().isKeystoreEnabled)
    }

    @Test
    fun `unlinked gateway registry marks all adapters non operational and fails closed`() = runTest {
        val registry = UnlinkedProviderGatewayRegistry()
        val descriptors = registry.listDescriptors()

        assertTrue(descriptors.size == ProviderKind.entries.size)
        assertTrue(descriptors.none { it.isOperationalInCurrentVersion })

        val gateway = registry.gatewayFor(ProviderKind.OPENAI_COMPATIBLE)
        val profile = ProviderConnectionProfile(
            id = "p-1",
            displayName = "Test Gateway",
            kind = ProviderKind.OPENAI_COMPATIBLE,
            baseUrl = "https://api.example.com/v1",
            authScheme = AuthScheme.BEARER_KEYSTORE,
            credentialState = CredentialStorageState.KEYSTORE_PENDING,
            status = ConnectionStatus.DRAFT_UNVERIFIED,
            notes = "",
            createdAtEpochMs = 1L,
        )

        val probe = gateway.probeConnection(profile)
        val catalog = gateway.fetchCatalog(profile)
        val chat = gateway.sendCompletion(
            profile = profile,
            request = GatewayChatRequest(requestId = "req-1", prompt = "Hello"),
        )

        assertTrue(probe is GatewayProbeResult.GatewayUnavailable)
        assertTrue(catalog is ModelCatalogState.Unconfigured)
        assertTrue(chat is GatewayChatResponse.Unavailable)
    }
}
