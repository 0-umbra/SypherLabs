package labs.sypher.app.domain.gateway

import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.EndpointClassification
import labs.sypher.app.domain.model.OAuthConnectionMetadata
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
    fun `non loopback private lan http is rejected with clear cleartext policy explanation`() {
        val withAuth = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "LAN With Auth",
                kind = ProviderKind.SELF_HOSTED,
                baseUrl = "http://192.168.1.42:8080/v1",
                authScheme = AuthScheme.BEARER_KEYSTORE,
            ),
        )
        assertTrue(withAuth is EndpointValidationResult.Invalid)
        assertTrue(
            (withAuth as EndpointValidationResult.Invalid).errors.any {
                it.contains("127.0.0.1", ignoreCase = true) && it.contains("https://", ignoreCase = true)
            },
        )

        val withoutAuth = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Lab Server",
                kind = ProviderKind.SELF_HOSTED,
                baseUrl = "http://192.168.1.42:8080/v1",
                authScheme = AuthScheme.NONE_LOCAL,
            ),
        )
        assertTrue(withoutAuth is EndpointValidationResult.Invalid)
        assertTrue(
            (withoutAuth as EndpointValidationResult.Invalid).errors.any {
                it.contains("network security policy", ignoreCase = true)
            },
        )
    }

    @Test
    fun `self hosted https private lan validates cleanly with private lan classification`() {
        val result = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "LAN TLS Server",
                kind = ProviderKind.SELF_HOSTED,
                baseUrl = "https://192.168.1.42:8443/v1",
                authScheme = AuthScheme.BEARER_KEYSTORE,
            ),
        )

        assertTrue(result is EndpointValidationResult.Valid)
        val valid = result as EndpointValidationResult.Valid
        assertEquals(EndpointClassification.HTTPS_LOCAL_OR_LAN, valid.classification)
        assertFalse(valid.classification.isLoopback)
        assertTrue(valid.classification.isPrivateOrLocal)
        assertFalse(valid.classification.isCleartextHttp)
    }

    @Test
    fun `https loopback endpoints classify as HTTPS_LOOPBACK with loopbackOnly protection`() {
        for (host in listOf("localhost", "127.0.0.1", "10.0.2.2", "[::1]")) {
            val result = EndpointValidator.validate(
                ProviderConnectionDraft(
                    displayName = "HTTPS Loopback",
                    kind = ProviderKind.SELF_HOSTED,
                    baseUrl = "https://$host:8443/v1",
                    authScheme = AuthScheme.BEARER_KEYSTORE,
                ),
            )
            assertTrue("Expected https://$host to validate", result is EndpointValidationResult.Valid)
            val valid = result as EndpointValidationResult.Valid
            assertEquals(EndpointClassification.HTTPS_LOOPBACK, valid.classification)
            assertTrue(valid.classification.isLoopback)
            assertTrue(valid.classification.isPrivateOrLocal)
            assertFalse(valid.classification.isCleartextHttp)
            assertTrue(valid.warnings.isEmpty())
        }
    }

    @Test
    fun `loopback http is allowed only for android cleartext permitted hosts`() {
        for (host in listOf("localhost", "127.0.0.1", "10.0.2.2")) {
            val result = EndpointValidator.validate(
                ProviderConnectionDraft(
                    displayName = "Loopback Tunnel",
                    kind = ProviderKind.SELF_HOSTED,
                    baseUrl = "http://$host:11434/v1",
                    authScheme = AuthScheme.BEARER_KEYSTORE,
                ),
            )
            assertTrue("Expected $host HTTP to be permitted", result is EndpointValidationResult.Valid)
            val valid = result as EndpointValidationResult.Valid
            assertEquals(EndpointClassification.HTTP_LOOPBACK, valid.classification)
            assertTrue(valid.warnings.any { it.contains("HTTP", ignoreCase = true) })
        }

        val ipv6LoopbackHttp = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "IPv6 Loopback HTTP",
                kind = ProviderKind.SELF_HOSTED,
                baseUrl = "http://[::1]:11434/v1",
                authScheme = AuthScheme.NONE_LOCAL,
            ),
        )
        assertTrue(ipv6LoopbackHttp is EndpointValidationResult.Invalid)

        val altLoopbackHttp = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Alt Loopback HTTP",
                kind = ProviderKind.SELF_HOSTED,
                baseUrl = "http://127.0.0.2:11434/v1",
                authScheme = AuthScheme.NONE_LOCAL,
            ),
        )
        assertTrue(altLoopbackHttp is EndpointValidationResult.Invalid)
    }

    @Test
    fun `ipv6 loopback and expanded loopback are recognized as loopback`() {
        assertTrue(EndpointValidator.isLoopbackHost("[::1]"))
        assertTrue(EndpointValidator.isLoopbackHost("0:0:0:0:0:0:0:1"))
        assertTrue(EndpointValidator.isLoopbackHost("10.0.2.2"))
        assertFalse(EndpointValidator.isLoopbackHost("192.168.1.10"))
    }

    @Test
    fun `blocks link local metadata multicast cgnat http and unspecified hosts`() {
        val blockedUrls = listOf(
            "http://169.254.169.254/latest",
            "https://169.254.169.254/latest",
            "http://0.0.0.0:8080/v1",
            "https://[::]/v1",
            "https://[fe80::1]/v1",
            "https://[ff02::1]/v1",
            "https://224.0.0.1/v1",
            "http://100.64.0.1/v1",
            "https://[::ffff:169.254.169.254]/v1",
            "https://[64:ff9b::127.0.0.1]/v1",
            "https://[fec0::1]/v1",
            "https://metadata.google.internal/computeMetadata/v1",
            "https://metadata.goog/computeMetadata/v1",
        )
        for (url in blockedUrls) {
            val res = EndpointValidator.validate(
                ProviderConnectionDraft(
                    displayName = "Blocked Target",
                    kind = ProviderKind.SELF_HOSTED,
                    baseUrl = url,
                    authScheme = AuthScheme.NONE_LOCAL,
                ),
            )
            assertTrue("Expected $url to be rejected", res is EndpointValidationResult.Invalid)
        }
    }

    @Test
    fun `allows public domains beginning with ff without false ipv6 multicast match`() {
        val result = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "FF Domain",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = "https://ffserver.example.com/v1",
                authScheme = AuthScheme.BEARER_KEYSTORE,
            ),
        )
        assertTrue(result is EndpointValidationResult.Valid)
        assertEquals(
            EndpointClassification.HTTPS_REMOTE,
            (result as EndpointValidationResult.Valid).classification,
        )
    }

    @Test
    fun `rejects obfuscated ip encodings zone ids trailing dots backslashes and path traversal`() {
        val maliciousUrls = listOf(
            "https://0x7f000001/v1",
            "https://2130706433/v1",
            "https://0177.0.0.1/v1",
            "https://[fe80::1%25eth0]/v1",
            "https://api.example.com./v1",
            "https://api.example.com/v1/../admin",
            "https://api.example.com/v1\\..\\admin",
            "https://api.example.com/v1#frag",
        )
        for (url in maliciousUrls) {
            val res = EndpointValidator.validate(
                ProviderConnectionDraft(
                    displayName = "Obfuscated Host",
                    kind = ProviderKind.CUSTOM_BASE_URL,
                    baseUrl = url,
                    authScheme = AuthScheme.BEARER_KEYSTORE,
                ),
            )
            assertTrue("Expected $url to be rejected", res is EndpointValidationResult.Invalid)
        }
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
        assertTrue(EndpointValidator.isLocalOrPrivateHost("fc00::1"))
        assertTrue(EndpointValidator.isLocalOrPrivateHost("fd12:3456:789a::1"))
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
    fun `resolved address guard blocks private loopback for remote hosts loopbackOnly violations and metadata always`() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val emulatorHost = InetAddress.getByName("10.0.2.2")
        val privateLan = InetAddress.getByName("192.168.1.15")
        val metadata = InetAddress.getByName("169.254.169.254")
        val cgnat = InetAddress.getByName("100.64.1.1")
        val publicIp = InetAddress.getByName("93.184.216.34")
        val ipv4MappedMetadata = InetAddress.getByAddress(
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, -1, 169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()),
        )

        assertTrue(EndpointValidator.isDisallowedResolvedAddress(loopback, allowPrivateOrLocal = false))
        assertTrue(EndpointValidator.isDisallowedResolvedAddress(privateLan, allowPrivateOrLocal = false))
        assertTrue(EndpointValidator.isDisallowedResolvedAddress(metadata, allowPrivateOrLocal = false))
        assertTrue(EndpointValidator.isDisallowedResolvedAddress(metadata, allowPrivateOrLocal = true))
        assertTrue(EndpointValidator.isDisallowedResolvedAddress(cgnat, allowPrivateOrLocal = false))
        assertFalse(EndpointValidator.isDisallowedResolvedAddress(cgnat, allowPrivateOrLocal = true))
        assertTrue(EndpointValidator.isDisallowedResolvedAddress(ipv4MappedMetadata, allowPrivateOrLocal = true))

        assertFalse(EndpointValidator.isDisallowedResolvedAddress(loopback, allowPrivateOrLocal = true))
        assertFalse(EndpointValidator.isDisallowedResolvedAddress(privateLan, allowPrivateOrLocal = true))
        assertFalse(EndpointValidator.isDisallowedResolvedAddress(publicIp, allowPrivateOrLocal = false))

        // loopbackOnly mode blocks private LAN & public IPs even if DNS returns them for localhost/127.0.0.1
        val ipv6Loopback = InetAddress.getByName("::1")
        assertFalse(
            EndpointValidator.isDisallowedResolvedAddress(
                address = loopback,
                allowPrivateOrLocal = true,
                loopbackOnly = true,
                expectedHost = "localhost",
            ),
        )
        assertFalse(
            EndpointValidator.isDisallowedResolvedAddress(
                address = ipv6Loopback,
                allowPrivateOrLocal = true,
                loopbackOnly = true,
                expectedHost = "localhost",
            ),
        )
        assertTrue(
            EndpointValidator.isDisallowedResolvedAddress(
                address = privateLan,
                allowPrivateOrLocal = true,
                loopbackOnly = true,
                expectedHost = "localhost",
            ),
        )
        assertTrue(
            EndpointValidator.isDisallowedResolvedAddress(
                address = publicIp,
                allowPrivateOrLocal = true,
                loopbackOnly = true,
                expectedHost = "localhost",
            ),
        )
        assertFalse(
            EndpointValidator.isDisallowedResolvedAddress(
                address = loopback,
                allowPrivateOrLocal = true,
                loopbackOnly = true,
                expectedHost = "127.0.0.1",
            ),
        )
        assertTrue(
            EndpointValidator.isDisallowedResolvedAddress(
                address = privateLan,
                allowPrivateOrLocal = true,
                loopbackOnly = true,
                expectedHost = "127.0.0.1",
            ),
        )
        assertFalse(
            EndpointValidator.isDisallowedResolvedAddress(
                address = emulatorHost,
                allowPrivateOrLocal = true,
                loopbackOnly = true,
                expectedHost = "10.0.2.2",
            ),
        )
        assertTrue(
            EndpointValidator.isDisallowedResolvedAddress(
                address = loopback,
                allowPrivateOrLocal = true,
                loopbackOnly = true,
                expectedHost = "10.0.2.2",
            ),
        )
        assertTrue(
            EndpointValidator.isDisallowedResolvedAddress(
                address = privateLan,
                allowPrivateOrLocal = true,
                loopbackOnly = true,
                expectedHost = "10.0.2.2",
            ),
        )

        // NAT64: allow DNS64 global IPv4 synthesis while always blocking NAT64 private/loopback/metadata
        val nat64Public = InetAddress.getByAddress(
            byteArrayOf(0x00, 0x64, 0xFF.toByte(), 0x9B.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 93, 184.toByte(), 216.toByte(), 34),
        )
        val nat64Loopback = InetAddress.getByAddress(
            byteArrayOf(0x00, 0x64, 0xFF.toByte(), 0x9B.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 127, 0, 0, 1),
        )
        assertFalse(EndpointValidator.isDisallowedResolvedAddress(nat64Public, allowPrivateOrLocal = false))
        assertTrue(EndpointValidator.isDisallowedResolvedAddress(nat64Loopback, allowPrivateOrLocal = false))
        assertTrue(EndpointValidator.isDisallowedResolvedAddress(nat64Loopback, allowPrivateOrLocal = true))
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

    @Test
    fun `anthropic claude and google gemini require credentials enforce https remote and safe model segments`() {
        val claudeValid = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Anthropic Claude",
                kind = ProviderKind.ANTHROPIC_CLAUDE,
                baseUrl = "https://api.anthropic.com/",
                authScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
                customHeaderName = "x-api-key",
            ),
        )
        assertTrue(claudeValid is EndpointValidationResult.Valid)
        assertEquals("https://api.anthropic.com", (claudeValid as EndpointValidationResult.Valid).normalizedBaseUrl)

        val geminiValid = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Google Gemini",
                kind = ProviderKind.GOOGLE_GEMINI,
                baseUrl = "https://generativelanguage.googleapis.com/",
                authScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
                customHeaderName = "x-goog-api-key",
            ),
        )
        assertTrue(geminiValid is EndpointValidationResult.Valid)
        assertEquals("https://generativelanguage.googleapis.com", (geminiValid as EndpointValidationResult.Valid).normalizedBaseUrl)

        for (kind in listOf(ProviderKind.ANTHROPIC_CLAUDE, ProviderKind.GOOGLE_GEMINI)) {
            val noCred = EndpointValidator.validate(
                ProviderConnectionDraft(
                    displayName = kind.displayName,
                    kind = kind,
                    baseUrl = kind.defaultEndpointExample,
                    authScheme = AuthScheme.NONE_LOCAL,
                ),
            )
            assertTrue("Expected NONE_LOCAL rejected for $kind", noCred is EndpointValidationResult.Invalid)

            val remoteHttp = EndpointValidator.validate(
                ProviderConnectionDraft(
                    displayName = kind.displayName,
                    kind = kind,
                    baseUrl = "http://api.example.com",
                    authScheme = AuthScheme.BEARER_KEYSTORE,
                ),
            )
            assertTrue("Expected remote http rejected for $kind", remoteHttp is EndpointValidationResult.Invalid)
        }

        assertTrue(EndpointValidator.isSafeModelPathSegment("gemini-2.5-flash"))
        assertTrue(EndpointValidator.isSafeModelPathSegment("claude-sonnet-4-20250514"))
        assertFalse(EndpointValidator.isSafeModelPathSegment("../admin"))
        assertFalse(EndpointValidator.isSafeModelPathSegment("gemini?key=abc"))
        assertFalse(EndpointValidator.isSafeModelPathSegment("gemini#frag"))
        assertFalse(EndpointValidator.isSafeModelPathSegment("gemini/sub"))
    }

    @Test
    fun `enforces oauth and free_only billing policy restrictions`() {
        val validOAuth = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Pollinations BYOP",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = "https://gen.pollinations.ai/v1",
                authScheme = AuthScheme.OAUTH_PKCE_KEYSTORE,
                billingMode = BillingMode.ALLOW_PAID,
                oauthMetadata = OAuthConnectionMetadata(
                    providerId = "pollinations",
                    clientId = "pk_client_123",
                ),
            ),
        )
        assertTrue(validOAuth is EndpointValidationResult.Valid)

        val freeOnlyPollinations = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Pollinations Free Blocked",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = "https://gen.pollinations.ai/v1",
                authScheme = AuthScheme.OAUTH_PKCE_KEYSTORE,
                billingMode = BillingMode.FREE_ONLY,
                oauthMetadata = OAuthConnectionMetadata(
                    providerId = "pollinations",
                    clientId = "pk_client_123",
                ),
            ),
        )
        assertTrue(freeOnlyPollinations is EndpointValidationResult.Invalid)

        val badClientId = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Pollinations Bad Client",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = "https://gen.pollinations.ai/v1",
                authScheme = AuthScheme.OAUTH_PKCE_KEYSTORE,
                oauthMetadata = OAuthConnectionMetadata(
                    providerId = "pollinations",
                    clientId = "arbitrary-client",
                ),
            ),
        )
        assertTrue(badClientId is EndpointValidationResult.Invalid)

        val oauthAnthropic = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Claude",
                kind = ProviderKind.ANTHROPIC_CLAUDE,
                baseUrl = "https://api.anthropic.com",
                authScheme = AuthScheme.OAUTH_PKCE_KEYSTORE,
            ),
        )
        assertTrue(oauthAnthropic is EndpointValidationResult.Invalid)

        val freeOnlyClaude = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "Claude Free Blocked",
                kind = ProviderKind.ANTHROPIC_CLAUDE,
                baseUrl = "https://api.anthropic.com",
                authScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
                customHeaderName = "x-api-key",
                billingMode = BillingMode.FREE_ONLY,
            ),
        )
        assertTrue(freeOnlyClaude is EndpointValidationResult.Invalid)

        val freeOnlyOpenAi = EndpointValidator.validate(
            ProviderConnectionDraft(
                displayName = "OpenAI Official Blocked",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = "https://api.openai.com/v1",
                authScheme = AuthScheme.BEARER_KEYSTORE,
                billingMode = BillingMode.FREE_ONLY,
            ),
        )
        assertTrue(freeOnlyOpenAi is EndpointValidationResult.Invalid)
    }
}
