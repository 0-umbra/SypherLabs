package labs.sypher.app.data.network

import labs.sypher.app.data.gateway.AndroidKeystoreCredentialVault
import labs.sypher.app.data.gateway.InMemoryEncryptedCredentialStore
import labs.sypher.app.data.gateway.KeyMaterialProvider
import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.CredentialStorageState
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class HardenedProviderTransportSecurityTest {

    private val dummyVault = AndroidKeystoreCredentialVault(
        keyProvider = object : KeyMaterialProvider {
            private val keys = mutableMapOf<String, SecretKey>()
            override fun getOrCreateKey(alias: String): SecretKey =
                keys.getOrPut(alias) { KeyGenerator.getInstance("AES").apply { init(256) }.generateKey() }

            override fun getExistingKey(alias: String): SecretKey? = keys[alias]
            override fun deleteKey(alias: String) {
                keys.remove(alias)
            }
        },
        encryptedStore = InMemoryEncryptedCredentialStore(),
    )

    private val transport = HardenedProviderTransport(credentialVault = dummyVault)

    private fun preparedEndpoint(
        kind: ProviderKind = ProviderKind.ANTHROPIC_CLAUDE,
        baseUrl: String = "https://api.anthropic.com",
        customHeaderName: String? = "x-api-key",
    ): HardenedProviderTransport.EndpointPrep.Ready {
        val profile = ProviderConnectionProfile(
            id = "sec-conn",
            displayName = "Security Test",
            kind = kind,
            baseUrl = baseUrl,
            authScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
            customHeaderName = customHeaderName,
            credentialAlias = "keystore:sec-conn",
            credentialState = CredentialStorageState.KEYSTORE_SEALED,
            status = ConnectionStatus.DRAFT_UNVERIFIED,
            notes = "",
            createdAtEpochMs = 1L,
        )
        return transport.prepareEndpoint(profile) as HardenedProviderTransport.EndpointPrep.Ready
    }

    @Test
    fun `allows approved pagination query parameters and safely encodes special token characters`() {
        val anthropicPrep = preparedEndpoint(ProviderKind.ANTHROPIC_CLAUDE, "https://api.anthropic.com")
        val anthropicAllowed = setOf(
            HardenedProviderTransport.ApprovedQueryParam.ANTHROPIC_AFTER_ID,
            HardenedProviderTransport.ApprovedQueryParam.ANTHROPIC_LIMIT,
        )
        val builtAnthropic = transport.buildApprovedHttpUrl(
            prepared = anthropicPrep,
            baseUrl = "https://api.anthropic.com/v1/models",
            approvedQueryParams = listOf(
                HardenedProviderTransport.ApprovedQueryParam.ANTHROPIC_LIMIT to "50",
                HardenedProviderTransport.ApprovedQueryParam.ANTHROPIC_AFTER_ID to "claude&key=stolen#frag",
            ),
            allowedQueryParams = anthropicAllowed,
        )
        assertTrue(builtAnthropic is HardenedProviderTransport.ApprovedUrlOutcome.Valid)
        val url = (builtAnthropic as HardenedProviderTransport.ApprovedUrlOutcome.Valid).url
        assertEquals(setOf("limit", "after_id"), url.queryParameterNames)
        assertEquals("50", url.queryParameter("limit"))
        assertEquals("claude&key=stolen#frag", url.queryParameter("after_id"))
        assertEquals(null, url.queryParameter("key"))
        assertEquals(null, url.fragment)
    }

    @Test
    fun `blocks unapproved query parameters smuggled query strings duplicate keys and invalid values`() {
        val geminiPrep = preparedEndpoint(
            kind = ProviderKind.GOOGLE_GEMINI,
            baseUrl = "https://generativelanguage.googleapis.com",
            customHeaderName = "x-goog-api-key",
        )
        val geminiCatalogAllowed = setOf(
            HardenedProviderTransport.ApprovedQueryParam.GEMINI_PAGE_TOKEN,
            HardenedProviderTransport.ApprovedQueryParam.GEMINI_PAGE_SIZE,
        )

        // 1. Parameter outside caller allowlist (e.g., GEMINI_ALT or ANTHROPIC_AFTER_ID on Gemini catalog)
        val unapprovedParam = transport.buildApprovedHttpUrl(
            prepared = geminiPrep,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/models",
            approvedQueryParams = listOf(
                HardenedProviderTransport.ApprovedQueryParam.ANTHROPIC_AFTER_ID to "cursor-1",
            ),
            allowedQueryParams = geminiCatalogAllowed,
        )
        assertTrue(unapprovedParam is HardenedProviderTransport.ApprovedUrlOutcome.Blocked)

        // 2. Smuggled ?key= in base URL
        val smuggledBase = transport.buildApprovedHttpUrl(
            prepared = geminiPrep,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/models?key=AIzaLeaked",
            approvedQueryParams = emptyList(),
            allowedQueryParams = geminiCatalogAllowed,
        )
        assertTrue(smuggledBase is HardenedProviderTransport.ApprovedUrlOutcome.Blocked)

        // 3. Mismatched host/scheme/port
        val hostMismatch = transport.buildApprovedHttpUrl(
            prepared = geminiPrep,
            baseUrl = "https://evil.example.com/v1beta/models",
            approvedQueryParams = emptyList(),
            allowedQueryParams = geminiCatalogAllowed,
        )
        assertTrue(hostMismatch is HardenedProviderTransport.ApprovedUrlOutcome.Blocked)

        // 4. Duplicate query parameter key
        val duplicateKey = transport.buildApprovedHttpUrl(
            prepared = geminiPrep,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/models",
            approvedQueryParams = listOf(
                HardenedProviderTransport.ApprovedQueryParam.GEMINI_PAGE_TOKEN to "tok-1",
                HardenedProviderTransport.ApprovedQueryParam.GEMINI_PAGE_TOKEN to "tok-2",
            ),
            allowedQueryParams = geminiCatalogAllowed,
        )
        assertTrue(duplicateKey is HardenedProviderTransport.ApprovedUrlOutcome.Blocked)

        // 5. Invalid pageSize values ("0", "1001", non-numeric)
        for (badSize in listOf("0", "-1", "1001", "10&key=x", "")) {
            val invalidSize = transport.buildApprovedHttpUrl(
                prepared = geminiPrep,
                baseUrl = "https://generativelanguage.googleapis.com/v1beta/models",
                approvedQueryParams = listOf(
                    HardenedProviderTransport.ApprovedQueryParam.GEMINI_PAGE_SIZE to badSize,
                ),
                allowedQueryParams = geminiCatalogAllowed,
            )
            assertTrue("Expected SecurityBlocked for pageSize=$badSize", invalidSize is HardenedProviderTransport.ApprovedUrlOutcome.Blocked)
        }

        // 6. Control characters in cursor token
        val controlCursor = transport.buildApprovedHttpUrl(
            prepared = geminiPrep,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/models",
            approvedQueryParams = listOf(
                HardenedProviderTransport.ApprovedQueryParam.GEMINI_PAGE_TOKEN to "tok\r\nX-Evil: 1",
            ),
            allowedQueryParams = geminiCatalogAllowed,
        )
        assertTrue(controlCursor is HardenedProviderTransport.ApprovedUrlOutcome.Blocked)
    }

    @Test
    fun `blocks non-sse value for gemini alt parameter`() {
        val geminiPrep = preparedEndpoint(
            kind = ProviderKind.GOOGLE_GEMINI,
            baseUrl = "https://generativelanguage.googleapis.com",
            customHeaderName = "x-goog-api-key",
        )
        val blocked = transport.buildApprovedHttpUrl(
            prepared = geminiPrep,
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:streamGenerateContent",
            approvedQueryParams = listOf(
                HardenedProviderTransport.ApprovedQueryParam.GEMINI_ALT to "json",
            ),
            allowedQueryParams = setOf(HardenedProviderTransport.ApprovedQueryParam.GEMINI_ALT),
        )
        assertTrue(blocked is HardenedProviderTransport.ApprovedUrlOutcome.Blocked)
        val failure: GatewayFailure.SecurityBlocked = (blocked as HardenedProviderTransport.ApprovedUrlOutcome.Blocked).failure
        assertTrue(failure.userMessage.contains("alt"))
    }
}
