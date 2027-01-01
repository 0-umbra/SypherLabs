package labs.sypher.app.domain.gateway

import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.CredentialStorageState
import labs.sypher.app.domain.model.FreeProviderPresetId
import labs.sypher.app.domain.model.GatewayFailure
import labs.sypher.app.domain.model.ModelDescriptor
import labs.sypher.app.domain.model.OAuthConnectionMetadata
import labs.sypher.app.domain.model.OAuthExpiryState
import labs.sypher.app.domain.model.ProviderConnectionProfile
import labs.sypher.app.domain.model.ProviderKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FreeBillingPolicyTest {

    private fun profile(
        id: String = "conn-1",
        kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE,
        baseUrl: String = "https://openrouter.ai/api/v1",
        authScheme: AuthScheme = AuthScheme.BEARER_KEYSTORE,
        presetId: String? = FreeProviderPresetId.OPENROUTER_FREE.wireId,
        billingMode: BillingMode = BillingMode.FREE_ONLY,
        oauthMetadata: OAuthConnectionMetadata? = null,
        discoveredModels: List<ModelDescriptor> = emptyList(),
    ) = ProviderConnectionProfile(
        id = id,
        displayName = "Test Provider",
        kind = kind,
        baseUrl = baseUrl,
        authScheme = authScheme,
        credentialState = CredentialStorageState.KEYSTORE_SEALED,
        status = ConnectionStatus.VERIFIED,
        notes = "",
        createdAtEpochMs = 1L,
        presetId = presetId,
        billingMode = billingMode,
        oauthMetadata = oauthMetadata,
        discoveredModels = discoveredModels,
    )

    @Test
    fun `parseStrictZeroPrice accepts decimal zeroes and rejects non-zero negative or empty`() {
        assertTrue(FreeBillingPolicy.parseStrictZeroPrice("0"))
        assertTrue(FreeBillingPolicy.parseStrictZeroPrice("0.0"))
        assertTrue(FreeBillingPolicy.parseStrictZeroPrice("0.0000"))

        assertFalse(FreeBillingPolicy.parseStrictZeroPrice("0.00001"))
        assertFalse(FreeBillingPolicy.parseStrictZeroPrice("-0"))
        assertFalse(FreeBillingPolicy.parseStrictZeroPrice("1e-5"))
        assertFalse(FreeBillingPolicy.parseStrictZeroPrice(""))
        assertFalse(FreeBillingPolicy.parseStrictZeroPrice(null))
    }

    @Test
    fun `openrouter strict free_only requires free id variant all zero pricing and text output`() {
        val openRouter = profile()
        val zeroPricing = mapOf(
            "prompt" to "0",
            "completion" to "0",
            "request" to "0",
            "image" to "0",
        )

        val verifiedFree = FreeBillingPolicy.evaluateOpenAiCompatibleModel(
            profile = openRouter,
            modelId = "meta-llama/llama-3.3-70b-instruct:free",
            pricingFields = zeroPricing,
            outputModalities = listOf("text"),
            paidOnly = null,
            active = true,
        )
        assertTrue(verifiedFree.eligible)
        assertEquals(BillingTier.FREE, verifiedFree.billingTier)
        assertEquals(BillingConfidence.VERIFIED_ZERO_PRICE, verifiedFree.billingConfidence)

        val autoRouter = FreeBillingPolicy.evaluateOpenAiCompatibleModel(
            profile = openRouter,
            modelId = "openrouter/auto",
            pricingFields = zeroPricing,
            outputModalities = listOf("text"),
            paidOnly = null,
            active = true,
        )
        assertFalse(autoRouter.eligible)

        val onlineModifier = FreeBillingPolicy.evaluateOpenAiCompatibleModel(
            profile = openRouter,
            modelId = "meta-llama/llama-3.3-70b-instruct:free:online",
            pricingFields = zeroPricing,
            outputModalities = listOf("text"),
            paidOnly = null,
            active = true,
        )
        assertFalse(onlineModifier.eligible)

        val nonZeroRequestAddon = FreeBillingPolicy.evaluateOpenAiCompatibleModel(
            profile = openRouter,
            modelId = "meta-llama/llama-3.3-70b-instruct:free",
            pricingFields = mapOf("prompt" to "0", "completion" to "0", "request" to "0.001"),
            outputModalities = listOf("text"),
            paidOnly = null,
            active = true,
        )
        assertFalse(nonZeroRequestAddon.eligible)
        assertEquals(BillingTier.PAID, nonZeroRequestAddon.billingTier)

        val imageOnly = FreeBillingPolicy.evaluateOpenAiCompatibleModel(
            profile = openRouter,
            modelId = "vendor/image-model:free",
            pricingFields = zeroPricing,
            outputModalities = listOf("image"),
            paidOnly = null,
            active = true,
        )
        assertFalse(imageOnly.eligible)

        val allowPaidOpenRouter = openRouter.copy(billingMode = BillingMode.ALLOW_PAID)
        val paidInAllowMode = FreeBillingPolicy.evaluateOpenAiCompatibleModel(
            profile = allowPaidOpenRouter,
            modelId = "anthropic/claude-sonnet-4",
            pricingFields = mapOf("prompt" to "0.000003", "completion" to "0.000015"),
            outputModalities = listOf("text"),
            paidOnly = null,
            active = true,
        )
        assertTrue(paidInAllowMode.eligible)
        assertEquals(BillingTier.PAID, paidInAllowMode.billingTier)
    }

    @Test
    fun `pollinations is strictly excluded from free_only and admits paid_only metadata only under allow_paid`() {
        val strictPoll = profile(
            baseUrl = "https://gen.pollinations.ai/v1",
            authScheme = AuthScheme.OAUTH_PKCE_KEYSTORE,
            presetId = FreeProviderPresetId.POLLINATIONS_BYOP.wireId,
            billingMode = BillingMode.FREE_ONLY,
        )

        val blockedZeroPricing = FreeBillingPolicy.evaluateOpenAiCompatibleModel(
            profile = strictPoll,
            modelId = "openai",
            pricingFields = mapOf("prompt" to "0", "completion" to "0"),
            outputModalities = null,
            paidOnly = false,
            active = true,
        )
        assertFalse(blockedZeroPricing.eligible)
        assertEquals("POLLINATIONS_EXCLUDED_FROM_FREE_ONLY", blockedZeroPricing.reasonCode)
        assertFalse(blockedZeroPricing.billingTier == BillingTier.FREE)

        val blockedPaidOnly = FreeBillingPolicy.evaluateOpenAiCompatibleModel(
            profile = strictPoll,
            modelId = "claude-large",
            pricingFields = null,
            outputModalities = null,
            paidOnly = true,
            active = true,
        )
        assertFalse(blockedPaidOnly.eligible)

        val allowPaidPoll = strictPoll.copy(billingMode = BillingMode.ALLOW_PAID)
        val allowByopFalse = FreeBillingPolicy.evaluateOpenAiCompatibleModel(
            profile = allowPaidPoll,
            modelId = "openai",
            pricingFields = mapOf("prompt" to "0.000001", "completion" to "0.000002"),
            outputModalities = null,
            paidOnly = false,
            active = true,
        )
        assertTrue(allowByopFalse.eligible)
        assertEquals(BillingTier.UNKNOWN, allowByopFalse.billingTier)
        assertEquals(BillingConfidence.USER_AUTHORIZED_BYOP, allowByopFalse.billingConfidence)

        val allowPaidTrue = FreeBillingPolicy.evaluateOpenAiCompatibleModel(
            profile = allowPaidPoll,
            modelId = "claude-large",
            pricingFields = null,
            outputModalities = null,
            paidOnly = true,
            active = true,
        )
        assertTrue(allowPaidTrue.eligible)
        assertEquals(BillingTier.PAID, allowPaidTrue.billingTier)
    }

    @Test
    fun `groq and gemini exclude non-chat and paid-only models with operator asserted free`() {
        val groq = profile(
            baseUrl = "https://api.groq.com/openai/v1",
            presetId = FreeProviderPresetId.GROQ_FREE.wireId,
        )
        assertTrue(
            FreeBillingPolicy.evaluateOpenAiCompatibleModel(
                groq,
                "llama-3.3-70b-versatile",
                null,
                null,
                null,
                true,
            ).let { it.eligible && it.billingConfidence == BillingConfidence.OPERATOR_ASSERTED_FREE },
        )
        assertFalse(
            FreeBillingPolicy.evaluateOpenAiCompatibleModel(
                groq,
                "whisper-large-v3",
                null,
                null,
                null,
                true,
            ).eligible,
        )

        val gemini = profile(
            kind = ProviderKind.GOOGLE_GEMINI,
            baseUrl = "https://generativelanguage.googleapis.com",
            authScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
            presetId = FreeProviderPresetId.GEMINI_FREE.wireId,
        )
        assertTrue(
            FreeBillingPolicy.evaluateGeminiModel(gemini, "gemini-2.5-flash")
                .let { it.eligible && it.billingConfidence == BillingConfidence.OPERATOR_ASSERTED_FREE },
        )
        assertFalse(FreeBillingPolicy.evaluateGeminiModel(gemini, "imagen-3.0-generate-002").eligible)
        assertFalse(FreeBillingPolicy.evaluateGeminiModel(gemini, "text-embedding-004").eligible)
    }

    @Test
    fun `assertDispatchEligible blocks expired or unknown oauth expiry and free_only violations`() {
        val allowPaidOAuth = profile(
            baseUrl = "https://gen.pollinations.ai/v1",
            authScheme = AuthScheme.OAUTH_PKCE_KEYSTORE,
            presetId = FreeProviderPresetId.POLLINATIONS_BYOP.wireId,
            billingMode = BillingMode.ALLOW_PAID,
            oauthMetadata = OAuthConnectionMetadata(
                providerId = "pollinations",
                issuedAtEpochMs = 1_000L,
                expiresAtEpochMs = 2_000L,
                supportsRefresh = false,
                expiryState = OAuthExpiryState.KNOWN,
            ),
            discoveredModels = listOf(
                ModelDescriptor(id = "openai", displayName = "openai", sourceConnectionId = "conn-1"),
            ),
        )
        val authErr = FreeBillingPolicy.assertDispatchEligible(allowPaidOAuth, "openai", nowEpochMs = 2_500L)
        assertTrue(authErr is GatewayFailure.Authentication)
        assertNull(FreeBillingPolicy.assertDispatchEligible(allowPaidOAuth, "openai", nowEpochMs = 1_500L))

        // Unknown / missing expiry fails closed even under ALLOW_PAID
        val unknownExpiry = allowPaidOAuth.copy(
            oauthMetadata = OAuthConnectionMetadata(
                providerId = "pollinations",
                issuedAtEpochMs = 1_000L,
                expiresAtEpochMs = null,
                supportsRefresh = false,
                expiryState = OAuthExpiryState.UNKNOWN,
            ),
        )
        assertTrue(FreeBillingPolicy.assertDispatchEligible(unknownExpiry, "openai", nowEpochMs = 1_500L) is GatewayFailure.Authentication)

        // Pollinations under FREE_ONLY is always blocked pre-dispatch (and pre-probe)
        val freeOnlyPoll = allowPaidOAuth.copy(billingMode = BillingMode.FREE_ONLY)
        val pollBlocked = FreeBillingPolicy.assertDispatchEligible(freeOnlyPoll, "openai", nowEpochMs = 1_500L)
        assertTrue(pollBlocked is GatewayFailure.Http)
        assertEquals(403, (pollBlocked as GatewayFailure.Http).httpStatus)
        assertTrue(FreeBillingPolicy.assertProbeAllowed(freeOnlyPoll, nowEpochMs = 1_500L) is GatewayFailure.Http)

        // Empty discoveredModels or UNKNOWN billingTier on FREE_ONLY fails closed
        val openRouterEmpty = profile(discoveredModels = emptyList())
        assertEquals(
            403,
            (FreeBillingPolicy.assertDispatchEligible(openRouterEmpty, "meta-llama/llama-3.3-70b-instruct:free", 1_500L) as GatewayFailure.Http).httpStatus,
        )
        val openRouterUnknownTier = profile(
            discoveredModels = listOf(
                ModelDescriptor(
                    id = "meta-llama/llama-3.3-70b-instruct:free",
                    displayName = "Llama Free",
                    sourceConnectionId = "conn-1",
                    billingTier = BillingTier.UNKNOWN,
                    billingConfidence = BillingConfidence.UNKNOWN,
                ),
            ),
        )
        assertEquals(
            403,
            (FreeBillingPolicy.assertDispatchEligible(openRouterUnknownTier, "meta-llama/llama-3.3-70b-instruct:free", 1_500L) as GatewayFailure.Http).httpStatus,
        )

        val openRouterVerified = profile(
            discoveredModels = listOf(
                ModelDescriptor(
                    id = "meta-llama/llama-3.3-70b-instruct:free",
                    displayName = "Llama Free",
                    sourceConnectionId = "conn-1",
                    billingTier = BillingTier.FREE,
                    billingConfidence = BillingConfidence.VERIFIED_ZERO_PRICE,
                ),
            ),
        )
        assertNull(
            FreeBillingPolicy.assertDispatchEligible(openRouterVerified, "meta-llama/llama-3.3-70b-instruct:free", 1_500L),
        )
        val blockedPaidModel = FreeBillingPolicy.assertDispatchEligible(openRouterVerified, "openai/gpt-4o", nowEpochMs = 1_500L)
        assertNotNull(blockedPaidModel)
        assertTrue(blockedPaidModel is GatewayFailure.Http)
        assertEquals(403, (blockedPaidModel as GatewayFailure.Http).httpStatus)
    }
}
