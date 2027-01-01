package labs.sypher.app.data.network

import kotlinx.serialization.json.Json

internal val ProviderWireJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}

internal object ProviderErrorSanitizer {
    private val CONTROL_CHARS_REGEX = Regex("[\\u0000-\\u001F\\u007F]+")
    private val BEARER_TOKEN_REGEX = Regex("(?i)Bearer\\s+\\S+")
    private val API_KEY_HEADER_REGEX = Regex("(?i)(authorization|x-api-key|x-goog-api-key|api-key)\\s*[:=]\\s*\\S+")
    private val QUERY_OR_FORM_SECRET_REGEX = Regex(
        "(?i)([?&]|^|\\s)((?:key|api_key|code|code_verifier|access_token|refresh_token|client_secret)=)([^&\\s\"']+)",
    )
    private val JSON_SECRET_REGEX = Regex(
        "(?i)(\"(?:access_token|refresh_token|code_verifier|client_secret|api_key)\"\\s*:\\s*\")([^\"]+)(\")",
    )
    private val KNOWN_SECRET_PREFIX_REGEX = Regex(
        "(?<![A-Za-z0-9_-])(?:sk-ant-[A-Za-z0-9_-]{8,}|gsk_[A-Za-z0-9_-]{8,}|sk_[A-Za-z0-9_-]{8,}|sk-[A-Za-z0-9_-]{8,}|AIza[A-Za-z0-9_-]{12,})(?![A-Za-z0-9_-])",
    )

    fun sanitize(message: String): String =
        message
            .replace(CONTROL_CHARS_REGEX, " ")
            .replace(BEARER_TOKEN_REGEX, "Bearer [REDACTED]")
            .replace(API_KEY_HEADER_REGEX) { match -> "${match.groupValues[1]}=[REDACTED]" }
            .replace(QUERY_OR_FORM_SECRET_REGEX) { match -> "${match.groupValues[1]}${match.groupValues[2]}[REDACTED]" }
            .replace(JSON_SECRET_REGEX) { match -> "${match.groupValues[1]}[REDACTED]${match.groupValues[3]}" }
            .replace(KNOWN_SECRET_PREFIX_REGEX, "[REDACTED]")
            .trim()
            .take(280)
}
