package labs.sypher.app.domain.gateway

import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EndpointValidatorTest {

    @Test
    fun `valid https openai compatible endpoint normalizes trailing slash`() {
        val result = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Primary Gateway",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = "https://api.example.com/v1/",
                authScheme = AuthScheme.BEARER_KEYSTORE,
            ),
        )

        assertTrue(result is EndpointValidationResult.Valid)
        assertEquals(
            "https://api.example.com/v1",
            (result as EndpointValidationResult.Valid).normalizedBaseUrl,
        )
    }

    @Test
    fun `rejects embedded credentials in base url`() {
        val result = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Unsafe Endpoint",
                kind = ProviderKind.CUSTOM_BASE_URL,
                baseUrl = "https://user:secret@api.example.com/v1",
                authScheme = AuthScheme.BEARER_KEYSTORE,
            ),
        )

        assertTrue(result is EndpointValidationResult.Invalid)
        val errors = (result as EndpointValidationResult.Invalid).errors
        assertTrue(errors.any { it.contains("credentials", ignoreCase = true) })
    }

    @Test
    fun `cloud api rejects plaintext http even for local host`() {
        val result = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Cloud Test",
                kind = ProviderKind.CLOUD_API,
                baseUrl = "http://localhost:8080/v1",
                authScheme = AuthScheme.BEARER_KEYSTORE,
            ),
        )

        assertTrue(result is EndpointValidationResult.Invalid)
        val errors = (result as EndpointValidationResult.Invalid).errors
        assertTrue(errors.any { it.contains("https://", ignoreCase = true) })
    }

    @Test
    fun `self hosted allows private LAN http endpoint`() {
        val result = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Lab Server",
                kind = ProviderKind.SELF_HOSTED,
                baseUrl = "http://192.168.1.42:8080/v1",
                authScheme = AuthScheme.NONE_LOCAL,
            ),
        )

        assertTrue(result is EndpointValidationResult.Valid)
    }

    @Test
    fun `self hosted rejects remote plaintext http endpoint`() {
        val result = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Remote Server",
                kind = ProviderKind.SELF_HOSTED,
                baseUrl = "http://203.0.113.10:8080/v1",
                authScheme = AuthScheme.BEARER_KEYSTORE,
            ),
        )

        assertTrue(result is EndpointValidationResult.Invalid)
    }

    @Test
    fun `local inference defaults empty base url to local scheme`() {
        val result = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Device Runtime",
                kind = ProviderKind.LOCAL_INFERENCE,
                baseUrl = "",
                authScheme = AuthScheme.NONE_LOCAL,
            ),
        )

        assertTrue(result is EndpointValidationResult.Valid)
        assertEquals(
            "local://on-device",
            (result as EndpointValidationResult.Valid).normalizedBaseUrl,
        )
    }

    @Test
    fun `rejects short display name and query strings`() {
        val result = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "A",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = "https://api.example.com/v1?key=123",
                authScheme = AuthScheme.BEARER_KEYSTORE,
            ),
        )

        assertTrue(result is EndpointValidationResult.Invalid)
        val errors = (result as EndpointValidationResult.Invalid).errors
        assertEquals(2, errors.size)
    }
}
