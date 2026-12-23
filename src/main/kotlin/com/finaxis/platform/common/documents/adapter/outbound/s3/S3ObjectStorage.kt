package com.finaxis.platform.common.documents.adapter.outbound.s3

import com.finaxis.platform.common.documents.DocumentChecksumMode
import com.finaxis.platform.common.documents.DocumentProperties
import com.finaxis.platform.common.documents.ObjectStorage
import com.finaxis.platform.common.documents.ObjectStorageException
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.core.sync.ResponseTransformer
import software.amazon.awssdk.http.AbortableInputStream
import software.amazon.awssdk.http.apache5.Apache5HttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.S3Exception
import java.io.IOException
import java.net.URI

/** The [ObjectStorage] on any S3-compatible store, over one bucket. */
class S3ObjectStorage(
    private val client: S3Client,
    private val bucket: String,
) : ObjectStorage {
    override fun put(
        key: String,
        content: ByteArray,
    ) {
        call {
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
        call {
            try {
                // Read inside the call, so apiCallTimeout bounds the body too.
                client.getObject(
                    { it.bucket(bucket).key(key) },
                    ResponseTransformer { _, body -> readAtMost(body, limit) },
                )
            } catch (ignored: NoSuchKeyException) {
                null
            }
        }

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
        call {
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

    /**
     * The message is the class name only, and only the message is ever logged or returned: an SDK
     * failure's own text can name the endpoint and the request.
     */
    private fun <T> call(block: () -> T): T =
        try {
            block()
        } catch (ex: SdkException) {
            throw ObjectStorageException(ex.javaClass.name, ex)
        } catch (ex: IOException) {
            throw ObjectStorageException(ex.javaClass.name, ex)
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

    /** The storage port over that client. */
    @Bean
    fun objectStorage(
        documentS3Client: S3Client,
        properties: DocumentProperties,
    ): ObjectStorage = S3ObjectStorage(documentS3Client, properties.bucket)
}
