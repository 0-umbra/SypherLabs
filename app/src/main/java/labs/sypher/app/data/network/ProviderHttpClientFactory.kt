package labs.sypher.app.data.network

import labs.sypher.app.domain.gateway.EndpointValidator
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Builds hardened OkHttp clients sharing the base connection pool while pinning
 * SSRF-guarded DNS resolution, explicit TLS/cleartext ConnectionSpec isolation,
 * and disabling automatic redirects (preventing credential leaks).
 */
class ProviderHttpClientFactory(
    private val baseClient: OkHttpClient = defaultBaseClient(),
    private val dnsDelegate: Dns = Dns.SYSTEM,
) {

    fun clientForEndpoint(
        configuredHost: String,
        allowPrivateOrLocal: Boolean,
        loopbackOnly: Boolean = false,
        allowCleartext: Boolean = false,
        callTimeoutSeconds: Long? = null,
    ): OkHttpClient {
        val effectiveLoopbackOnly = loopbackOnly || EndpointValidator.isLoopbackHost(configuredHost)
        return baseClient.newBuilder()
            .dns(
                SsrfGuardedDns(
                    expectedHost = configuredHost,
                    allowPrivateOrLocal = allowPrivateOrLocal,
                    loopbackOnly = effectiveLoopbackOnly,
                    delegate = dnsDelegate,
                ),
            )
            .connectionSpecs(
                if (allowCleartext) {
                    listOf(ConnectionSpec.CLEARTEXT)
                } else {
                    listOf(ConnectionSpec.MODERN_TLS)
                },
            )
            .followRedirects(false)
            .followSslRedirects(false)
            .apply {
                if (callTimeoutSeconds != null) {
                    callTimeout(callTimeoutSeconds, TimeUnit.SECONDS)
                }
            }
            .build()
    }

    companion object {
        fun defaultBaseClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()

        fun buildEndpointUrl(
            normalizedBaseUrl: String,
            resourcePath: String,
            defaultVersionPrefix: String = "/v1",
        ): String {
            val cleanBase = normalizedBaseUrl.trimEnd('/')
            val cleanPath = if (resourcePath.startsWith("/")) resourcePath else "/$resourcePath"
            val cleanPrefix = if (defaultVersionPrefix.isEmpty() || defaultVersionPrefix.startsWith("/")) {
                defaultVersionPrefix.trimEnd('/')
            } else {
                "/${defaultVersionPrefix.trimEnd('/')}"
            }
            val parsed = URI(cleanBase)
            val path = parsed.path.orEmpty().trimEnd('/')
            return if (path.isEmpty()) {
                "$cleanBase$cleanPrefix$cleanPath"
            } else {
                "$cleanBase$cleanPath"
            }
        }
    }
}
