package com.finaxis.platform.common.documents.adapter.outbound.s3

import com.finaxis.platform.common.documents.DocumentChecksumMode
import com.finaxis.platform.common.documents.DocumentProperties
import com.finaxis.platform.common.documents.ObjectStorage
import com.finaxis.platform.common.integration.ExternalIntegration
import io.github.resilience4j.bulkhead.BulkheadRegistry
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.cloud.client.circuitbreaker.CircuitBreakerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.core.sync.ResponseTransformer
import software.amazon.awssdk.http.AbortableInputStream
import software.amazon.awssdk.http.apache5.Apache5HttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.S3Exception
import java.net.URI
import java.util.Optional

/**
 * The [ObjectStorage] on any S3-compatible store, over one bucket. [writes] and [reads] guard the
 * calls in each direction: they share the store's circuit but not their limit on concurrent calls,
 * so slow downloads take no place from uploads.
 */
class S3ObjectStorage(
    private val client: S3Client,
    private val bucket: String,
    private val writes: ExternalIntegration,
    private val reads: ExternalIntegration,
) : ObjectStorage {
    override fun put(
        key: String,
        content: ByteArray,
    ) {
        writes.call {
            client.putObject(
                { it.bucket(bucket).key(key).contentType(CONTENT_TYPE) },
                RequestBody.fromBytes(content),
            )
        }
    }

    override fun get(
        key: String,
        limit: Int,
    ): ByteArray? =
        reads
            .call {
                try {
                    // Read inside the call, so apiCallTimeout bounds the body too.
                    Optional.of(
                        client.getObject(
                            { it.bucket(bucket).key(key) },
                            ResponseTransformer { _, body -> readAtMost(body, limit) },
                        ),
                    )
                } catch (ignored: NoSuchKeyException) {
                    Optional.empty()
                }
            }.orElse(null)

    /**
     * At most [limit] bytes of [body]. When `apiCallTimeout` passes, the SDK aborts the request,
     * which closes the socket under this read; one stalled read is bounded by the socket timeout.
     */
    private fun readAtMost(
        body: AbortableInputStream,
        limit: Int,
    ): ByteArray {
        val bytes = body.readNBytes(limit)
        // An over-long object is not drained: the connection is dropped.
        if (bytes.size == limit) body.abort()
        return bytes
    }

    override fun delete(key: String) {
        writes.call {
            try {
                client.deleteObject { it.bucket(bucket).key(key) }
            } catch (ex: S3Exception) {
                // Some stores answer a missing object with 404 NoSuchKey instead of success.
                if (ex.statusCode() != NOT_FOUND || ex.awsErrorDetails()?.errorCode() != NO_KEY) {
                    throw ex
                }
            }
        }
    }

    private companion object {
        const val CONTENT_TYPE = "application/octet-stream"
        const val NOT_FOUND = 404
        const val NO_KEY = "NoSuchKey"
    }
}

/**
 * Builds the S3 client from `finaxis.documents.*`. A bean, not properties: no Spring Boot property
 * configures an AWS SDK client, and Spring Cloud AWS is not a dependency. Building it dials
 * nothing, so a store that is down does not stop a start.
 */
@Configuration(proxyBeanMethods = false)
class S3ObjectStorageConfiguration {
    /** The client, closed with the context. */
    @Bean
    fun documentS3Client(properties: DocumentProperties): S3Client {
        val (request, response) =
            when (properties.checksumMode) {
                DocumentChecksumMode.WHEN_REQUIRED -> {
                    RequestChecksumCalculation.WHEN_REQUIRED to
                        ResponseChecksumValidation.WHEN_REQUIRED
                }

                DocumentChecksumMode.WHEN_SUPPORTED -> {
                    RequestChecksumCalculation.WHEN_SUPPORTED to
                        ResponseChecksumValidation.WHEN_SUPPORTED
                }
            }
        return S3Client
            .builder()
            .endpointOverride(URI.create(properties.endpoint))
            .region(Region.of(properties.region))
            .forcePathStyle(properties.pathStyle)
            .requestChecksumCalculation(request)
            .responseChecksumValidation(response)
            .credentialsProvider(
                StaticCredentialsProvider.create(
                    AwsBasicCredentials.create(properties.accessKey, properties.secretKey),
                ),
            ).httpClientBuilder(
                Apache5HttpClient
                    .builder()
                    .connectionTimeout(properties.connectTimeout)
                    .socketTimeout(properties.socketTimeout),
            ).overrideConfiguration {
                it
                    // One attempt: only the job engine retries (ADR 0063, decision 8).
                    .retryStrategy(AwsRetryStrategy.doNotRetry())
                    .apiCallAttemptTimeout(properties.apiCallAttemptTimeout)
                    .apiCallTimeout(properties.apiCallTimeout)
            }.build()
    }

    /** The storage port over that client, guarded as the integration `documentStore`. */
    @Bean
    fun objectStorage(
        documentS3Client: S3Client,
        properties: DocumentProperties,
        breakers: CircuitBreakerFactory<*, *>,
        bulkheads: BulkheadRegistry,
        registry: MeterRegistry,
    ): ObjectStorage {
        fun limitedBy(bulkhead: String) =
            ExternalIntegration(
                INTEGRATION,
                breakers,
                bulkheads.bulkhead(bulkhead),
                registry,
                S3Failures::classify,
            )
        return S3ObjectStorage(
            documentS3Client,
            properties.bucket,
            writes = limitedBy("documentUpload"),
            reads = limitedBy("documentDownload"),
        )
    }

    private companion object {
        const val INTEGRATION = "documentStore"
    }
}
