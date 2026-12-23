package com.finaxis.platform.common.documents

import org.springframework.boot.context.properties.ConfigurationProperties
import java.net.URI
import java.time.Duration

/** When the SDK adds or checks an S3 data-integrity checksum. */
enum class DocumentChecksumMode {
    /** Only where the protocol requires one: what most S3-compatible stores accept. */
    WHEN_REQUIRED,

    /** Wherever the operation supports one (the SDK's own default, for stores that accept it). */
    WHEN_SUPPORTED,
}

/**
 * The document store's settings (#535, ADR 0062 P2): an S3-compatible endpoint, its bucket and
 * credentials, and the bounds of uploads and purges. The endpoint, region, bucket and keys have
 * **no default in the `production` profile** (`application-production.yaml` names the variables and
 * nothing after them), so a production start without one fails fast; the shared `application.yaml`
 * names the local SeaweedFS of `compose.yaml`.
 */
@ConfigurationProperties(prefix = "finaxis.documents")
data class DocumentProperties(
    val endpoint: String,
    val region: String,
    val bucket: String,
    val accessKey: String,
    val secretKey: String,
    val pathStyle: Boolean = true,
    val checksumMode: DocumentChecksumMode = DocumentChecksumMode.WHEN_REQUIRED,
    val connectTimeout: Duration = DEFAULT_CONNECT_TIMEOUT,
    val socketTimeout: Duration = DEFAULT_ATTEMPT_TIMEOUT,
    val apiCallAttemptTimeout: Duration = DEFAULT_ATTEMPT_TIMEOUT,
    val apiCallTimeout: Duration = DEFAULT_CALL_TIMEOUT,
    val maxConcurrentUploads: Int = DEFAULT_MAX_CONCURRENT_UPLOADS,
    val purge: Purge = Purge(),
) {
    /** When the purge job runs, how old an abandoned upload must be, and its rows per run. */
    data class Purge(
        val schedule: String = "0 35 * * * *",
        val pendingAge: Duration = Duration.ofHours(1),
        val batchSize: Int = 100,
    ) {
        init {
            require(schedule.isNotBlank()) { "finaxis.documents.purge.schedule must not be blank" }
            require(pendingAge >= Duration.ofHours(1)) {
                "finaxis.documents.purge.pending-age must be at least 1h, so no upload is in flight"
            }
            require(batchSize in 1..MAXIMUM_BATCH) {
                "finaxis.documents.purge.batch-size must be 1 to $MAXIMUM_BATCH"
            }
        }

        private companion object {
            const val MAXIMUM_BATCH = 1000
        }
    }

    init {
        requireConfigured(endpoint, "endpoint")
        requireConfigured(region, "region")
        requireConfigured(bucket, "bucket")
        requireConfigured(accessKey, "access-key")
        requireConfigured(secretKey, "secret-key")
        val uri = runCatching { URI(endpoint) }.getOrNull()
        require(uri != null && uri.scheme in setOf("http", "https") && uri.host != null) {
            "finaxis.documents.endpoint must be an http or https URL"
        }
        require(maxConcurrentUploads >= 1) {
            "finaxis.documents.max-concurrent-uploads must be at least 1"
        }
        listOf(connectTimeout, socketTimeout, apiCallAttemptTimeout, apiCallTimeout).forEach {
            require(it > Duration.ZERO) { "finaxis.documents timeouts must be positive" }
        }
    }

    /** Never shows the credentials. */
    override fun toString(): String =
        "DocumentProperties(endpoint=$endpoint, region=$region, bucket=$bucket, " +
            "accessKey=[redacted], secretKey=[redacted], pathStyle=$pathStyle, " +
            "checksumMode=$checksumMode, maxConcurrentUploads=$maxConcurrentUploads, purge=$purge)"

    /** The shipped bounds. */
    companion object {
        private val DEFAULT_CONNECT_TIMEOUT: Duration = Duration.ofSeconds(2)
        private val DEFAULT_ATTEMPT_TIMEOUT: Duration = Duration.ofSeconds(10)
        private val DEFAULT_CALL_TIMEOUT: Duration = Duration.ofSeconds(15)

        /** Uploads in flight at once, each of which holds two pool connections. */
        const val DEFAULT_MAX_CONCURRENT_UPLOADS = 4

        /** Refuses a blank value or one that is still an unresolved placeholder, never echoed. */
        private fun requireConfigured(
            value: String,
            field: String,
        ) {
            val unresolved = value.length >= 2 && value[0] == '$' && value[1] == '{'
            require(value.isNotBlank() && !unresolved) {
                "finaxis.documents.$field must be configured"
            }
        }
    }
}
