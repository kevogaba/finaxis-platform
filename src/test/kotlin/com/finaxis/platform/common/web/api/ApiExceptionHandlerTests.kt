package com.finaxis.platform.common.web.api

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.application.ServiceUnavailableException
import com.finaxis.platform.common.datakeys.DataKeyUnwrapException
import com.finaxis.platform.common.datakeys.DataKeyWrapException
import com.finaxis.platform.common.datakeys.KeyEncryptionKeyUnavailableException
import com.finaxis.platform.common.datakeys.MalformedTenantCiphertextException
import com.finaxis.platform.common.datakeys.TenantDataContextException
import com.finaxis.platform.common.datakeys.TenantDataDecryptionException
import com.finaxis.platform.common.datakeys.TenantDataKeyDestroyedException
import com.finaxis.platform.common.datakeys.TenantDataKeyMissingException
import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.ConstraintViolation
import jakarta.validation.ConstraintViolationException
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.slf4j.LoggerFactory
import org.springframework.core.MethodParameter
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpInputMessage
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.HttpMediaTypeNotSupportedException
import org.springframework.web.accept.InvalidApiVersionException
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.servlet.resource.NoResourceFoundException
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Verifies every MVC error family has the same safe RFC 9457 representation. */
class ApiExceptionHandlerTests {
    private val handler = ApiExceptionHandler(ApiProblemFactory())

