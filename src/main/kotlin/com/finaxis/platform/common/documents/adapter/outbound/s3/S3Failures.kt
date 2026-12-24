package com.finaxis.platform.common.documents.adapter.outbound.s3

import com.finaxis.platform.common.documents.ObjectStorageException
import com.finaxis.platform.common.integration.IntegrationFailureKind
import com.finaxis.platform.common.integration.retryAfter
import software.amazon.awssdk.awscore.exception.AwsServiceException
import java.time.Duration

/** Turns a failed call to the store into a failure kind, by its status, code and type only. */
internal object S3Failures {
    private const val UNAUTHORIZED = 401
    private const val FORBIDDEN = 403
    private const val TOO_MANY_REQUESTS = 429
    private const val SERVICE_UNAVAILABLE = 503
    private val REDIRECTS = 300..399
    private val CLIENT_ERRORS = 400..499

    /** The bucket or region is wrong, whatever the status says. */
    private val WRONG_SETTINGS = setOf("NoSuchBucket", "AuthorizationHeaderMalformed")

    /**
     * Classifies [failure]. Its class name becomes the message, the only part ever logged: an SDK
     * failure's own text can name the endpoint and the request.
     */
    fun classify(failure: Throwable): ObjectStorageException {
        val answer = failure as? AwsServiceException
        val details = answer?.awsErrorDetails()
        val wait =
            retryAfter(
                details?.sdkHttpResponse()?.firstMatchingHeader("Retry-After")?.orElse(null),
            )
        return ObjectStorageException(
            kind =
                if (answer == null) {
                    IntegrationFailureKind.UNAVAILABLE
                } else {
                    kindOf(answer.statusCode(), details?.errorCode(), wait)
                },
            message = failure.javaClass.name,
            cause = failure,
            retryAfter = wait,
        )
    }

    private fun kindOf(
        status: Int,
        code: String?,
        wait: Duration?,
    ): IntegrationFailureKind =
        when {
            isRateLimit(status, code, wait) -> IntegrationFailureKind.RATE_LIMITED

            isMisconfigured(status, code) -> IntegrationFailureKind.MISCONFIGURED

            // The store gave up waiting for the body: the network's fault, not the request's.
            code == "RequestTimeout" -> IntegrationFailureKind.UNAVAILABLE

            status in CLIENT_ERRORS -> IntegrationFailureKind.REJECTED

            else -> IntegrationFailureKind.UNAVAILABLE
        }

    private fun isRateLimit(
        status: Int,
        code: String?,
        wait: Duration?,
    ): Boolean =
        status == TOO_MANY_REQUESTS ||
            (status == SERVICE_UNAVAILABLE && (code == "SlowDown" || wait != null))

    /** A redirect means that the endpoint or region is not the bucket's. */
    private fun isMisconfigured(
        status: Int,
        code: String?,
    ): Boolean =
        status == UNAUTHORIZED || status == FORBIDDEN || status in REDIRECTS ||
            code in WRONG_SETTINGS
}
