package labs.sypher.app.data.network

import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Builds hardened OkHttp clients sharing the base connection pool while pinning
 * SSRF-guarded DNS resolution and disabling automatic redirects (preventing credential leaks).
 */
class ProviderHttpClientFactory(
    private val baseClient: OkHttpClient = defaultBaseClient(),
    private val dnsDelegate: Dns = Dns.SYSTEM,
) {

    fun clientForEndpoint(
        configuredHost: String,
        allowPrivateOrLocal: Boolean,
        callTimeoutSeconds: Long? = null,
    ): OkHttpClient = baseClient.newBuilder()
        .dns(
            SsrfGuardedDns(
                expectedHost = configuredHost,
                allowPrivateOrLocal = allowPrivateOrLocal,
                delegate = dnsDelegate,
            ),
        )
        .followRedirects(false)
        .followSslRedirects(false)
        .apply {
            if (callTimeoutSeconds != null) {
                callTimeout(callTimeoutSeconds, TimeUnit.SECONDS)
            }
        }
        .build()

    companion object {
        fun defaultBaseClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()

        fun buildEndpointUrl(normalizedBaseUrl: String, resourcePath: String): String {
            val cleanBase = normalizedBaseUrl.trimEnd('/')
            val cleanPath = if (resourcePath.startsWith("/")) resourcePath else "/$resourcePath"
            val parsed = URI(cleanBase)
            val path = parsed.path.orEmpty().trimEnd('/')
            return if (path.isEmpty()) {
                "$cleanBase/v1$cleanPath"
            } else {
                "$cleanBase$cleanPath"
            }
        }
    }
}
