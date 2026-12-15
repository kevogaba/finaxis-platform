package com.finaxis.platform.common.web.api

import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.responses.ApiResponse
import io.swagger.v3.oas.models.responses.ApiResponses
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.web.method.HandlerMethod

/**
 * The opt-in conditional-request contract on a probe controller, with no Spring context: a route
 * is documented as conditional only when it carries the marker, and nothing else changes.
 */
class ConditionalRequestOpenApiConfigurationTests {
    private val customizer =
        ConditionalRequestOpenApiConfiguration()
            .conditionalRequestOperationCustomizer()

    @Suppress("UNUSED", "FunctionOnlyReturningConstant")
    private class Probe {
        @ConditionalGet
        fun cached(): String = "x"

        @ConditionalWrite
        fun guarded() = Unit

        @ConditionalWrite(required = true)
        fun mustGuard() = Unit

        fun plain(): String = "x"
    }

    private fun customise(method: String): Operation {
        val operation =
            Operation().responses(
                ApiResponses().addApiResponse("200", ApiResponse().description("ok")),
            )
        val handler = HandlerMethod(Probe(), Probe::class.java.getDeclaredMethod(method))
        return customizer.customize(operation, handler)
    }

    @Test
    fun `a conditional read gets If-None-Match, an ETag on its success and a bodiless 304`() {
        val operation = customise("cached")

        assertThat(operation.parameters.map { it.name }).containsExactly("If-None-Match")
        assertThat(operation.parameters.single().required).isFalse()
        assertThat(operation.responses["200"]!!.headers.keys).contains("ETag")
        val notModified = operation.responses["304"]!!
        assertThat(notModified.content).describedAs("a 304 has no body").isNull()
        assertThat(notModified.headers.keys).contains("ETag")
    }

    @Test
    fun `a conditional write gets If-Match and a 412, and a 428 only when it is required`() {
        val optional = customise("guarded")
        assertThat(optional.parameters.single().name).isEqualTo("If-Match")
        assertThat(optional.parameters.single().required).isFalse()
        assertThat(optional.responses.keys).contains("412").doesNotContain("428", "304")

        val required = customise("mustGuard")
        assertThat(required.parameters.single().required).isTrue()
        assertThat(required.responses.keys).contains("412", "428")
    }

    @Test
    fun `an unmarked route is left exactly as it was`() {
        val operation = customise("plain")

        assertThat(operation.parameters).isNullOrEmpty()
        assertThat(operation.responses.keys).containsExactly("200")
    }
}
