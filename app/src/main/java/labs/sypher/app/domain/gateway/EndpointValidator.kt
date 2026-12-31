package labs.sypher.app.domain.gateway

import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.EndpointClassification
import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderKind
import java.net.InetAddress
import java.net.URI

sealed interface EndpointValidationResult {
    data class Valid(
        val normalizedBaseUrl: String,
        val normalizedCustomHeaderName: String?,
        val classification: EndpointClassification,
        val warnings: List<String> = emptyList(),
    ) : EndpointValidationResult

    data class Invalid(val errors: List<String>) : EndpointValidationResult
}

object EndpointValidator {

    private val HEADER_NAME_REGEX = Regex("^[A-Za-z0-9-]+$")
    private val FORBIDDEN_CUSTOM_HEADERS = setOf(
        "host",
        "content-length",
        "content-type",
        "connection",
        "transfer-encoding",
        "upgrade",
        "te",
        "trailer",
        "proxy-authorization",
        "user-agent",
        "cookie",
    )

    fun validate(draft: ProviderConnectionDraft): EndpointValidationResult {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        val trimmedName = draft.displayName.trim()
        if (trimmedName.length < 2) {
            errors += "Display name must be at least 2 characters."
        } else if (trimmedName.length > 60) {
            errors += "Display name cannot exceed 60 characters."
        }

        val effectiveAuth = if (draft.kind == ProviderKind.LOCAL_INFERENCE) {
            AuthScheme.NONE_LOCAL
        } else {
            draft.authScheme
        }

        val normalizedHeader = validateCustomHeader(
            authScheme = effectiveAuth,
            rawHeader = draft.customHeaderName,
            errors = errors,
        )

        val urlCheck = validateBaseUrl(
            kind = draft.kind,
            rawUrl = draft.baseUrl,
            authScheme = effectiveAuth,
            errors = errors,
            warnings = warnings,
        )

        return if (errors.isEmpty() && urlCheck != null) {
            EndpointValidationResult.Valid(
                normalizedBaseUrl = urlCheck.first,
                normalizedCustomHeaderName = normalizedHeader,
                classification = urlCheck.second,
                warnings = warnings.distinct(),
            )
        } else {
            EndpointValidationResult.Invalid(errors.distinct())
        }
    }

    private fun validateCustomHeader(
        authScheme: AuthScheme,
        rawHeader: String,
        errors: MutableList<String>,
    ): String? {
        if (authScheme != AuthScheme.CUSTOM_HEADER_KEYSTORE) {
            return null
        }
        val trimmed = rawHeader.trim()
        if (trimmed.isEmpty()) {
            errors += "Custom API-key header name is required (for example, x-api-key)."
            return null
        }
        if (trimmed.length > 64) {
            errors += "Custom header name cannot exceed 64 characters."
            return null
        }
        if (!HEADER_NAME_REGEX.matches(trimmed)) {
            errors += "Custom header name may contain only ASCII letters, digits, and hyphens."
            return null
        }
        val lower = trimmed.lowercase()
        if (lower in FORBIDDEN_CUSTOM_HEADERS) {
            errors += "Header \"$trimmed\" is reserved and cannot be used for API credentials."
            return null
        }
        return trimmed
    }

    private fun validateBaseUrl(
        kind: ProviderKind,
        rawUrl: String,
        authScheme: AuthScheme,
        errors: MutableList<String>,
        warnings: MutableList<String>,
    ): Pair<String, EndpointClassification>? {
        val trimmed = rawUrl.trim()

        if (kind == ProviderKind.LOCAL_INFERENCE) {
            val effective = trimmed.ifEmpty { ProviderKind.LOCAL_INFERENCE.defaultEndpointExample }
            val parsedLocal = runCatching { URI(effective) }.getOrNull()
            if (parsedLocal == null || parsedLocal.scheme?.lowercase() != "local" || parsedLocal.host.isNullOrBlank()) {
                errors += "On-device runtime endpoints must use the local:// scheme (for example, local://on-device)."
                return null
            }
            return effective.trimEnd('/') to EndpointClassification.LOCAL_ON_DEVICE
        }

        if (trimmed.isEmpty()) {
            errors += "Base URL is required."
            return null
        }
        if (trimmed.any { it.isWhitespace() }) {
            errors += "Base URL must not contain whitespace."
            return null
        }

        val uri = runCatching { URI(trimmed) }.getOrNull()
        if (uri == null || uri.scheme.isNullOrBlank()) {
            errors += "Enter a valid URL including https:// or http://."
            return null
        }

        val scheme = uri.scheme.lowercase()
        if (scheme != "https" && scheme != "http") {
            errors += "Only https:// or local http:// endpoints are supported."
            return null
        }

        if (!uri.rawUserInfo.isNullOrBlank()) {
            errors += "Do not embed API keys or credentials inside the URL."
            return null
        }

        if (!uri.rawQuery.isNullOrBlank() || !uri.rawFragment.isNullOrBlank()) {
            errors += "Base URL must not include query parameters or fragments."
            return null
        }

        val host = uri.host?.lowercase()
        if (host.isNullOrBlank()) {
            errors += "Base URL must specify a valid host."
            return null
        }

        if (uri.port == 0 || uri.port < -1 || uri.port > 65535) {
            errors += "Base URL specifies an invalid port number."
            return null
        }

        if (isDisallowedSpecialHost(host)) {
            errors += "Link-local, multicast, or unspecified host addresses are blocked."
            return null
        }

        val classification = classifyEndpoint(scheme = scheme, rawHost = host)

        if (scheme == "http") {
            when {
                kind == ProviderKind.CLOUD_API -> {
                    errors += "Cloud provider endpoints require https://."
                }
                !classification.isPrivateOrLocal -> {
                    errors += "Plaintext http:// is restricted to loopback or private LAN hosts; use https:// for remote endpoints."
                }
                !classification.isLoopback && authScheme != AuthScheme.NONE_LOCAL -> {
                    errors += "Sending authentication credentials over non-loopback http:// is blocked. Use https:// or a loopback endpoint."
                }
                classification.isLoopback -> {
                    warnings += "This endpoint uses unencrypted HTTP on loopback. Only use HTTP for local development servers."
                }
                else -> {
                    warnings += "This endpoint uses unencrypted HTTP on a private LAN. Android network security policy blocks non-loopback cleartext unless an HTTPS proxy or loopback tunnel (e.g. 127.0.0.1) is used."
                }
            }
        }

        return if (errors.isEmpty()) {
            trimmed.trimEnd('/') to classification
        } else {
            null
        }
    }

