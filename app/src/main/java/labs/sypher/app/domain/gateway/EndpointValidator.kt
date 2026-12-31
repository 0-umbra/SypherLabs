package labs.sypher.app.domain.gateway

import labs.sypher.app.domain.model.ProviderConnectionDraft
import labs.sypher.app.domain.model.ProviderKind
import java.net.URI

sealed interface EndpointValidationResult {
    data class Valid(val normalizedBaseUrl: String) : EndpointValidationResult
    data class Invalid(val errors: List<String>) : EndpointValidationResult
}

object EndpointValidator {

    fun validate(draft: ProviderConnectionDraft): EndpointValidationResult {
        val errors = mutableListOf<String>()
        val trimmedName = draft.displayName.trim()
        if (trimmedName.length < 2) {
            errors += "Display name must be at least 2 characters."
        } else if (trimmedName.length > 60) {
            errors += "Display name cannot exceed 60 characters."
        }

        val normalizedUrl = validateBaseUrl(draft.kind, draft.baseUrl, errors)

        return if (errors.isEmpty() && normalizedUrl != null) {
            EndpointValidationResult.Valid(normalizedUrl)
        } else {
            EndpointValidationResult.Invalid(errors.distinct())
        }
    }

    private fun validateBaseUrl(
        kind: ProviderKind,
        rawUrl: String,
        errors: MutableList<String>,
    ): String? {
        val trimmed = rawUrl.trim()

        if (kind == ProviderKind.LOCAL_INFERENCE) {
            if (trimmed.isEmpty()) {
                return ProviderKind.LOCAL_INFERENCE.defaultEndpointExample
            }
            val parsedLocal = runCatching { URI(trimmed) }.getOrNull()
            if (parsedLocal == null || parsedLocal.scheme?.lowercase() != "local" || parsedLocal.host.isNullOrBlank()) {
                errors += "On-device runtime endpoints must use the local:// scheme (for example, local://on-device)."
                return null
            }
            return trimmed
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

        val isLocalOrLan = isLocalOrPrivateHost(host)
        if (scheme == "http") {
            when (kind) {
                ProviderKind.CLOUD_API -> {
                    errors += "Cloud provider endpoints require https://."
                }
                ProviderKind.OPENAI_COMPATIBLE,
                ProviderKind.CUSTOM_BASE_URL,
                ProviderKind.SELF_HOSTED -> {
                    if (!isLocalOrLan) {
                        errors += "Plaintext http:// is restricted to local or private LAN hosts; use https:// for remote endpoints."
                    }
                }
                ProviderKind.LOCAL_INFERENCE -> Unit
            }
        }

        return if (errors.isEmpty()) {
            trimmed.trimEnd('/')
        } else {
            null
        }
    }

    internal fun isLocalOrPrivateHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase().removeSurrounding("[", "]")
        if (host == "localhost" || host == "127.0.0.1" || host == "10.0.2.2" || host == "::1") {
            return true
        }
        if (host.endsWith(".local")) {
            return true
        }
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
}
