package labs.sypher.app.domain.gateway

import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.EndpointClassification
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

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
        val valid = result as EndpointValidationResult.Valid
        assertEquals("https://api.example.com/v1", valid.normalizedBaseUrl)
        assertEquals(EndpointClassification.HTTPS_REMOTE, valid.classification)
        assertTrue(valid.warnings.isEmpty())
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
    fun `cloud api rejects plaintext http even for localhost`() {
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
    fun `non loopback private lan http blocks sending authentication credentials`() {
        val result = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "LAN With Auth",
                kind = ProviderKind.SELF_HOSTED,
                baseUrl = "http://192.168.1.42:8080/v1",
                authScheme = AuthScheme.BEARER_KEYSTORE,
            ),
        )

        assertTrue(result is EndpointValidationResult.Invalid)
        val errors = (result as EndpointValidationResult.Invalid).errors
        assertTrue(errors.any { it.contains("non-loopback", ignoreCase = true) })
    }

    @Test
    fun `non loopback private lan http without credentials validates with clear http warning`() {
        val result = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Lab Server",
                kind = ProviderKind.SELF_HOSTED,
                baseUrl = "http://192.168.1.42:8080/v1",
                authScheme = AuthScheme.NONE_LOCAL,
            ),
        )

        assertTrue(result is EndpointValidationResult.Valid)
        val valid = result as EndpointValidationResult.Valid
        assertEquals(EndpointClassification.HTTP_PRIVATE_LAN, valid.classification)
        assertTrue(valid.warnings.isNotEmpty())
    }

    @Test
    fun `loopback http is allowed with credentials and emits http warning`() {
        val result = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Loopback Tunnel",
                kind = ProviderKind.SELF_HOSTED,
                baseUrl = "http://127.0.0.1:11434/v1",
                authScheme = AuthScheme.BEARER_KEYSTORE,
            ),
        )

        assertTrue(result is EndpointValidationResult.Valid)
        val valid = result as EndpointValidationResult.Valid
        assertEquals(EndpointClassification.HTTP_LOOPBACK, valid.classification)
        assertTrue(valid.warnings.any { it.contains("HTTP", ignoreCase = true) })
    }

    @Test
    fun `ipv6 loopback and expanded loopback are recognized as loopback`() {
        assertTrue(EndpointValidator.isLoopbackHost("[::1]"))
        assertTrue(EndpointValidator.isLoopbackHost("0:0:0:0:0:0:0:1"))
        assertTrue(EndpointValidator.isLoopbackHost("10.0.2.2"))
        assertFalse(EndpointValidator.isLoopbackHost("192.168.1.10"))
    }

    @Test
    fun `blocks link local metadata and unspecified hosts`() {
        val metadata = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Metadata Probe",
                kind = ProviderKind.SELF_HOSTED,
                baseUrl = "http://169.254.169.254/latest",
                authScheme = AuthScheme.NONE_LOCAL,
            ),
        )
        val unspecified = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Zero Host",
                kind = ProviderKind.SELF_HOSTED,
                baseUrl = "http://0.0.0.0:8080/v1",
                authScheme = AuthScheme.NONE_LOCAL,
            ),
        )

        assertTrue(metadata is EndpointValidationResult.Invalid)
        assertTrue(unspecified is EndpointValidationResult.Invalid)
    }

    @Test
    fun `self hosted rejects remote plaintext http endpoint`() {
        val result = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Remote Server",
                kind = ProviderKind.SELF_HOSTED,
                baseUrl = "http://203.0.113.10:8080/v1",
                authScheme = AuthScheme.NONE_LOCAL,
            ),
        )

        assertTrue(result is EndpointValidationResult.Invalid)
    }

    @Test
    fun `private ipv4 range boundaries are enforced accurately`() {
        assertTrue(EndpointValidator.isLocalOrPrivateHost("172.16.0.1"))
        assertTrue(EndpointValidator.isLocalOrPrivateHost("172.31.255.254"))
        assertFalse(EndpointValidator.isLocalOrPrivateHost("172.15.0.1"))
        assertFalse(EndpointValidator.isLocalOrPrivateHost("172.32.0.1"))
        assertTrue(EndpointValidator.isLocalOrPrivateHost("ollama.local"))
    }

    @Test
    fun `custom header validation enforces safe header names and ignores for bearer`() {
        val missingHeader = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Custom Header Missing",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = "https://api.example.com/v1",
                authScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
                customHeaderName = "   ",
            ),
        )
        assertTrue(missingHeader is EndpointValidationResult.Invalid)

        val reservedHeader = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Reserved Header",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = "https://api.example.com/v1",
                authScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
                customHeaderName = "Host",
            ),
        )
        assertTrue(reservedHeader is EndpointValidationResult.Invalid)

        val validCustom = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Valid Header",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = "https://api.example.com/v1",
                authScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
                customHeaderName = " x-api-key ",
            ),
        )
        assertTrue(validCustom is EndpointValidationResult.Valid)
        assertEquals("x-api-key", (validCustom as EndpointValidationResult.Valid).normalizedCustomHeaderName)

        val bearer = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Bearer",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = "https://api.example.com/v1",
                authScheme = AuthScheme.BEARER_KEYSTORE,
                customHeaderName = "x-ignored",
            ),
        )
        assertTrue(bearer is EndpointValidationResult.Valid)
        assertNull((bearer as EndpointValidationResult.Valid).normalizedCustomHeaderName)
    }

    @Test
    fun `resolved address guard blocks private loopback for remote hosts and metadata always`() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val privateLan = InetAddress.getByName("192.168.1.15")
        val metadata = InetAddress.getByName("169.254.169.254")
        val publicIp = InetAddress.getByName("93.184.216.34")

        assertTrue(EndpointValidator.isDisallowedResolvedAddress(loopback, allowPrivateOrLocal = false))
        assertTrue(EndpointValidator.isDisallowedResolvedAddress(privateLan, allowPrivateOrLocal = false))
        assertTrue(EndpointValidator.isDisallowedResolvedAddress(metadata, allowPrivateOrLocal = false))
        assertTrue(EndpointValidator.isDisallowedResolvedAddress(metadata, allowPrivateOrLocal = true))

        assertFalse(EndpointValidator.isDisallowedResolvedAddress(loopback, allowPrivateOrLocal = true))
        assertFalse(EndpointValidator.isDisallowedResolvedAddress(privateLan, allowPrivateOrLocal = true))
        assertFalse(EndpointValidator.isDisallowedResolvedAddress(publicIp, allowPrivateOrLocal = false))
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
