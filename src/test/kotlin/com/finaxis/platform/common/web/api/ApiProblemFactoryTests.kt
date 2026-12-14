package com.finaxis.platform.common.web.api

import com.finaxis.platform.common.application.ConflictException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockHttpServletRequest

class ApiProblemFactoryTests {
    private val factory = ApiProblemFactory()
    private val request = MockHttpServletRequest("GET", "/api/v1/x")

    @Test
    fun `a lower snake case code, with dots for a module, builds a problem`() {
        listOf("conflict", "accounting.gl_account_not_found", "rate_limit_exceeded2").forEach {
            val problem = factory.problem(HttpStatus.CONFLICT, it, "detail", request)
            assertThat(problem.code).isEqualTo(it)
            assertThat(problem.type).isEqualTo("urn:finaxis:problem:$it")
        }
    }

    @Test
    fun `a code outside the convention is refused rather than published`() {
        listOf("Idempotency_Key_Reused", "has space", "", "1abc", "camelCase").forEach {
            assertThatThrownBy { factory.problem(HttpStatus.BAD_REQUEST, it, "d", request) }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("lower snake case")
        }
    }

    @Test
    fun `an application exception with an upper-case code is refused`() {
        assertThatThrownBy { factory.application(ConflictException(code = "BAD"), request) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
