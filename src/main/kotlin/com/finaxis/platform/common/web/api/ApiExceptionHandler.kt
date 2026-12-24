package com.finaxis.platform.common.web.api

import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.ServiceUnavailableException
import com.finaxis.platform.common.audit.toMessageFreeStackTraceOrUnavailable
import com.finaxis.platform.common.datakeys.DataKeyUnwrapException
import com.finaxis.platform.common.datakeys.DataKeyWrapException
import com.finaxis.platform.common.datakeys.KeyEncryptionKeyUnavailableException
import com.finaxis.platform.common.datakeys.MalformedTenantCiphertextException
import com.finaxis.platform.common.datakeys.TenantDataDecryptionException
import com.finaxis.platform.common.datakeys.TenantDataKeyDestroyedException
import com.finaxis.platform.common.datakeys.TenantDataKeyMissingException
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.ConstraintViolationException
import org.slf4j.LoggerFactory
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.validation.FieldError
import org.springframework.web.HttpMediaTypeNotSupportedException
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.accept.InvalidApiVersionException
import org.springframework.web.accept.MissingApiVersionException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.method.annotation.HandlerMethodValidationException
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.servlet.resource.NoResourceFoundException

/** Central MVC mapping from framework and application errors to safe RFC 9457 problems. */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
class ApiExceptionHandler(
    private val problemFactory: ApiProblemFactory = ApiProblemFactory(),
    private val deniedAccessAuditor: DeniedAccessAuditor? = null,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    /** Maps safe, transport-neutral application failures. */
    @ExceptionHandler(ApplicationException::class)
    fun application(
        exception: ApplicationException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiProblem> {
        if (exception is ForbiddenOperationException) {
            deniedAccessAuditor?.applicationDenial(request, exception)
        }
        val problem = response(problemFactory.application(exception, request), exception)
        if (exception !is ServiceUnavailableException) return problem
        return ResponseEntity
            .status(problem.statusCode)
            .headers(problem.headers)
            .header(
                HttpHeaders.RETRY_AFTER,
                exception.retryAfter
                    .toSeconds()
                    .coerceAtLeast(1)
                    .toString(),
            ).body(problem.body)
    }

    /** Maps Spring Security authorization denials without leaking authority details. */
    @ExceptionHandler(org.springframework.security.access.AccessDeniedException::class)
    fun accessDenied(
        exception: org.springframework.security.access.AccessDeniedException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiProblem> {
        deniedAccessAuditor?.securityDenial(request, "forbidden")
        return response(
            problem(
                HttpStatus.FORBIDDEN,
                "forbidden",
                "You are not permitted to perform this action.",
                request,
            ),
            exception,
        )
    }

    /** Maps malformed request JSON without disclosing parser messages. */
    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun invalidJson(
        exception: HttpMessageNotReadableException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiProblem> =
        response(
            problem(HttpStatus.BAD_REQUEST, "invalid_json", "Malformed request body.", request),
            exception,
        )

    /** Maps body validation failures to safe field violations. */
    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun validation(
        exception: MethodArgumentNotValidException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiProblem> =
        response(
            problem(
                HttpStatus.BAD_REQUEST,
                "validation_failed",
                "One or more request fields are invalid.",
                request,
                exception.bindingResult.allErrors.map { error ->
                    ApiViolation(
                        field = publicFieldName((error as? FieldError)?.field ?: error.objectName),
                        code = error.code ?: "invalid",
                        message = error.defaultMessage ?: "Invalid value.",
                    )
                },
            ),
            exception,
        )

    /** Maps method and query validation failures to safe field violations. */
    @ExceptionHandler(ConstraintViolationException::class)
    fun constraintViolation(
        exception: ConstraintViolationException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiProblem> =
        response(
            problem(
                HttpStatus.BAD_REQUEST,
                "validation_failed",
                "One or more request fields are invalid.",
                request,
                exception.constraintViolations.map { violation ->
                    ApiViolation(
                        field =
                            publicFieldName(
                                violation.propertyPath.toString().substringAfterLast('.'),
                            ),
                        code = "invalid",
                        message = violation.message,
                    )
                },
            ),
            exception,
        )

    /** Maps method-level validation errors that Spring MVC raises before controller invocation. */
    @ExceptionHandler(HandlerMethodValidationException::class)
    fun methodValidation(
        exception: HandlerMethodValidationException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiProblem> =
        response(
            problem(
                HttpStatus.BAD_REQUEST,
                "validation_failed",
                "One or more request fields are invalid.",
                request,
            ),
            exception,
        )

    /** Maps type mismatches without returning rejected parameter values. */
    @ExceptionHandler(MethodArgumentTypeMismatchException::class)
    fun typeMismatch(
        exception: MethodArgumentTypeMismatchException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiProblem> =
        response(
            problem(
                HttpStatus.BAD_REQUEST,
                "invalid_parameter",
                "One or more request parameters are invalid.",
                request,
                listOf(
                    ApiViolation(
                        publicFieldName(exception.name),
                        "invalid_parameter",
                        "Invalid parameter value.",
                    ),
                ),
            ),
            exception,
        )

    /** Maps omitted required parameters without disclosing framework exception details. */
    @ExceptionHandler(MissingServletRequestParameterException::class)
    fun missingParameter(
        exception: MissingServletRequestParameterException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiProblem> =
        response(
            problem(
                HttpStatus.BAD_REQUEST,
                "missing_parameter",
                "A required request parameter is missing.",
                request,
                listOf(
                    ApiViolation(
                        publicFieldName(exception.parameterName),
                        "missing_parameter",
                        "Required parameter is missing.",
                    ),
                ),
            ),
            exception,
        )

    /** Maps invalid public pagination bounds to a safe client error. */
    @ExceptionHandler(InvalidPageRequestException::class)
    fun invalidPageRequest(
        exception: InvalidPageRequestException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiProblem> =
        response(
            problem(
                HttpStatus.BAD_REQUEST,
                "invalid_parameter",
                "One or more request parameters are invalid.",
                request,
                exception.parameter?.let { parameter ->
                    listOf(
                        ApiViolation(
                            parameter,
                            "invalid_parameter",
                            exception.message ?: "Invalid parameter value.",
                        ),
                    )
                },
            ),
            exception,
        )

    /**
     * Maps a tenant data key the configured key-encryption keys cannot serve to a `409` with a
     * generic detail (#505). That covers a KEK that is not configured, bytes that do not unwrap,
     * a wrap that fails, a write that raced a rotation (transient; retry), and a stored envelope
     * the codec cannot read: one that does not authenticate, names a destroyed version, or is not
     * an envelope this codec produced. `TenantDataContextException` is deliberately not mapped: a
     * missing scope inside a request is a programming error and stays a `500`.
     *
     * A racing write's `findActiveForShare` waits behind the rotation; once the rotation commits,
     * the old row is no longer `ACTIVE` and the new row lies outside the write's snapshot, so the
     * write gets null. The response and the log carry no key bytes, no KEK reference and no
     * exception message: the log line keeps the exception class and its message-free stack
     * frames, at `ERROR` so an operator sees the failure in production.
     */
    @ExceptionHandler(
        KeyEncryptionKeyUnavailableException::class,
        DataKeyWrapException::class,
        DataKeyUnwrapException::class,
        TenantDataKeyMissingException::class,
        TenantDataKeyDestroyedException::class,
        TenantDataDecryptionException::class,
        MalformedTenantCiphertextException::class,
    )
    fun dataKeyUnavailable(
        exception: RuntimeException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiProblem> {
        logger.error(
            "Tenant data key unavailable for {}: exceptionClass={}\n{}",
            request.requestURI,
            exception.javaClass.name,
            exception.toMessageFreeStackTraceOrUnavailable(),
        )
        return response(
            problem(
                HttpStatus.CONFLICT,
                "data_keys.unavailable",
                "A tenant data key cannot be used under the current key configuration.",
                request,
            ),
            exception,
        )
    }

    /** Maps missing static resources and unmapped API routes to the public not-found response. */
    @ExceptionHandler(NoResourceFoundException::class)
    fun noResourceFound(
        exception: NoResourceFoundException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiProblem> =
        response(
            problem(
                HttpStatus.NOT_FOUND,
                "resource_not_found",
                "The requested resource was not found.",
                request,
            ),
            exception,
        )

    /**
     * Maps a version Spring's native API versioning refuses (`/api/v2/...`, `/api/vX/...`, a path
     * with no usable version segment) to a 400. The version is not echoed: it is caller input.
     */
    @ExceptionHandler(InvalidApiVersionException::class)
    fun unsupportedApiVersion(
        exception: InvalidApiVersionException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiProblem> = response(unsupportedApiVersionProblem(request), exception)

    /** Maps a request that names no API version where one is required to a 400. */
    @ExceptionHandler(MissingApiVersionException::class)
    fun missingApiVersion(
        exception: MissingApiVersionException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiProblem> =
        response(
            problem(
                HttpStatus.BAD_REQUEST,
                "missing_api_version",
                "The request does not name an API version.",
                request,
            ),
            exception,
        )

    /** Maps an unsupported content type to the public problem representation. */
    @ExceptionHandler(HttpMediaTypeNotSupportedException::class)
    fun unsupportedMediaType(
        exception: HttpMediaTypeNotSupportedException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiProblem> =
        response(
            problem(
                HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "unsupported_media_type",
                "The request media type is not supported.",
                request,
            ),
            exception,
        )

    /**
     * Maps unsupported HTTP methods on existing routes to a public client error, with the `Allow`
     * header RFC 9110 section 15.5.6 requires on every 405.
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException::class)
    fun methodNotAllowed(
        exception: HttpRequestMethodNotSupportedException,
        request: HttpServletRequest,
    ): ResponseEntity<ApiProblem> {
        val refusal =
            response(
                problem(
                    HttpStatus.METHOD_NOT_ALLOWED,
                    "method_not_allowed",
                    "The request method is not supported.",
                    request,
                ),
                exception,
            )
        val allowed = exception.supportedHttpMethods.orEmpty()
        return if (allowed.isEmpty()) {
            refusal
        } else {
            ResponseEntity
                .status(refusal.statusCode)
                .headers(refusal.headers)
                .headers { it.allow = allowed }
                .body(refusal.body)
        }
    }

    /**
     * Maps unhandled failures. The server log keeps the exception class and its message-free stack
     * frames (never the throwable, whose message and causes' could carry an email or SQL).
     */
    @ExceptionHandler(Exception::class)
    fun unexpected(
        exception: Exception,
        request: HttpServletRequest,
    ): ResponseEntity<ApiProblem> {
        // The throwable is not passed to the logger: it would print its message and its causes',
        // which can carry an email, SQL parameters or identity-provider output.
        logger.error(
            "Unexpected API exception for {}: exceptionClass={}\n{}",
            request.requestURI,
            exception.javaClass.name,
            exception.toMessageFreeStackTraceOrUnavailable(),
        )
        return response(
            problem(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "internal_error",
                "An unexpected error occurred.",
                request,
            ),
            exception,
        )
    }

    private fun unsupportedApiVersionProblem(request: HttpServletRequest): ApiProblem =
        problem(
            HttpStatus.BAD_REQUEST,
            "unsupported_api_version",
            "The requested API version is not supported.",
            request,
        )

    private fun problem(
        status: HttpStatus,
        code: String,
        detail: String,
        request: HttpServletRequest,
        violations: List<ApiViolation>? = null,
    ): ApiProblem = problemFactory.problem(status, code, detail, request, violations)

    private fun response(
        problem: ApiProblem,
        exception: Exception,
    ): ResponseEntity<ApiProblem> {
        if (logger.isDebugEnabled) {
            logger.debug(
                "API problem code={} exceptionClass={}\n{}",
                problem.code,
                exception.javaClass.name,
                exception.toMessageFreeStackTraceOrUnavailable(),
            )
        }
        return ResponseEntity
            .status(
                problem.status,
            ).contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body(problem)
    }

    private fun publicFieldName(field: String): String =
        field.replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase()
}