    @Test
    fun `something the request needs being down is a 503 that says when to retry`() {
        val waits =
            mapOf(
                ServiceUnavailableException.DEFAULT_RETRY_AFTER to "10",
                Duration.ofMinutes(2) to "120",
                Duration.ofMillis(200) to "1",
            )

        waits.forEach { (wait, header) ->
            val failure = ServiceUnavailableException("a.unavailable", "Not now.", wait)

            val response = handler.application(failure, request())

            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.statusCode)
            assertEquals(header, response.headers.getFirst(HttpHeaders.RETRY_AFTER))
            assertProblem(response.body!!, 503, "a.unavailable", "Not now.")
        }
    }

    @Test
    fun `a data key the key configuration cannot serve is a 409 with no key detail`() {
        val failures =
            listOf(
                KeyEncryptionKeyUnavailableException("config:kek-secret"),
                DataKeyWrapException(),
                DataKeyUnwrapException(),
                TenantDataKeyMissingException("version-secret is not stored"),
            )

        failures.forEach { failure ->
            val response = handler.dataKeyUnavailable(failure, request())

            assertProblem(
                response.body!!,
                409,
                "data_keys.unavailable",
                "A tenant data key cannot be used under the current key configuration.",
            )
            assertFalse(response.body!!.detail.contains("secret"))
        }
    }

    @Test
    fun `an unreadable stored envelope is a 409 with neither its message nor its tenant`() {
        val organisationId = "org-7f3c9a1e-secret-id"
        val failures =
            listOf(
                TenantDataDecryptionException("envelope for $organisationId did not authenticate"),
                TenantDataKeyDestroyedException("version of $organisationId is destroyed"),
                MalformedTenantCiphertextException("ciphertext of $organisationId is malformed"),
            )

        failures.forEach { failure ->
            val response = handler.dataKeyUnavailable(failure, request())

            assertProblem(
                response.body!!,
                409,
                "data_keys.unavailable",
                "A tenant data key cannot be used under the current key configuration.",
            )
            val rendered = response.body!!.toString()
            assertFalse(rendered.contains(organisationId))
            assertFalse(rendered.contains(failure.message!!))
        }
    }

    @Test
    fun `every unreadable envelope is a registered data key conflict, a context failure is not`() {
        val mapped =
            ApiExceptionHandler::class.java
                .getMethod(
                    "dataKeyUnavailable",
                    RuntimeException::class.java,
                    HttpServletRequest::class.java,
                ).getAnnotation(ExceptionHandler::class.java)
                .value
                .toList()

        assertFalse(TenantDataContextException::class in mapped)
        assertTrue(TenantDataDecryptionException::class in mapped)
        assertTrue(TenantDataKeyDestroyedException::class in mapped)
        assertTrue(MalformedTenantCiphertextException::class in mapped)
    }

    @Test
    fun `a data key failure is logged once at error by class and frames, never by message`() {
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        val logger = LoggerFactory.getLogger(ApiExceptionHandler::class.java) as Logger
        logger.addAppender(appender)
        try {
            handler.dataKeyUnavailable(
                KeyEncryptionKeyUnavailableException("config:kek-secret"),
                request(),
            )
        } finally {
            logger.detachAppender(appender)
        }

        val event = appender.list.single { it.level == Level.ERROR }
        assertEquals(1, appender.list.count { it.level == Level.ERROR })
        assertTrue(
            event.formattedMessage.contains(KeyEncryptionKeyUnavailableException::class.java.name),
        )
        assertTrue(event.formattedMessage.contains("/api/v1/tenants"))
        assertNull(event.throwableProxy)
        assertFalse(event.formattedMessage.contains("kek-secret"))
    }

    @Test
    fun `maps malformed JSON without exposing parser details`() {
        val response =
            handler.invalidJson(
                HttpMessageNotReadableException(
                    "parser: secret",
                    mock(HttpInputMessage::class.java),
                ),
                request(),
            )

        assertProblem(response.body!!, 400, "invalid_json", "Malformed request body.")
        assertFalse(response.body!!.detail.contains("secret"))
    }

    @Test
    fun `an api version the framework refuses is a 400 that does not echo it`() {
        val response =
            handler.unsupportedApiVersion(InvalidApiVersionException("v2-secret"), request())

        assertProblem(
            response.body!!,
            400,
            "unsupported_api_version",
            "The requested API version is not supported.",
        )
        assertFalse(response.body!!.detail.contains("secret"))
    }

    @Test
    fun `maps validation errors with bounded field violations`() {
        @Suppress("UNCHECKED_CAST")
        val tenantCode = mock(ConstraintViolation::class.java) as ConstraintViolation<Any>

        @Suppress("UNCHECKED_CAST")
        val name = mock(ConstraintViolation::class.java) as ConstraintViolation<Any>
        val tenantCodePath = mock(jakarta.validation.Path::class.java)
        val namePath = mock(jakarta.validation.Path::class.java)
        `when`(tenantCode.propertyPath).thenReturn(tenantCodePath)
        `when`(tenantCodePath.toString()).thenReturn("request.tenantCode")
        `when`(tenantCode.message).thenReturn("must not be blank")
        `when`(name.propertyPath).thenReturn(namePath)
        `when`(namePath.toString()).thenReturn("request.name")
        `when`(name.message).thenReturn("must not be blank")

        val response =
            handler.constraintViolation(
                ConstraintViolationException(setOf(tenantCode, name)),
                request(),
            )

        assertProblem(
            response.body!!,
            400,
            "validation_failed",
            "One or more request fields are invalid.",
            violationCount = 2,
        )
        assertEquals(2, response.body!!.violations?.size)
        assertEquals(
            setOf("tenant_code", "name"),
            response.body!!
                .violations
                ?.map { it.field }
                ?.toSet(),
        )
    }

    @Test
    fun `maps invalid query parameter without returning its rejected value`() {
        val response =
            handler.typeMismatch(
                MethodArgumentTypeMismatchException(
                    "secret-value",
                    Int::class.java,
                    "page",
                    MethodParameter(
                        ApiExceptionHandlerTests::class.java.getDeclaredMethod(
                            "dummyPageMethod",
                            Int::class.javaPrimitiveType,
                        ),
                        0,
                    ),
                    null,
                ),
                request(),
            )

        assertProblem(
            response.body!!,
            400,
            "invalid_parameter",
            "One or more request parameters are invalid.",
            violationCount = 1,
        )
        assertFalse(response.body!!.detail.contains("secret-value"))
    }

    @Test
    fun `maps an invalid page request without a parameter to a bare invalid_parameter problem`() {
        val response = handler.invalidPageRequest(InvalidPageRequestException(), request())

        assertEquals(HttpStatus.BAD_REQUEST, response.statusCode)
        assertProblem(
            response.body!!,
            400,
            "invalid_parameter",
            "One or more request parameters are invalid.",
        )
    }

    @Test
    fun `maps an invalid sort parameter to a violation naming it without echoing the value`() {
        val response =
            handler.invalidPageRequest(
                InvalidPageRequestException("sort_by", "Sort field must be one of: a, b."),
                request(),
            )

        assertEquals(HttpStatus.BAD_REQUEST, response.statusCode)
        assertProblem(
            response.body!!,
            400,
            "invalid_parameter",
            "One or more request parameters are invalid.",
            violationCount = 1,
        )
        val violation = response.body!!.violations!!.single()
        assertEquals("sort_by", violation.field)
        assertEquals("invalid_parameter", violation.code)
        assertEquals("Sort field must be one of: a, b.", violation.message)
    }

    @Test
    fun `maps missing request parameters and missing routes to safe problem responses`() {
        val missingParameter =
            handler.missingParameter(
                MissingServletRequestParameterException("org_id", "UUID"),
                request(),
            )
        val missingRoute =
            handler.noResourceFound(
                NoResourceFoundException(HttpMethod.GET, "/api/v1/missing", "No resource"),
                request(),
            )

        assertProblem(
            missingParameter.body!!,
            400,
            "missing_parameter",
            "A required request parameter is missing.",
            violationCount = 1,
        )
        assertEquals(
            "org_id",
            missingParameter.body!!
                .violations!!
                .single()
                .field,
        )
        assertProblem(
            missingRoute.body!!,
            404,
            "resource_not_found",
            "The requested resource was not found.",
        )
    }

    @Test
    fun `problem responses declare RFC problem json media type`() {
        val response =
            handler.invalidJson(
                HttpMessageNotReadableException("bad", mock(HttpInputMessage::class.java)),
                request(),
            )

        assertEquals(MediaType.APPLICATION_PROBLEM_JSON, response.headers.contentType)
    }

    @Test
    fun `maps missing tenant context to a safe forbidden problem`() {
        val response =
            handler.application(
                ForbiddenOperationException(
                    "missing_tenant_context",
                    "An active tenant context is required.",
                ),
                request(),
            )

        assertProblem(
            response.body!!,
            403,
            "missing_tenant_context",
            "An active tenant context is required.",
        )
    }

    @Test
    fun `maps access denial without permission details`() {
        val response =
            handler.application(
                ForbiddenOperationException(
                    "forbidden",
                    "You are not permitted to perform this action.",
                ),
                request(),
            )

        assertProblem(
            response.body!!,
            403,
            "forbidden",
            "You are not permitted to perform this action.",
        )
    }

    @Test
    fun `maps Spring Security access denial without authority details`() {
        val response =
            handler.accessDenied(
                org.springframework.security.access.AccessDeniedException(
                    "missing internal.permission",
                ),
                request(),
            )

        assertProblem(
            response.body!!,
            403,
            "forbidden",
            "You are not permitted to perform this action.",
        )
        assertFalse(response.body!!.detail.contains("internal.permission"))
    }

    @Test
    fun `maps resource not found and conflicts with safe typed errors`() {
        val notFound =
            handler.application(
                ResourceNotFoundException(
                    "resource_not_found",
                    "The requested resource was not found.",
                ),
                request(),
            )
        val conflict =
            handler.application(
                ConflictException(
                    "conflict",
                    "The request conflicts with the current resource state.",
                ),
                request(),
            )

        assertProblem(
            notFound.body!!,
            404,
            "resource_not_found",
            "The requested resource was not found.",
        )
        assertProblem(
            conflict.body!!,
            409,
            "conflict",
            "The request conflicts with the current resource state.",
        )
    }

    @Test
    fun `maps unsupported media type and unexpected errors safely`() {
        val unsupported =
            handler.unsupportedMediaType(
                HttpMediaTypeNotSupportedException("application/xml"),
                request(),
            )
        val unexpected =
            handler.unexpected(IllegalStateException("SQL password=secret"), request())

        assertProblem(
            unsupported.body!!,
            415,
            "unsupported_media_type",
            "The request media type is not supported.",
        )
        assertProblem(unexpected.body!!, 500, "internal_error", "An unexpected error occurred.")
        assertFalse(unexpected.body!!.detail.contains("secret"))
    }

    @Test
    fun `unsupported method on existing route returns method not allowed problem`() {
        val response =
            MockMvcBuilders
                .standaloneSetup(MethodOnlyController())
                .setControllerAdvice(handler)
                .setMessageConverters(JacksonJsonHttpMessageConverter(ApiJsonCodec().mapper))
                .build()
                .perform(
                    put("/api/v1/tenant/business-date")
                        .header("X-Request-Id", "request-123"),
                ).andExpect(status().isMethodNotAllowed)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andReturn()
                .response

        assertEquals(405, response.status)
        assertEquals("GET", response.getHeader("Allow"))
        assertTrue(
            response.contentAsString.contains(
                "\"type\":\"urn:finaxis:problem:method_not_allowed\"",
            ),
        )
        assertTrue(response.contentAsString.contains("\"title\":\"Method Not Allowed\""))
        assertTrue(response.contentAsString.contains("\"status\":405"))
        assertTrue(response.contentAsString.contains("\"code\":\"method_not_allowed\""))
        assertTrue(response.contentAsString.contains("\"request_id\":\"request-123\""))
        assertFalse(response.contentAsString.contains("internal_error"))
    }

    @Test
    fun `an unexpected failure is logged by class and frames, never by message`() {
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        val logger = LoggerFactory.getLogger(ApiExceptionHandler::class.java) as Logger
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            val response =
                MockMvcBuilders
                    .standaloneSetup(LeakyController())
                    .setControllerAdvice(handler)
                    .setMessageConverters(JacksonJsonHttpMessageConverter(ApiJsonCodec().mapper))
                    .build()
                    .perform(get("/api/v1/leaky/unexpected"))
                    .andExpect(status().isInternalServerError)
                    .andReturn()
                    .response
            assertFalse(response.contentAsString.contains(LEAKED_EMAIL))
            assertFalse(response.contentAsString.contains(LEAKED_SQL))
            assertTrue(response.contentAsString.contains("\"code\":\"internal_error\""))
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
        }

        assertTrue(appender.list.isNotEmpty())
        val error = appender.list.single { it.level == Level.ERROR }
        assertNull(error.throwableProxy)
        assertTrue(error.formattedMessage.contains("/api/v1/leaky/unexpected"))
        assertTrue(
            error.formattedMessage.contains("exceptionClass=java.lang.IllegalStateException"),
        )
        assertTrue(error.formattedMessage.contains("Caused by: java.lang.RuntimeException"))
        assertTrue(error.formattedMessage.contains("\tat ${LeakyController::class.java.name}."))
        appender.list.forEach {
            assertNull(it.throwableProxy)
            assertFalse(it.formattedMessage.contains(LEAKED_EMAIL))
            assertFalse(it.formattedMessage.contains(LEAKED_SQL))
        }
    }

    @Test
    fun `a handled failure is debug logged without its message or throwable`() {
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        val logger = LoggerFactory.getLogger(ApiExceptionHandler::class.java) as Logger
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            handler.application(ConflictException(safeDetail = "safe", cause = leaky()), request())
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
        }

        val event = appender.list.single()
        assertEquals(Level.DEBUG, event.level)
        assertNull(event.throwableProxy)
        assertTrue(event.formattedMessage.contains("code=conflict"))
        assertFalse(event.formattedMessage.contains(LEAKED_EMAIL))
        assertFalse(event.formattedMessage.contains(LEAKED_SQL))
    }

    private fun leaky(): Throwable =
        IllegalStateException(
            "$LEAKED_SQL ($LEAKED_EMAIL)",
            RuntimeException("cause $LEAKED_EMAIL $LEAKED_SQL"),
        )

    private fun request(): MockHttpServletRequest =
        MockHttpServletRequest("POST", "/api/v1/tenants").apply {
            addHeader("X-Request-Id", "request-123")
        }

    @RestController
    private class LeakyController {
        @GetMapping("/api/v1/leaky/unexpected")
        fun unexpected(): Map<String, String> =
            throw IllegalStateException(
                "$LEAKED_SQL ($LEAKED_EMAIL)",
                RuntimeException("cause $LEAKED_EMAIL $LEAKED_SQL"),
            )
    }

    @RestController
    private class MethodOnlyController {
        @GetMapping("/api/v1/tenant/business-date")
        fun currentBusinessDate(): Map<String, String> = mapOf("business_date" to "25-07-2026")
    }

    private companion object {
        const val LEAKED_EMAIL = "jane.doe@acme.test"
        const val LEAKED_SQL = "insert into user_account (email) values"
    }

    @Suppress("unused")
    private fun dummyPageMethod(page: Int) = page

    private fun assertProblem(
        problem: ApiProblem,
        status: Int,
        code: String,
        detail: String,
        violationCount: Int? = null,
    ) {
        assertEquals("urn:finaxis:problem:$code", problem.type)
        assertEquals(HttpStatus.valueOf(status).reasonPhrase, problem.title)
        assertEquals(status, problem.status)
        assertEquals(detail, problem.detail)
        assertEquals("/api/v1/tenants", problem.instance)
        assertEquals(code, problem.code)
        assertEquals("request-123", problem.requestId)
        if (violationCount != null) {
            assertEquals(violationCount, problem.violations?.size)
        } else {
            assertNull(problem.violations)
        }
    }
}
