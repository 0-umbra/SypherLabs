package labs.sypher.app.data.network

import kotlinx.serialization.json.Json

internal val ProviderWireJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

internal object ProviderErrorSanitizer {
    private val CONTROL_CHARS_REGEX = Regex("[\\u0000-\\u001F\\u007F]+")
    private val BEARER_TOKEN_REGEX = Regex("(?i)Bearer\\s+\\S+")
    private val API_KEY_HEADER_REGEX = Regex("(?i)(x-api-key|x-goog-api-key|api-key)\\s*[:=]\\s*\\S+")
    private val QUERY_KEY_REGEX = Regex("(?i)([?&](?:key|api_key)=)[^&\\s]+")
    private val KNOWN_SECRET_PREFIX_REGEX = Regex("\\b(?:sk-ant-[A-Za-z0-9_-]{8,}|AIza[A-Za-z0-9_-]{12,})\\b")

    fun sanitize(message: String): String =
        message
            .replace(CONTROL_CHARS_REGEX, " ")
            .replace(BEARER_TOKEN_REGEX, "Bearer [REDACTED]")
            .replace(API_KEY_HEADER_REGEX) { match -> "${match.groupValues[1]}=[REDACTED]" }
            .replace(QUERY_KEY_REGEX) { match -> "${match.groupValues[1]}[REDACTED]" }
            .replace(KNOWN_SECRET_PREFIX_REGEX, "[REDACTED]")
            .trim()
            .take(280)
}
