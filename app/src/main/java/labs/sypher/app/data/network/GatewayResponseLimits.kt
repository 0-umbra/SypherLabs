package labs.sypher.app.data.network

/**
 * Hard response-size, pagination, and streaming buffer limits protecting against oversized
 * JSON payloads, unbounded pagination loops, unbounded HTTP error bodies, and infinite or
 * malformed SSE streams.
 */
data class GatewayResponseLimits(
    val maxModelCatalogBytes: Long = DEFAULT_MAX_MODEL_CATALOG_BYTES,
    val maxChatCompletionBytes: Long = DEFAULT_MAX_CHAT_COMPLETION_BYTES,
    val maxErrorBodyBytes: Long = DEFAULT_MAX_ERROR_BODY_BYTES,
    val maxSseLineBytes: Int = DEFAULT_MAX_SSE_LINE_BYTES,
    val maxSseEventBytes: Int = DEFAULT_MAX_SSE_EVENT_BYTES,
    val maxSseAccumulatedBytes: Int = DEFAULT_MAX_SSE_ACCUMULATED_BYTES,
    val maxSseStreamBytes: Long = DEFAULT_MAX_SSE_STREAM_BYTES,
    val maxModelCatalogTotalBytes: Long = DEFAULT_MAX_MODEL_CATALOG_TOTAL_BYTES,
    val maxModelCatalogPages: Int = DEFAULT_MAX_MODEL_CATALOG_PAGES,
) {
    init {
        require(maxModelCatalogBytes > 0L) { "maxModelCatalogBytes must be positive." }
        require(maxModelCatalogTotalBytes > 0L) { "maxModelCatalogTotalBytes must be positive." }
        require(maxModelCatalogPages > 0) { "maxModelCatalogPages must be positive." }
        require(maxChatCompletionBytes > 0L) { "maxChatCompletionBytes must be positive." }
        require(maxErrorBodyBytes > 0L) { "maxErrorBodyBytes must be positive." }
        require(maxSseLineBytes > 0) { "maxSseLineBytes must be positive." }
        require(maxSseEventBytes > 0) { "maxSseEventBytes must be positive." }
        require(maxSseAccumulatedBytes > 0) { "maxSseAccumulatedBytes must be positive." }
        require(maxSseStreamBytes > 0L) { "maxSseStreamBytes must be positive." }
    }

    companion object {
        const val DEFAULT_MAX_MODEL_CATALOG_BYTES: Long = 2L * 1024L * 1024L       // 2 MiB per page
        const val DEFAULT_MAX_MODEL_CATALOG_TOTAL_BYTES: Long = 4L * 1024L * 1024L // 4 MiB total across pages
        const val DEFAULT_MAX_MODEL_CATALOG_PAGES: Int = 20                        // max catalog pages per fetch
        const val DEFAULT_MAX_CHAT_COMPLETION_BYTES: Long = 1L * 1024L * 1024L     // 1 MiB
        const val DEFAULT_MAX_ERROR_BODY_BYTES: Long = 64L * 1024L                 // 64 KiB
        const val DEFAULT_MAX_SSE_LINE_BYTES: Int = 64 * 1024                      // 64 KiB
        const val DEFAULT_MAX_SSE_EVENT_BYTES: Int = 256 * 1024                    // 256 KiB
        const val DEFAULT_MAX_SSE_ACCUMULATED_BYTES: Int = 1024 * 1024             // 1 MiB
        const val DEFAULT_MAX_SSE_STREAM_BYTES: Long = 4L * 1024L * 1024L          // 4 MiB
    }
}
