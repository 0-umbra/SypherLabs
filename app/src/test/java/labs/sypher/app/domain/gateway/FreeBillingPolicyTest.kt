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
    fun `pollinations blocks paid_only true and missing paid_only in free_only while honoring byop false`() {
        val poll = profile(
            baseUrl = "https://gen.pollinations.ai/v1",
            authScheme = AuthScheme.OAUTH_PKCE_KEYSTORE,
            presetId = FreeProviderPresetId.POLLINATIONS_BYOP.wireId,
        )

        val eligibleByop = FreeBillingPolicy.evaluateOpenAiCompatibleModel(
            profile = poll,
            modelId = "openai",
            pricingFields = mapOf("prompt" to "0.000001", "completion" to "0.000002"),
            outputModalities = null,
            paidOnly = false,
            active = true,
        )
        assertTrue(eligibleByop.eligible)
        assertEquals(BillingConfidence.USER_AUTHORIZED_BYOP, eligibleByop.billingConfidence)

        val paidOnlyTrue = FreeBillingPolicy.evaluateOpenAiCompatibleModel(
            profile = poll,
            modelId = "claude-large",
            pricingFields = null,
            outputModalities = null,
            paidOnly = true,
            active = true,
        )
        assertFalse(paidOnlyTrue.eligible)

        val paidOnlyMissing = FreeBillingPolicy.evaluateOpenAiCompatibleModel(
            profile = poll,
            modelId = "mystery",
            pricingFields = null,
            outputModalities = null,
            paidOnly = null,
            active = true,
        )
        assertFalse(paidOnlyMissing.eligible)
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
    fun `assertDispatchEligible blocks expired oauth credentials and free_only violations`() {
        val expiredOAuth = profile(
            baseUrl = "https://gen.pollinations.ai/v1",
            authScheme = AuthScheme.OAUTH_PKCE_KEYSTORE,
            presetId = FreeProviderPresetId.POLLINATIONS_BYOP.wireId,
            oauthMetadata = OAuthConnectionMetadata(
                providerId = "pollinations",
                issuedAtEpochMs = 1_000L,
                expiresAtEpochMs = 2_000L,
                supportsRefresh = false,
            ),
        )
        val authErr = FreeBillingPolicy.assertDispatchEligible(expiredOAuth, "openai", nowEpochMs = 2_500L)
        assertTrue(authErr is GatewayFailure.Authentication)
        assertNull(FreeBillingPolicy.assertDispatchEligible(expiredOAuth.copy(
            discoveredModels = listOf(
                ModelDescriptor(id = "openai", displayName = "openai", sourceConnectionId = "conn-1"),
            ),
        ), "openai", nowEpochMs = 1_500L))

        val openRouter = profile()
        val blockedPaidModel = FreeBillingPolicy.assertDispatchEligible(openRouter, "openai/gpt-4o", nowEpochMs = 1_500L)
        assertNotNull(blockedPaidModel)
        assertTrue(blockedPaidModel is GatewayFailure.Http)
        assertEquals(403, (blockedPaidModel as GatewayFailure.Http).httpStatus)
    }
}