    fun classifyEndpoint(scheme: String, rawHost: String): EndpointClassification {
        val lowerScheme = scheme.lowercase()
        if (lowerScheme == "local") return EndpointClassification.LOCAL_ON_DEVICE
        val loopback = isLoopbackHost(rawHost)
        val localOrPrivate = isLocalOrPrivateHost(rawHost)
        return when {
            lowerScheme == "http" && loopback -> EndpointClassification.HTTP_LOOPBACK
            lowerScheme == "http" && localOrPrivate -> EndpointClassification.HTTP_PRIVATE_LAN
            lowerScheme == "http" -> EndpointClassification.HTTPS_REMOTE // rejected above
            localOrPrivate -> EndpointClassification.HTTPS_LOCAL_OR_LAN
            else -> EndpointClassification.HTTPS_REMOTE
        }
    }

    fun isLoopbackHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase().removeSurrounding("[", "]")
        if (host == "localhost" || host == "10.0.2.2" || host == "::1" || host == "0:0:0:0:0:0:0:1") {
            return true
        }
        val ipv4Parts = host.split('.')
        if (ipv4Parts.size == 4) {
            val octets = ipv4Parts.map { it.toIntOrNull() }
            if (octets.all { it != null && it in 0..255 }) {
                return octets[0] == 127
            }
        }
        return false
    }

    internal fun isLocalOrPrivateHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase().removeSurrounding("[", "]")
        if (isLoopbackHost(host)) return true
        if (host.endsWith(".local")) return true
        if (isIpv6UniqueLocal(host)) return true

        val ipv4Parts = host.split('.')
        if (ipv4Parts.size == 4) {
            val octets = ipv4Parts.map { it.toIntOrNull() }
            if (octets.all { it != null && it in 0..255 }) {
                val a = octets[0]!!
                val b = octets[1]!!
                return a == 10 ||
                    (a == 172 && b in 16..31) ||
                    (a == 192 && b == 168) ||
                    a == 127
            }
        }
        return false
    }

    internal fun isDisallowedSpecialHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase().removeSurrounding("[", "]")
        if (host == "0.0.0.0" || host == "::" || host == "0:0:0:0:0:0:0:0") return true
        if (host.startsWith("fe80:") || host.startsWith("ff")) return true

        val ipv4Parts = host.split('.')
        if (ipv4Parts.size == 4) {
            val octets = ipv4Parts.map { it.toIntOrNull() }
            if (octets.all { it != null && it in 0..255 }) {
                val a = octets[0]!!
                val b = octets[1]!!
                if (a == 169 && b == 254) return true // Cloud metadata / link-local
                if (a == 0) return true // 0.0.0.0/8 unspecified
                if (a >= 224) return true // Multicast / reserved
            }
        }
        return false
    }

    fun isDisallowedResolvedAddress(address: InetAddress, allowPrivateOrLocal: Boolean): Boolean {
        if (address.isAnyLocalAddress || address.isMulticastAddress || address.isLinkLocalAddress) {
            return true
        }
        if (isIpv6UniqueLocalAddress(address)) {
            return !allowPrivateOrLocal
        }
        if (address.isLoopbackAddress || address.isSiteLocalAddress) {
            return !allowPrivateOrLocal
        }
        return false
    }

    private fun isIpv6UniqueLocal(host: String): Boolean {
        if (!host.contains(':')) return false
        val firstHex = host.substringBefore(':').toIntOrNull(16) ?: return false
        return (firstHex and 0xFE00) == 0xFC00
    }

    private fun isIpv6UniqueLocalAddress(address: InetAddress): Boolean {
        val bytes = address.address
        if (bytes.size != 16) return false
        val firstByte = bytes[0].toInt() and 0xFF
        return (firstByte and 0xFE) == 0xFC
    }
}
