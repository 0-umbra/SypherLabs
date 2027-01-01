package labs.sypher.app.domain.gateway

import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.AvailabilityState
import labs.sypher.app.domain.model.BillingConfidence
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.BillingTier
import labs.sypher.app.domain.model.ConnectionStatus
import labs.sypher.app.domain.model.CredentialStorageState
import labs.sypher.app.domain.model.DiscoveryCategory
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

        // Legacy CONSERVATIVE_FALLBACK resolves to UNKNOWN and fails closed
        val legacyConservative = allowPaidOAuth.copy(
            oauthMetadata = OAuthConnectionMetadata(
                providerId = "pollinations",
                issuedAtEpochMs = 1_000L,
                expiresAtEpochMs = 99_000L,
                supportsRefresh = false,
                expiryState = OAuthExpiryState.CONSERVATIVE_FALLBACK,
            ),
        )
        assertTrue(legacyConservative.isAuthExpired(nowEpochMs = 1_500L))
        assertTrue(FreeBillingPolicy.assertDispatchEligible(legacyConservative, "openai", nowEpochMs = 1_500L) is GatewayFailure.Authentication)
    }

    @Test
    fun `unknown remote providers with null sourceId fail closed on probe and dispatch in free_only`() {
        val unknownRemoteHosts = listOf(
            profile(
                id = "unknown-compat",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = "https://api.together.xyz/v1",
                presetId = null,
                billingMode = BillingMode.FREE_ONLY,
            ),
            profile(
                id = "unknown-custom",
                kind = ProviderKind.CUSTOM_BASE_URL,
                baseUrl = "https://gateway.unverified.example/v1",
                presetId = null,
                billingMode = BillingMode.FREE_ONLY,
            ),
            profile(
                id = "unknown-cloud",
                kind = ProviderKind.CLOUD_API,
                baseUrl = "https://inference.paid-vendor.example/v1",
                presetId = null,
                billingMode = BillingMode.FREE_ONLY,
            ),
            profile(
                id = "unknown-gemini-proxy",
                kind = ProviderKind.GOOGLE_GEMINI,
                baseUrl = "https://gemini-proxy.example.com",
                authScheme = AuthScheme.CUSTOM_HEADER_KEYSTORE,
                presetId = null,
                billingMode = BillingMode.FREE_ONLY,
            ),
            profile(
                id = "self-hosted-disguised-remote",
                kind = ProviderKind.SELF_HOSTED,
                baseUrl = "https://api.together.xyz/v1",
                presetId = null,
                billingMode = BillingMode.FREE_ONLY,
            ),
            profile(
                id = "preset-host-mismatch",
                kind = ProviderKind.OPENAI_COMPATIBLE,
                baseUrl = "https://evil-paid-proxy.example.com/v1",
                presetId = FreeProviderPresetId.OPENROUTER_FREE.wireId,
                billingMode = BillingMode.FREE_ONLY,
            ),
        )

        unknownRemoteHosts.forEach { unknown ->
            assertNull("Expected null sourceId for ${unknown.id}", FreeBillingPolicy.resolveSourceId(unknown))
            assertEquals(
                "Expected UNKNOWN_REMOTE_PROVIDER for ${unknown.id}",
                BillingProviderClassification.UNKNOWN_REMOTE_PROVIDER,
                FreeBillingPolicy.classifyProvider(unknown),
            )

            // Probe path must reject fail-closed in FREE_ONLY
            val probeErr = FreeBillingPolicy.assertProbeAllowed(unknown, nowEpochMs = 1_500L)
            assertTrue("Expected Http failure on probe for ${unknown.id}", probeErr is GatewayFailure.Http)
            assertEquals(403, (probeErr as GatewayFailure.Http).httpStatus)
            assertEquals("BILLING_MODE_FREE_ONLY_BLOCKED", probeErr.providerCode)

            // Model evaluation must reject even if upstream returns $0.00 pricing / paid_only=false
            val modelEval = FreeBillingPolicy.evaluateOpenAiCompatibleModel(
                profile = unknown,
                modelId = "llama-3.3-70b",
                pricingFields = mapOf("prompt" to "0", "completion" to "0"),
                outputModalities = listOf("text"),
                paidOnly = false,
                active = true,
            )
            assertFalse("Expected ineligible model in FREE_ONLY for ${unknown.id}", modelEval.eligible)
            assertFalse(modelEval.billingTier == BillingTier.FREE)

            // Dispatch path must reject fail-closed even if discoveredModels claims VERIFIED_ZERO_PRICE
            val withSpoofedModel = unknown.copy(
                discoveredModels = listOf(
                    ModelDescriptor(
                        id = "llama-3.3-70b",
                        displayName = "Llama",
                        sourceConnectionId = unknown.id,
                        billingTier = BillingTier.FREE,
                        billingConfidence = BillingConfidence.VERIFIED_ZERO_PRICE,
                    ),
                ),
            )
            val dispatchErr = FreeBillingPolicy.assertDispatchEligible(
                profile = withSpoofedModel,
                modelId = "llama-3.3-70b",
                nowEpochMs = 1_500L,
            )
            assertTrue("Expected Http failure on dispatch for ${unknown.id}", dispatchErr is GatewayFailure.Http)
            assertEquals(403, (dispatchErr as GatewayFailure.Http).httpStatus)
            assertEquals("BILLING_MODE_FREE_ONLY_BLOCKED", dispatchErr.providerCode)

            // Same remote endpoints remain permitted when explicitly configured as ALLOW_PAID or UNKNOWN
            assertNull(FreeBillingPolicy.assertProbeAllowed(withSpoofedModel.copy(billingMode = BillingMode.ALLOW_PAID)))
            assertNull(FreeBillingPolicy.assertDispatchEligible(withSpoofedModel.copy(billingMode = BillingMode.ALLOW_PAID), "llama-3.3-70b"))
            assertNull(FreeBillingPolicy.assertProbeAllowed(withSpoofedModel.copy(billingMode = BillingMode.UNKNOWN)))
            assertNull(FreeBillingPolicy.assertDispatchEligible(withSpoofedModel.copy(billingMode = BillingMode.UNKNOWN), "llama-3.3-70b"))
        }

        // Custom Gemini proxy must also be rejected by evaluateGeminiModel under FREE_ONLY
        val geminiProxyEval = FreeBillingPolicy.evaluateGeminiModel(
            profile = unknownRemoteHosts.first { it.id == "unknown-gemini-proxy" },
            modelId = "gemini-2.5-flash",
        )
        assertFalse(geminiProxyEval.eligible)
    }

    @Test
    fun `explicitly supported self_hosted and local connections are preserved across free_only and allow_paid`() {
        val localSelfHostedProfiles = listOf(
            profile(
                id = "sh-loopback-http",
                kind = ProviderKind.SELF_HOSTED,
                baseUrl = "http://127.0.0.1:11434/v1",
                authScheme = AuthScheme.NONE_LOCAL,
                presetId = null,
                billingMode = BillingMode.FREE_ONLY,
            ),
            profile(
                id = "sh-localhost-https",
                kind = ProviderKind.SELF_HOSTED,
                baseUrl = "https://localhost:8443/v1",
                authScheme = AuthScheme.NONE_LOCAL,
                presetId = null,
                billingMode = BillingMode.FREE_ONLY,
            ),
            profile(
                id = "sh-ipv6-loopback",
                kind = ProviderKind.SELF_HOSTED,
                baseUrl = "https://[::1]:8443/v1",
                authScheme = AuthScheme.NONE_LOCAL,
                presetId = null,
                billingMode = BillingMode.FREE_ONLY,
            ),
            profile(
                id = "sh-lan-ip",
                kind = ProviderKind.SELF_HOSTED,
                baseUrl = "https://192.168.1.42:8443/v1",
                authScheme = AuthScheme.BEARER_KEYSTORE,
                presetId = null,
                billingMode = BillingMode.FREE_ONLY,
            ),
            profile(
                id = "sh-mdns-lan",
                kind = ProviderKind.SELF_HOSTED,
                baseUrl = "https://ollama.local:8443/v1",
                authScheme = AuthScheme.NONE_LOCAL,
                presetId = null,
                billingMode = BillingMode.FREE_ONLY,
            ),
        )

        localSelfHostedProfiles.forEach { sh ->
            assertEquals(
                "Expected SELF_HOSTED_OR_LOCAL for ${sh.id}",
                BillingProviderClassification.SELF_HOSTED_OR_LOCAL,
                FreeBillingPolicy.classifyProvider(sh),
            )
            assertNull("Probe should be allowed for ${sh.id}", FreeBillingPolicy.assertProbeAllowed(sh, nowEpochMs = 1_500L))

            // Typical Ollama / vLLM /models entry without pricing fields works in FREE_ONLY
            val eval = FreeBillingPolicy.evaluateOpenAiCompatibleModel(
                profile = sh,
                modelId = "llama3.2:latest",
                pricingFields = null,
                outputModalities = null,
                paidOnly = null,
                active = true,
            )
            assertTrue("Expected eligible local model for ${sh.id}", eval.eligible)
            assertEquals(BillingTier.FREE, eval.billingTier)
            assertEquals(BillingConfidence.OPERATOR_ASSERTED_FREE, eval.billingConfidence)

            // Discovered local model can be dispatched under FREE_ONLY
            val ready = sh.copy(
                discoveredModels = listOf(
                    ModelDescriptor(
                        id = "llama3.2:latest",
                        displayName = "llama3.2:latest",
                        sourceConnectionId = sh.id,
                        billingTier = eval.billingTier,
                        billingConfidence = eval.billingConfidence,
                    ),
                ),
            )
            assertNull(FreeBillingPolicy.assertDispatchEligible(ready, "llama3.2:latest", nowEpochMs = 1_500L))

            // Explicit paid_only / non-zero pricing on a self-hosted proxy is still blocked in FREE_ONLY
            val paidLocalEval = FreeBillingPolicy.evaluateOpenAiCompatibleModel(
                profile = sh,
                modelId = "proxied-paid",
                pricingFields = mapOf("prompt" to "0.01", "completion" to "0.02"),
                outputModalities = null,
                paidOnly = true,
                active = true,
            )
            assertFalse(paidLocalEval.eligible)
            assertEquals(BillingTier.PAID, paidLocalEval.billingTier)

            // Default UNKNOWN and ALLOW_PAID modes preserve standard behavior without pricing requirements
            val unknownMode = sh.copy(billingMode = BillingMode.UNKNOWN)
            assertNull(FreeBillingPolicy.assertProbeAllowed(unknownMode, nowEpochMs = 1_500L))
            assertNull(FreeBillingPolicy.assertDispatchEligible(unknownMode, "llama3.2:latest", nowEpochMs = 1_500L))
        }

        val onDeviceSafe = profile(
            id = "local-on-device",
            kind = ProviderKind.LOCAL_INFERENCE,
            baseUrl = "local://on-device",
            authScheme = AuthScheme.NONE_LOCAL,
            presetId = null,
            billingMode = BillingMode.FREE_ONLY,
            discoveredModels = listOf(
                ModelDescriptor(
                    id = "gemma-local",
                    displayName = "Gemma Local",
                    sourceConnectionId = "local-on-device",
                    category = DiscoveryCategory.ON_DEVICE,
                    sourceId = null,
                    billingTier = BillingTier.FREE,
                    billingConfidence = BillingConfidence.OPERATOR_ASSERTED_FREE,
                    availabilityState = AvailabilityState.AVAILABLE,
                ),
            ),
        )
        assertEquals(BillingProviderClassification.SELF_HOSTED_OR_LOCAL, FreeBillingPolicy.classifyProvider(onDeviceSafe))
        assertNull(FreeBillingPolicy.assertProbeAllowed(onDeviceSafe, nowEpochMs = 1_500L))
        assertNull(FreeBillingPolicy.assertDispatchEligible(onDeviceSafe, "gemma-local", nowEpochMs = 1_500L))
    }

    @Test
    fun `local_inference enforces selected model billing validation in free_only without requiring remote id or probe`() {
        fun localProfile(
            billingMode: BillingMode = BillingMode.FREE_ONLY,
            status: ConnectionStatus = ConnectionStatus.GATEWAY_PENDING,
            profileBillingTier: BillingTier = BillingTier.UNKNOWN,
            profileBillingConfidence: BillingConfidence = BillingConfidence.UNKNOWN,
            profileAvailability: AvailabilityState = AvailabilityState.UNKNOWN,
            models: List<ModelDescriptor> = emptyList(),
        ) = profile(
            id = "local-1",
            kind = ProviderKind.LOCAL_INFERENCE,
            baseUrl = "local://on-device",
            authScheme = AuthScheme.NONE_LOCAL,
            presetId = null,
            billingMode = billingMode,
            discoveredModels = models,
        ).copy(
            status = status,
            lastProbeInfo = null,
            billingTier = profileBillingTier,
            billingConfidence = profileBillingConfidence,
            availabilityState = profileAvailability,
        )

        fun assertBlocked(profile: ProviderConnectionProfile, modelId: String, label: String) {
            val err = FreeBillingPolicy.assertDispatchEligible(profile, modelId, nowEpochMs = 1_500L)
            assertTrue("Expected Http 403 block for $label, got $err", err is GatewayFailure.Http)
            val httpErr = err as GatewayFailure.Http
            assertEquals("Expected 403 for $label", 403, httpErr.httpStatus)
            assertEquals("Expected BILLING_MODE_FREE_ONLY_BLOCKED for $label", "BILLING_MODE_FREE_ONLY_BLOCKED", httpErr.providerCode)
            assertFalse("Error message for $label must not instruct remote Test Connection probe", httpErr.userMessage.contains("Test Connection"))
        }

        // 1. Local model marked PAID -> blocked in FREE_ONLY
        val paidLocal = localProfile(
            models = listOf(
                ModelDescriptor(
                    id = "gemma-paid",
                    displayName = "Gemma Paid",
                    sourceConnectionId = "local-1",
                    category = DiscoveryCategory.ON_DEVICE,
                    billingTier = BillingTier.PAID,
                    billingConfidence = BillingConfidence.PAID_ALLOWED,
                ),
            ),
        )
        assertBlocked(paidLocal, "gemma-paid", "PAID model")

        // 2. Local models marked MIXED or BLOCKED (including BILLING_BLOCKED availability) -> blocked in FREE_ONLY
        val mixedAndBlocked = localProfile(
            models = listOf(
                ModelDescriptor(
                    id = "gemma-mixed",
                    displayName = "Gemma Mixed",
                    sourceConnectionId = "local-1",
                    category = DiscoveryCategory.ON_DEVICE,
                    billingTier = BillingTier.MIXED,
                    billingConfidence = BillingConfidence.OPERATOR_ASSERTED_FREE,
                ),
                ModelDescriptor(
                    id = "gemma-blocked-tier",
                    displayName = "Gemma Blocked",
                    sourceConnectionId = "local-1",
                    category = DiscoveryCategory.ON_DEVICE,
                    billingTier = BillingTier.BLOCKED,
                    billingConfidence = BillingConfidence.OPERATOR_ASSERTED_FREE,
                ),
                ModelDescriptor(
                    id = "gemma-blocked-avail",
                    displayName = "Gemma Avail Blocked",
                    sourceConnectionId = "local-1",
                    category = DiscoveryCategory.ON_DEVICE,
                    billingTier = BillingTier.FREE,
                    billingConfidence = BillingConfidence.OPERATOR_ASSERTED_FREE,
                    availabilityState = AvailabilityState.BILLING_BLOCKED,
                ),
            ),
        )
        assertBlocked(mixedAndBlocked, "gemma-mixed", "MIXED tier")
        assertBlocked(mixedAndBlocked, "gemma-blocked-tier", "BLOCKED tier")
        assertBlocked(mixedAndBlocked, "gemma-blocked-avail", "BILLING_BLOCKED availability")

        // 3. Local models with UNKNOWN or unsafe billing metadata -> blocked in FREE_ONLY
        val unknownMetadata = localProfile(
            models = listOf(
                ModelDescriptor(
                    id = "gemma-unknown-both",
                    displayName = "Gemma Unknown",
                    sourceConnectionId = "local-1",
                    category = DiscoveryCategory.ON_DEVICE,
                    billingTier = BillingTier.UNKNOWN,
                    billingConfidence = BillingConfidence.UNKNOWN,
                ),
                ModelDescriptor(
                    id = "gemma-unknown-conf",
                    displayName = "Gemma Unknown Conf",
                    sourceConnectionId = "local-1",
                    category = DiscoveryCategory.ON_DEVICE,
                    billingTier = BillingTier.FREE,
                    billingConfidence = BillingConfidence.UNKNOWN,
                ),
                ModelDescriptor(
                    id = "gemma-byop-conf",
                    displayName = "Gemma BYOP Conf",
                    sourceConnectionId = "local-1",
                    category = DiscoveryCategory.ON_DEVICE,
                    billingTier = BillingTier.FREE,
                    billingConfidence = BillingConfidence.USER_AUTHORIZED_BYOP,
                ),
                ModelDescriptor(
                    id = "gemma-paid-conf",
                    displayName = "Gemma Paid Conf",
                    sourceConnectionId = "local-1",
                    category = DiscoveryCategory.ON_DEVICE,
                    billingTier = BillingTier.FREE,
                    billingConfidence = BillingConfidence.PAID_ALLOWED,
                ),
            ),
        )
        assertBlocked(unknownMetadata, "gemma-unknown-both", "UNKNOWN tier and confidence")
        assertBlocked(unknownMetadata, "gemma-unknown-conf", "UNKNOWN confidence")
        assertBlocked(unknownMetadata, "gemma-byop-conf", "USER_AUTHORIZED_BYOP confidence")
        assertBlocked(unknownMetadata, "gemma-paid-conf", "PAID_ALLOWED confidence")
        assertBlocked(localProfile(models = emptyList()), "gemma-missing", "empty discoveredModels")
        assertBlocked(
            localProfile(
                profileBillingTier = BillingTier.FREE,
                profileBillingConfidence = BillingConfidence.OPERATOR_ASSERTED_FREE,
                models = emptyList(),
            ),
            "gemma-uncataloged",
            "uncataloged model even with free profile tier",
        )

        // Disguised cloud / remote models under LOCAL_INFERENCE -> blocked in FREE_ONLY
        val disguisedRemote = localProfile(
            models = listOf(
                ModelDescriptor(
                    id = "fake-local-cloud",
                    displayName = "Cloud Disguised",
                    sourceConnectionId = "local-1",
                    isManagedCloud = true,
                    billingTier = BillingTier.FREE,
                    billingConfidence = BillingConfidence.VERIFIED_ZERO_PRICE,
                ),
                ModelDescriptor(
                    id = "fake-local-remote-src",
                    displayName = "Remote Source Disguised",
                    sourceConnectionId = "local-1",
                    sourceId = "openai",
                    billingTier = BillingTier.FREE,
                    billingConfidence = BillingConfidence.VERIFIED_ZERO_PRICE,
                ),
                ModelDescriptor(
                    id = "fake-local-cloud-provider",
                    displayName = "Cloud Provider Disguised",
                    sourceConnectionId = "local-1",
                    cloudProviderName = "OpenRouter",
                    billingTier = BillingTier.FREE,
                    billingConfidence = BillingConfidence.VERIFIED_ZERO_PRICE,
                ),
            ),
        )
        assertBlocked(disguisedRemote, "fake-local-cloud", "managed cloud flag")
        assertBlocked(disguisedRemote, "fake-local-remote-src", "remote sourceId")
        assertBlocked(disguisedRemote, "fake-local-cloud-provider", "cloudProviderName")

        // Paid-only / non-zero pricing evaluation on LOCAL_INFERENCE fails closed in FREE_ONLY
        val baseLocal = localProfile()
        assertFalse(
            FreeBillingPolicy.evaluateOpenAiCompatibleModel(
                profile = baseLocal,
                modelId = "local-paid-eval",
                pricingFields = mapOf("prompt" to "0.001", "completion" to "0"),
                outputModalities = listOf("text"),
                paidOnly = false,
                active = true,
            ).eligible,
        )
        assertFalse(
            FreeBillingPolicy.evaluateOpenAiCompatibleModel(
                profile = baseLocal,
                modelId = "local-paid-only-flag",
                pricingFields = mapOf("prompt" to "0", "completion" to "0"),
                outputModalities = listOf("text"),
                paidOnly = true,
                active = true,
            ).eligible,
        )

        // 4. Local models with explicitly safe local metadata (no remote sourceId, no remote catalog probe) -> permitted!
        val safeCatalog = localProfile(
            status = ConnectionStatus.GATEWAY_PENDING,
            profileBillingTier = BillingTier.MIXED, // Mixed connection must still permit safe FREE local model
            models = listOf(
                ModelDescriptor(
                    id = "gemma-2b-q4",
                    displayName = "Gemma 2B Q4",
                    sourceConnectionId = "local-1",
                    category = DiscoveryCategory.ON_DEVICE,
                    sourceId = null,
                    billingTier = BillingTier.FREE,
                    billingConfidence = BillingConfidence.OPERATOR_ASSERTED_FREE,
                    availabilityState = AvailabilityState.AVAILABLE,
                ),
                ModelDescriptor(
                    id = "phi-4-gguf",
                    displayName = "Phi-4 GGUF",
                    sourceConnectionId = "local-1",
                    category = DiscoveryCategory.ON_DEVICE,
                    sourceId = "local",
                    billingTier = BillingTier.FREE,
                    billingConfidence = BillingConfidence.VERIFIED_ZERO_PRICE,
                    availabilityState = AvailabilityState.UNKNOWN,
                ),
                ModelDescriptor(
                    id = "paid-addon-local",
                    displayName = "Paid Addon",
                    sourceConnectionId = "local-1",
                    billingTier = BillingTier.PAID,
                    billingConfidence = BillingConfidence.PAID_ALLOWED,
                ),
            ),
        )
        assertNull(FreeBillingPolicy.assertProbeAllowed(safeCatalog, nowEpochMs = 1_500L))
        assertNull(FreeBillingPolicy.assertDispatchEligible(safeCatalog, "gemma-2b-q4", nowEpochMs = 1_500L))
        assertNull(FreeBillingPolicy.assertDispatchEligible(safeCatalog, "phi-4-gguf", nowEpochMs = 1_500L))
        assertBlocked(safeCatalog, "paid-addon-local", "paid model alongside safe local models")
        assertBlocked(safeCatalog, "not-in-catalog", "unlisted model ID")

        // 5. Existing local inference functionality remains available under ALLOW_PAID and UNKNOWN
        val allowPaidLocal = paidLocal.copy(billingMode = BillingMode.ALLOW_PAID)
        val unknownModeLocal = localProfile(billingMode = BillingMode.UNKNOWN, models = emptyList())
        assertNull(FreeBillingPolicy.assertProbeAllowed(allowPaidLocal, nowEpochMs = 1_500L))
        assertNull(FreeBillingPolicy.assertDispatchEligible(allowPaidLocal, "gemma-paid", nowEpochMs = 1_500L))
        assertNull(FreeBillingPolicy.assertProbeAllowed(unknownModeLocal, nowEpochMs = 1_500L))
        assertNull(FreeBillingPolicy.assertDispatchEligible(unknownModeLocal, "gemma-local", nowEpochMs = 1_500L))
    }
}
