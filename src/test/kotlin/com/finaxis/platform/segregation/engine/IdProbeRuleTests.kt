package com.finaxis.platform.segregation.engine

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * The identifier probe's verdict (#514, decision L; Part 0 review item 1): a differential is a
 * finding whenever the two answers differ, even when the unknown-id answer is in the not-exercised
 * class, and a pair is not exercised only when that answer is not-exercised and the two agree.
 */
class IdProbeRuleTests {
    @Test
    fun `a differential is a finding even when the unknown-id answer is not exercised`() {
        val agree =
            IdProbeRule.agree(
                "200\n{\"id\":\"<probe>\"}",
                "400\n{\"code\":\"validation_failed\"}",
            )

        assertThat(IdProbeRule.differs(agree)).isTrue()
        assertThat(IdProbeRule.notExercised(unknownIsNotExercised = true, agree = agree)).isFalse()
    }

    @Test
    fun `a pair is not exercised when the unknown-id answer is not exercised and both agree`() {
        val agree =
            IdProbeRule.agree(
                "400\n{\"code\":\"validation_failed\"}",
                "400\n{\"code\":\"validation_failed\"}",
            )

        assertThat(IdProbeRule.differs(agree)).isFalse()
        assertThat(IdProbeRule.notExercised(unknownIsNotExercised = true, agree = agree)).isTrue()
    }

    @Test
    fun `a pair whose unknown-id answer is exercised is never not exercised`() {
        val agree = IdProbeRule.agree("404\n", "404\n")

        assertThat(IdProbeRule.notExercised(unknownIsNotExercised = false, agree = agree)).isFalse()
    }

    @Test
    fun `a server error is a finding of its own, whatever the status family of the rest`() {
        assertThat(IdProbeRule.serverError(500)).isTrue()
        assertThat(IdProbeRule.serverError(503)).isTrue()
        assertThat(IdProbeRule.serverError(499)).isFalse()
        assertThat(IdProbeRule.serverError(404)).isFalse()
    }

    @Test
    fun `a positive control answered with a server error is a server error finding`() {
        val findings =
            PositiveControlRule.findings(
                "route",
                status = 500,
                code = null,
                showsData = true,
            )

        assertThat(findings.map { it.type }).containsExactly(FindingType.SERVER_ERROR)
    }
}
