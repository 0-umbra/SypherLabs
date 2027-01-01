package labs.sypher.app.domain.gateway

import labs.sypher.app.domain.model.AuthScheme
import labs.sypher.app.domain.model.BillingMode
import labs.sypher.app.domain.model.EndpointClassification
import labs.sypher.app.domain.model.FreeProviderPresetId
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
    private val NUMERIC_LABEL_REGEX = Regex("^(0[xX][0-9a-fA-F]+|0[0-7]*|[1-9][0-9]*)$")
    private val IPV6_CHAR_REGEX = Regex("^[0-9a-fA-F:.]+$")
    private val SAFE_MODEL_SEGMENT_REGEX = Regex("^[A-Za-z0-9._:@-]+$")

    /**
     * Must stay strictly aligned with `res/xml/network_security_config.xml`.
     * Android blocks cleartext HTTP for any host outside this allowlist.
     */
    val CLEARTEXT_PERMITTED_LOOPBACK_HOSTS: Set<String> = setOf(
        "localhost",
        "127.0.0.1",
        "10.0.2.2",
    )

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

        if ((draft.kind == ProviderKind.ANTHROPIC_CLAUDE || draft.kind == ProviderKind.GOOGLE_GEMINI) &&
            effectiveAuth == AuthScheme.NONE_LOCAL
        ) {
            errors += "${draft.kind.displayName} endpoints require a Keystore-protected API credential."
        }

        if (effectiveAuth == AuthScheme.OAUTH_PKCE_KEYSTORE &&
            (draft.kind == ProviderKind.ANTHROPIC_CLAUDE || draft.kind == ProviderKind.GOOGLE_GEMINI)
        ) {
            errors += "${draft.kind.displayName} does not support Pollinations OAuth credentials."
        }

        if (draft.billingMode == BillingMode.FREE_ONLY && draft.kind == ProviderKind.ANTHROPIC_CLAUDE) {
            errors += "Anthropic Claude is a paid-only provider and is blocked when billingMode is FREE_ONLY."
        }

        if (draft.billingMode == BillingMode.FREE_ONLY &&
            FreeProviderPresetId.fromWire(draft.presetId) == FreeProviderPresetId.POLLINATIONS_BYOP
        ) {
            errors += "Pollinations BYOP cannot guarantee Quest-only zero-paid-spend access and is excluded from FREE_ONLY mode. Switch billing mode to Allow Paid."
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
            billingMode = draft.billingMode,
            errors = errors,
            warnings = warnings,
        )

        val rawClientId = draft.oauthMetadata?.clientId?.trim()
        if (!rawClientId.isNullOrEmpty() &&
            !(rawClientId.startsWith("pk_") || rawClientId.startsWith("https://"))
        ) {
            errors += "OAuth client_id must be omitted (keyless), start with pk_, or use an https:// metadata URL."
        }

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
        billingMode: BillingMode,
        errors: MutableList<String>,
        warnings: MutableList<String>,
    ): Pair<String, EndpointClassification>? {
        val trimmed = rawUrl.trim()

        if (kind == ProviderKind.LOCAL_INFERENCE) {
            val effective = trimmed.ifEmpty { ProviderKind.LOCAL_INFERENCE.defaultEndpointExample }
            if (effective.any { it.isWhitespace() || it.isISOControl() } || effective.contains('\\')) {
                errors += "On-device runtime endpoint contains unsupported whitespace or control characters."
                return null
            }
            val parsedLocal = runCatching { URI(effective) }.getOrNull()
            if (parsedLocal == null ||
                parsedLocal.scheme?.lowercase() != "local" ||
                parsedLocal.host.isNullOrBlank() ||
                parsedLocal.rawUserInfo != null ||
                parsedLocal.rawQuery != null ||
                parsedLocal.rawFragment != null
            ) {
                errors += "On-device runtime endpoints must use the local:// scheme (for example, local://on-device)."
                return null
            }
            return effective.trimEnd('/') to EndpointClassification.LOCAL_ON_DEVICE
        }

        if (trimmed.isEmpty()) {
            errors += "Base URL is required."
            return null
        }
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) {
            errors += "Base URL must not contain whitespace or control characters."
            return null
        }
        if (trimmed.contains('\\')) {
            errors += "Base URL must not contain backslashes."
            return null
        }

        val uri = runCatching { URI(trimmed) }.getOrNull()
        if (uri == null || uri.scheme.isNullOrBlank()) {
            errors += "Enter a valid URL including https:// or http://."
            return null
        }

        val scheme = uri.scheme.lowercase()
        if (scheme != "https" && scheme != "http") {
            errors += "Only https:// or local loopback http:// endpoints are supported."
            return null
        }

        val rawAuthority = trimmed.substringAfter("://", "").substringBefore('/')
        if (uri.rawUserInfo != null || rawAuthority.contains('@')) {
            errors += "Do not embed API keys or credentials inside the URL."
            return null
        }

        if (uri.rawQuery != null || uri.rawFragment != null) {
            errors += "Base URL must not include query parameters or fragments."
            return null
        }

        val pathSegments = uri.rawPath.orEmpty().split('/')
        if (pathSegments.any { it == "." || it == ".." }) {
            errors += "Base URL path must not contain dot segments."
            return null
        }

        val host = uri.host?.lowercase()
        if (host.isNullOrBlank()) {
            errors += "Base URL must specify a valid host."
            return null
        }

        val bareHost = host.removeSurrounding("[", "]")
        if (bareHost.isEmpty() || bareHost.endsWith(".")) {
            errors += "Base URL host must not end with a trailing dot."
            return null
        }
        if (bareHost.contains('%')) {
            errors += "Base URL host must not contain percent-encoding or IPv6 zone IDs."
            return null
        }

        if (uri.port == 0 || uri.port < -1 || uri.port > 65535) {
            errors += "Base URL specifies an invalid port number."
            return null
        }

        if (looksLikeMalformedOrNonCanonicalIp(bareHost)) {
            errors += "Non-canonical numeric, hex, octal, or malformed IP host addresses are blocked."
            return null
        }

        if (isDisallowedSpecialHost(host)) {
            errors += "Link-local, cloud metadata, multicast, reserved, or unspecified host addresses are blocked."
            return null
        }

        if (billingMode == BillingMode.FREE_ONLY &&
            (bareHost == "api.openai.com" || bareHost == "api.anthropic.com")
        ) {
            errors += "Host \"$bareHost\" is a paid-only provider and is blocked in FREE_ONLY mode."
        }

        if (billingMode == BillingMode.FREE_ONLY &&
            (bareHost == "gen.pollinations.ai" || bareHost.endsWith(".pollinations.ai"))
        ) {
            errors += "Pollinations BYOP cannot guarantee Quest-only zero-paid-spend access and is excluded from FREE_ONLY mode. Switch billing mode to Allow Paid."
        }

        val classification = classifyEndpoint(scheme = scheme, rawHost = host)

        if (scheme == "http") {
            when {
                kind == ProviderKind.CLOUD_API -> {
                    errors += "Cloud provider endpoints require https://."
                }
                !classification.isPrivateOrLocal -> {
                    errors += "Plaintext http:// is blocked for remote endpoints by Sypher Labs and Android network security policy. Use https://."
                }
                !classification.isLoopback && authScheme != AuthScheme.NONE_LOCAL -> {
                    errors += "Sending authentication credentials over non-loopback http:// is blocked, and Android network security policy rejects non-loopback cleartext traffic. Use https:// or a local loopback tunnel (e.g. http://127.0.0.1)."
                }
                !isCleartextPermittedLoopbackHost(bareHost) -> {
                    errors += "Plaintext http:// to \"$bareHost\" is blocked by Android network security policy. Cleartext HTTP is only permitted for localhost, 127.0.0.1, or 10.0.2.2; use https:// or a loopback tunnel."
                }
                else -> {
                    warnings += "This endpoint uses unencrypted HTTP on loopback. Only use HTTP for trusted local development servers."
                }
            }
        }

        return if (errors.isEmpty()) {
            trimmed.trimEnd('/') to classification
        } else {
            null
        }
    }

    fun isCleartextPermittedLoopbackHost(rawHost: String): Boolean {
        val bare = rawHost.trim().lowercase().removeSurrounding("[", "]")
        return bare in CLEARTEXT_PERMITTED_LOOPBACK_HOSTS
    }

    fun isSafeModelPathSegment(rawSegment: String): Boolean {
        val trimmed = rawSegment.trim()
        if (trimmed.isEmpty() || trimmed == "." || trimmed == ".." || trimmed.length > 160) {
            return false
        }
        return SAFE_MODEL_SEGMENT_REGEX.matches(trimmed)
    }

    fun classifyEndpoint(scheme: String, rawHost: String): EndpointClassification {
        val lowerScheme = scheme.lowercase()
        if (lowerScheme == "local") return EndpointClassification.LOCAL_ON_DEVICE
        val loopback = isLoopbackHost(rawHost)
        val localOrPrivate = isLocalOrPrivateHost(rawHost)
        return when {
            lowerScheme == "http" && loopback -> EndpointClassification.HTTP_LOOPBACK
            lowerScheme == "http" && localOrPrivate -> EndpointClassification.HTTP_PRIVATE_LAN
            lowerScheme == "http" -> EndpointClassification.HTTPS_REMOTE
            loopback -> EndpointClassification.HTTPS_LOOPBACK
            localOrPrivate -> EndpointClassification.HTTPS_LOCAL_OR_LAN
            else -> EndpointClassification.HTTPS_REMOTE
        }
    }

    fun isLoopbackHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase().removeSurrounding("[", "]")
        if (host == "localhost" || host == "10.0.2.2") {
            return true
        }
        val literalAddr = parseIpLiteralOrNull(host) ?: return false
        return isLoopbackAddress(literalAddr)
    }

    internal fun isLocalOrPrivateHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase().removeSurrounding("[", "]")
        if (isLoopbackHost(host)) return true
        if (host.endsWith(".local")) return true
        val literalAddr = parseIpLiteralOrNull(host) ?: return false
        return isPrivateOrLocalAddress(literalAddr)
    }

    internal fun isDisallowedSpecialHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase().removeSurrounding("[", "]")
        if (host == "metadata.google.internal" ||
            host == "metadata.goog" ||
            host.endsWith(".metadata.google.internal")
        ) {
            return true
        }
        if (host.contains(':')) {
            val rawIpv6 = parseIpv6BytesOrNull(host) ?: return false
            if (isAlwaysDisallowedIpv6Bytes(rawIpv6)) return true
            val embeddedOffset = embeddedIpv4Offset(rawIpv6)
            if (embeddedOffset >= 0 &&
                (isAlwaysDisallowedIpv4Bytes(rawIpv6, embeddedOffset) || isPrivateOrLocalIpv4Bytes(rawIpv6, embeddedOffset))
            ) {
                return true
            }
        }
        val literalAddr = parseIpLiteralOrNull(host) ?: return false
        return isAlwaysDisallowedAddress(literalAddr)
    }

    fun isDisallowedResolvedAddress(
        address: InetAddress,
        allowPrivateOrLocal: Boolean,
        loopbackOnly: Boolean = false,
        expectedHost: String? = null,
    ): Boolean {
        if (isAlwaysDisallowedAddress(address)) {
            return true
        }

        if (loopbackOnly) {
            val cleanExpected = expectedHost?.trim()?.lowercase()?.removeSurrounding("[", "]")
            if (cleanExpected == "10.0.2.2") {
                return !isEmulatorHostBridgeAddress(address)
            }
            return !isLoopbackAddress(address)
        }

        if (!allowPrivateOrLocal && isPrivateOrLocalAddress(address)) {
            return true
        }

        return false
    }

    private fun isAlwaysDisallowedAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isMulticastAddress || address.isLinkLocalAddress) {
            return true
        }
        val bytes = address.address
        if (bytes.size == 4) {
            return isAlwaysDisallowedIpv4Bytes(bytes, 0)
        }
        if (bytes.size == 16) {
            if (isAlwaysDisallowedIpv6Bytes(bytes)) return true
            val embeddedOffset = embeddedIpv4Offset(bytes)
            if (embeddedOffset >= 0) {
                if (isAlwaysDisallowedIpv4Bytes(bytes, embeddedOffset)) return true
                if ((isNat64Bytes(bytes) || isIpv4CompatibleBytes(bytes)) &&
                    isPrivateOrLocalIpv4Bytes(bytes, embeddedOffset)
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun isLoopbackAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress) return true
        val bytes = address.address
        if (bytes.size == 4) {
            return (bytes[0].toInt() and 0xFF) == 127
        }
        if (bytes.size == 16) {
            if ((0..14).all { bytes[it].toInt() == 0 } && bytes[15].toInt() == 1) {
                return true
            }
            val embeddedOffset = embeddedIpv4Offset(bytes)
            if (embeddedOffset >= 0) {
                return (bytes[embeddedOffset].toInt() and 0xFF) == 127
            }
        }
        return false
    }

    private fun isEmulatorHostBridgeAddress(address: InetAddress): Boolean {
        val bytes = address.address
        val offset = when (bytes.size) {
            4 -> 0
            16 -> embeddedIpv4Offset(bytes).also { if (it < 0) return false }
            else -> return false
        }
        return (bytes[offset].toInt() and 0xFF) == 10 &&
            (bytes[offset + 1].toInt() and 0xFF) == 0 &&
            (bytes[offset + 2].toInt() and 0xFF) == 2 &&
            (bytes[offset + 3].toInt() and 0xFF) == 2
    }

    private fun isPrivateOrLocalAddress(address: InetAddress): Boolean {
        if (isLoopbackAddress(address) || address.isSiteLocalAddress) {
            return true
        }
        val bytes = address.address
        if (bytes.size == 4) {
            return isPrivateOrLocalIpv4Bytes(bytes, 0)
        }
        if (bytes.size == 16) {
            val firstByte = bytes[0].toInt() and 0xFF
            if ((firstByte and 0xFE) == 0xFC) return true // fc00::/7 Unique Local IPv6
            val embeddedOffset = embeddedIpv4Offset(bytes)
            if (embeddedOffset >= 0 && isPrivateOrLocalIpv4Bytes(bytes, embeddedOffset)) {
                return true
            }
        }
        return false
    }

    private fun isAlwaysDisallowedIpv4Bytes(bytes: ByteArray, offset: Int): Boolean {
        val b0 = bytes[offset].toInt() and 0xFF
        val b1 = bytes[offset + 1].toInt() and 0xFF
        if (b0 == 0) return true                       // 0.0.0.0/8 unspecified
        if (b0 == 169 && b1 == 254) return true        // 169.254.0.0/16 link-local & cloud metadata
        if (b0 >= 224) return true                     // 224.0.0.0/4 multicast + 240.0.0.0/4 reserved/broadcast
        return false
    }

    private fun isPrivateOrLocalIpv4Bytes(bytes: ByteArray, offset: Int): Boolean {
        val b0 = bytes[offset].toInt() and 0xFF
        val b1 = bytes[offset + 1].toInt() and 0xFF
        val b2 = bytes[offset + 2].toInt() and 0xFF
        return b0 == 127 ||                            // 127.0.0.0/8 loopback
            b0 == 10 ||                                // 10.0.0.0/8 private
            (b0 == 172 && b1 in 16..31) ||             // 172.16.0.0/12 private
            (b0 == 192 && b1 == 168) ||                // 192.168.0.0/16 private
            (b0 == 100 && b1 in 64..127) ||            // 100.64.0.0/10 CGNAT / shared internal
            (b0 == 192 && b1 == 0 && b2 == 0) ||       // 192.0.0.0/24 IETF protocol assignments
            (b0 == 198 && (b1 == 18 || b1 == 19))      // 198.18.0.0/15 benchmarking
    }

    private fun isAlwaysDisallowedIpv6Bytes(bytes: ByteArray): Boolean {
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        if (bytes.all { it.toInt() == 0 }) return true // ::/128 unspecified
        if (b0 == 0xFF) return true                    // ff00::/8 multicast
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true // fe80::/10 link-local
        if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return true // fec0::/10 deprecated site-local
        return false
    }

    private fun isIpv4CompatibleBytes(bytes: ByteArray): Boolean =
        (0..11).all { bytes[it].toInt() == 0 } &&
            ((bytes[12].toInt() != 0) || (bytes[13].toInt() != 0) || (bytes[14].toInt() != 0))

    private fun isNat64Bytes(bytes: ByteArray): Boolean =
        (bytes[0].toInt() and 0xFF) == 0x00 &&
            (bytes[1].toInt() and 0xFF) == 0x64 &&
            (bytes[2].toInt() and 0xFF) == 0xFF &&
            (bytes[3].toInt() and 0xFF) == 0x9B &&
            (4..11).all { bytes[it].toInt() == 0 }

    /**
     * Detects IPv4-mapped (::ffff:0:0/96), IPv4-compatible (::/96 non-loopback),
     * and well-known NAT64 (64:ff9b::/96) IPv6 addresses, returning the 4-byte IPv4 offset (12),
     * or -1 if none of these embeddings apply.
     */
    private fun embeddedIpv4Offset(bytes: ByteArray): Int {
        val isIpv4Mapped = (0..9).all { bytes[it].toInt() == 0 } &&
            (bytes[10].toInt() and 0xFF) == 0xFF &&
            (bytes[11].toInt() and 0xFF) == 0xFF
        if (isIpv4Mapped) return 12
        if (isIpv4CompatibleBytes(bytes)) return 12
        if (isNat64Bytes(bytes)) return 12
        return -1
    }

    private fun looksLikeMalformedOrNonCanonicalIp(bareHost: String): Boolean {
        if (bareHost.contains(':')) {
            return parseIpv6BytesOrNull(bareHost) == null
        }
        val labels = bareHost.split('.')
        if (labels.isEmpty() || labels.any { it.isEmpty() }) return true
        if (labels.all { NUMERIC_LABEL_REGEX.matches(it) }) {
            return parseCanonicalIpv4BytesOrNull(bareHost) == null
        }
        return false
    }

    private fun parseIpLiteralOrNull(bareHost: String): InetAddress? {
        val bytes = when {
            bareHost.contains(':') -> parseIpv6BytesOrNull(bareHost)
            else -> parseCanonicalIpv4BytesOrNull(bareHost)
        } ?: return null
        return runCatching { InetAddress.getByAddress(bytes) }.getOrNull()
    }

    private fun parseCanonicalIpv4BytesOrNull(bareHost: String): ByteArray? {
        val parts = bareHost.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || (part.length > 1 && part.startsWith('0'))) return null
            if (!part.all { it in '0'..'9' }) return null
            val num = part.toIntOrNull() ?: return null
            if (num !in 0..255) return null
            out[i] = num.toByte()
        }
        return out
    }

    /**
     * Pure syntactic RFC 4291 IPv6 literal parser (never performs DNS resolution).
     */
    private fun parseIpv6BytesOrNull(bareHost: String): ByteArray? {
        if (!bareHost.contains(':') || !IPV6_CHAR_REGEX.matches(bareHost)) return null
        val doubleColonSplit = bareHost.split("::")
        if (doubleColonSplit.size > 2) return null

        val hasCompression = doubleColonSplit.size == 2
        val leftPart = doubleColonSplit[0]
        val rightPart = if (hasCompression) doubleColonSplit[1] else ""

        val leftGroups = if (leftPart.isEmpty()) emptyList() else leftPart.split(':')
        val rightGroupsRaw = if (rightPart.isEmpty()) emptyList() else rightPart.split(':')

        val hextets = mutableListOf<Int>()
        val tailHextets = mutableListOf<Int>()

        fun parseGroupList(
            groups: List<String>,
            dest: MutableList<Int>,
            allowTrailingIpv4: Boolean,
        ): Boolean {
            for (idx in groups.indices) {
                val token = groups[idx]
                if (token.isEmpty()) return false
                if (token.contains('.')) {
                    if (!allowTrailingIpv4 || idx != groups.lastIndex) return false
                    val v4 = parseCanonicalIpv4BytesOrNull(token) ?: return false
                    dest += ((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF)
                    dest += ((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF)
                } else {
                    if (token.length !in 1..4) return false
                    val value = token.toIntOrNull(16) ?: return false
                    if (value !in 0..0xFFFF) return false
                    dest += value
                }
            }
            return true
        }

        if (!parseGroupList(leftGroups, hextets, allowTrailingIpv4 = !hasCompression)) return null
        if (hasCompression && !parseGroupList(rightGroupsRaw, tailHextets, allowTrailingIpv4 = true)) return null

        val totalExplicit = hextets.size + tailHextets.size
        if (hasCompression) {
            if (totalExplicit >= 8) return null
        } else {
            if (totalExplicit != 8) return null
        }

        val zerosToInsert = 8 - totalExplicit
        val allHextets = ArrayList<Int>(8).apply {
            addAll(hextets)
            repeat(zerosToInsert) { add(0) }
            addAll(tailHextets)
        }
        val out = ByteArray(16)
        for (i in 0 until 8) {
            val h = allHextets[i]
            out[i * 2] = ((h ushr 8) and 0xFF).toByte()
            out[i * 2 + 1] = (h and 0xFF).toByte()
        }
        return out
    }
}
